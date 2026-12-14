package dev.local.ghostterm.link

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.input.KeyboardType
import java.io.FileInputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val CurrentPreview = staticCompositionLocalOf<PreviewController> { error("Ghost Link is locked") }

internal data class PreviewRequest(val host: Host, val port: String, val path: String)

internal class PreviewController {
    var current by mutableStateOf<PreviewRequest?>(null)
        private set

    var hidden by mutableStateOf(false)
    fun request(host: Host) {
        hidden = false
        if (current == null) current = PreviewRequest(host, "", "/")
    }
    fun close() { current = null; hidden = false }

    fun intercept(host: Host, uri: Uri): Boolean {
        if (!uri.scheme.equals("http", true) || uri.userInfo != null ||
            uri.host?.lowercase() !in setOf("localhost", "127.0.0.1", "[::1]")) return false
        hidden = false
        if (current != null) return true
        val path = buildString {
            append(uri.encodedPath?.ifEmpty { "/" } ?: "/")
            uri.encodedQuery?.let { append('?').append(it) }
            uri.encodedFragment?.let { append('#').append(it) }
        }
        current = PreviewRequest(host, uri.port.takeIf { it > 0 }?.toString() ?: "80", path)
        return true
    }
}

@Composable
internal fun PreviewDialog(controller: PreviewController, access: LinkAccess, open: (Uri) -> Unit) {
    val request = controller.current ?: return
    var port by remember(request) { mutableStateOf(request.port) }
    var running by remember(request) { mutableStateOf(false) }
    var browser by remember(request) { mutableStateOf<Uri?>(null) }
    var status by remember(request) { mutableStateOf("") }
    val valid = port.toIntOrNull()?.let { it in 1..65535 } == true
    if (running) {
        PreviewConnection(access, request.copy(port = port), { seconds, code, uri ->
            val until = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
                .format(java.util.Date(System.currentTimeMillis() + seconds * 1000))
            status = "Phone port ${uri.port} · until $until\nUsername: ghost\nPassword: $code\nUse this code only for this preview. Don’t save it."
            browser = uri
        }) { message ->
            running = false
            browser = null
            status = message
            controller.hidden = false
        }
    }
    if (controller.hidden) return
    AlertDialog(
        onDismissRequest = { if (running) controller.hidden = true else controller.close() },
        title = { Text("Preview on ${request.host.label}") },
        text = {
            Column {
                OutlinedTextField(value = port, enabled = !running, singleLine = true,
                    label = { Text("Host port") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    onValueChange = { port = it.filter(Char::isDigit).take(5); status = "" })
                if (!running) {
                    Text("Run this in a host shell to allow the port for 30 minutes. Only preview trusted HTTP apps.")
                    if (valid) SelectionContainer { Text("ghostctl preview $port") }
                    if (access.biometric) Text("Use split screen. Biometric lock stops previews when Ghost leaves the screen.")
                }
                if (status.isNotEmpty()) Text(status)
            }
        },
        confirmButton = {
            if (running) {
                browser?.let { uri -> TextButton(onClick = {
                    try { open(uri) } catch (_: RuntimeException) {
                        browser = null
                        running = false
                        status = "No browser available"
                    }
                }) { Text("Open in browser") } }
            }
            else TextButton(enabled = valid, onClick = { running = true; status = "Connecting…" }) { Text("Start preview") }
        },
        dismissButton = {
            if (running) TextButton(onClick = { controller.hidden = true }) { Text("Hide") }
            TextButton(onClick = controller::close) { Text(if (running) "Stop preview" else "Cancel") }
        },
    )
}

@Composable
private fun PreviewConnection(
    access: LinkAccess, request: PreviewRequest, ready: (Long, String, Uri) -> Unit, ended: (String) -> Unit,
) {
    val channel = remember(request) { ParcelFileDescriptor.createSocketPair() }
    val failure = remember(request) { java.util.concurrent.atomic.AtomicReference("Preview stopped") }
    DisposableEffect(request) {
        thread(name = "ghost-preview", isDaemon = true) {
            channel[1].use { fd ->
                try {
                    access.call(request.host.ticket, "preview", request.port + request.path, control = fd.fd)
                } catch (e: Exception) {
                    failure.set(e.message ?: "Preview failed")
                }
            }
        }
        onDispose {
            runCatching { Os.shutdown(channel[0].fileDescriptor, OsConstants.SHUT_RDWR) }
            channel[0].close()
        }
    }
    LaunchedEffect(request) {
        val reader = FileInputStream(channel[0].fileDescriptor).bufferedReader()
        val line = withContext(Dispatchers.IO) { runCatching { reader.readLine() }.getOrNull() }
        if (line != null) {
            val (seconds, code, url) = line.split(' ', limit = 3)
            ready(seconds.toLong(), code, Uri.parse(url))
            withContext(Dispatchers.IO) { runCatching { reader.read() } }
        }
        ended(failure.get())
    }
}
