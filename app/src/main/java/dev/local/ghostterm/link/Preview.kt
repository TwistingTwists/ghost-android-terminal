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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val CurrentPreview = staticCompositionLocalOf<PreviewController> { error("Ghost Link is locked") }

internal data class PreviewRequest(val host: Host, val port: String, val path: String)

internal class PreviewController {
    var current by mutableStateOf<PreviewRequest?>(null)
        private set

    var hidden by mutableStateOf(false)
        private set
    fun hide() { hidden = true }
    fun browserUrl() = browser
    fun request(host: Host) {
        hidden = false
        if (current == null) current = PreviewRequest(host, "", "/")
    }
    private var transport: AutoCloseable? = null
    var selectedPort by mutableStateOf<String?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    private var browser by mutableStateOf<Uri?>(null)
    var status by mutableStateOf("")
        private set

    fun close() {
        transport?.close()
        transport = null
        current = null
        selectedPort = null
        running = false
        hidden = false
        browser = null
        status = ""
    }

    fun start(scope: CoroutineScope, access: LinkAccess, port: String) {
        val request = current ?: return
        if (running) return
        running = true
        status = "Connecting…"
        selectedPort = port
        transport = openPreview(scope, access, request.copy(port = port), { seconds, code, uri ->
            val until = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
                .format(java.util.Date(System.currentTimeMillis() + seconds * 1000))
            status = "Phone port ${uri.port} · until $until\nUsername: ghost\nPassword: $code\nUse this code only for this preview. Don’t save it."
            browser = uri
        }) { message ->
            transport = null
            running = false
            browser = null
            status = message
            hidden = false
        }
    }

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
    val context = androidx.compose.ui.platform.LocalContext.current
    val links = CurrentLinks.current
    val request = controller.current ?: return
    var port by remember(request) { mutableStateOf(controller.selectedPort ?: request.port) }
    val running = controller.running
    val status = controller.status
    val valid = port.toIntOrNull()?.let { it in 1..65535 } == true
    if (controller.hidden) return
    AlertDialog(
        onDismissRequest = { if (running) controller.hide() else controller.close() },
        title = { Text("Preview on ${request.host.label}") },
        text = {
            Column {
                OutlinedTextField(value = port, enabled = !running, singleLine = true,
                    label = { Text("Host port") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    onValueChange = { port = it.filter(Char::isDigit).take(5) })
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
                controller.browserUrl()?.let { uri -> TextButton(onClick = {
                    try { open(uri) } catch (_: RuntimeException) {
                        android.widget.Toast.makeText(context, "No browser available", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Open in browser") } }
            }
            else TextButton(enabled = valid, onClick = { links.startPreview(port) }) { Text("Start preview") }
        },
        dismissButton = {
            if (running) TextButton(onClick = { controller.hide() }) { Text("Hide") }
            TextButton(onClick = controller::close) { Text(if (running) "Stop preview" else "Cancel") }
        },
    )
}

private fun openPreview(
    scope: CoroutineScope,
    access: LinkAccess, request: PreviewRequest, ready: (Long, String, Uri) -> Unit, ended: (String) -> Unit,
): AutoCloseable {
    val channel = ParcelFileDescriptor.createSocketPair()
    val failure = java.util.concurrent.atomic.AtomicReference("Preview stopped")
    val job = scope.launch {
        thread(name = "ghost-preview", isDaemon = true) {
            channel[1].use { fd ->
                try {
                    access.call(request.host.ticket, "preview", request.port + request.path, control = fd.fd)
                } catch (e: Exception) {
                    failure.set(e.message ?: "Preview failed")
                }
            }
        }
        try {
            val reader = FileInputStream(channel[0].fileDescriptor).bufferedReader()
            val line = withContext(Dispatchers.IO) { runCatching { reader.readLine() }.getOrNull() }
            if (line != null) {
                val (seconds, code, url) = line.split(' ', limit = 3)
                ready(seconds.toLong(), code, Uri.parse(url))
                withContext(Dispatchers.IO) { runCatching { reader.read() } }
            }
        } finally {
            channel[0].close()
        }
        ended(failure.get())
    }
    return AutoCloseable {
        job.cancel()
        runCatching { Os.shutdown(channel[0].fileDescriptor, OsConstants.SHUT_RDWR) }
        channel[0].close()
    }
}
