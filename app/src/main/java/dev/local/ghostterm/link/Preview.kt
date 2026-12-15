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

/**
 * Port preview tunnel lifecycle.
 *
 * ```
 *   Closed --[request()/intercept()]--> Configuring(request)
 *     ^                                       |
 *     |                                   [start()]
 *     |                                       v
 *     |                               Connecting(attempt, hidden)
 *     |                                  |             |
 *     |                              [ready()]      [ended()]
 *     |                                  v             |
 *     |                       Serving(attempt, url,    |
 *     |                               hidden)          |
 *     |                          |        |            |
 *     |                     [hide()]  [ended()]        |
 *     |                          |        v            v
 *     |                          |      Stopped(request, message) --[start()]--> Connecting
 *     +---------[close()]--------+------------------------------------------------+
 * ```
 */
private sealed class PreviewState(open val request: PreviewRequest?, val message: String = "", val hidden: Boolean = false) {
    data object Closed : PreviewState(null)
    class Configuring(override val request: PreviewRequest) : PreviewState(request)
    sealed class Running(val attempt: Any, override val request: PreviewRequest, message: String, hidden: Boolean) :
        PreviewState(request, message, hidden) {
        abstract fun withHidden(value: Boolean): Running
    }
    class Connecting(attempt: Any, request: PreviewRequest, hidden: Boolean = false) :
        Running(attempt, request, "Connecting…", hidden) {
        override fun withHidden(value: Boolean) = if (hidden == value) this else Connecting(attempt, request, value)
    }
    class Serving(attempt: Any, request: PreviewRequest, val url: Uri, message: String, hidden: Boolean = false) :
        Running(attempt, request, message, hidden) {
        override fun withHidden(value: Boolean) = if (hidden == value) this else Serving(attempt, request, url, message, value)
    }
    class Stopped(request: PreviewRequest, message: String) : PreviewState(request, message)
}

internal typealias PreviewOpener = (
    CoroutineScope, LinkAccess, PreviewRequest, (Long, String, Uri) -> Unit, (String) -> Unit,
) -> AutoCloseable

internal class PreviewController(private val open: PreviewOpener = ::openPreview) {
    private var state by mutableStateOf<PreviewState>(PreviewState.Closed)
    private var transport: AutoCloseable? = null
    val current get() = state.request
    val running get() = state is PreviewState.Running
    val status get() = state.message
    val hidden get() = state.hidden

    fun hide() { (state as? PreviewState.Running)?.let { state = it.withHidden(true) } }
    fun browserUrl() = (state as? PreviewState.Serving)?.url
    fun request(host: Host) {
        (state as? PreviewState.Running)?.let { state = it.withHidden(false) }
        if (current == null) state = PreviewState.Configuring(PreviewRequest(host, "", "/"))
    }

    fun close() {
        state = PreviewState.Closed
        transport?.close()
        transport = null
    }

    fun start(scope: CoroutineScope, access: LinkAccess, port: String) {
        val request = current?.copy(port = port) ?: return
        if (running || port.toIntOrNull() !in 1..65535) return
        val attempt = Any()
        state = PreviewState.Connecting(attempt, request)
        transport = open(scope, access, request, ready@{ seconds, code, uri ->
            val current = state as? PreviewState.Connecting ?: return@ready
            if (current.attempt !== attempt) return@ready
            val until = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
                .format(java.util.Date(System.currentTimeMillis() + seconds * 1000))
            val description = "Phone port ${uri.port} · until $until\nUsername: ghost\nPassword: $code\nUse this code only for this preview. Don’t save it."
            state = PreviewState.Serving(attempt, request, uri, description, current.hidden)
        }) { message ->
            if ((state as? PreviewState.Running)?.attempt === attempt) {
                transport = null
                state = PreviewState.Stopped(request, message)
            }
        }
    }

    fun intercept(host: Host, uri: Uri): Boolean {
        if (!uri.scheme.equals("http", true) || uri.userInfo != null ||
            uri.host?.lowercase() !in setOf("localhost", "127.0.0.1", "[::1]")) return false
        (state as? PreviewState.Running)?.let { state = it.withHidden(false) }
        if (current != null) return true
        val path = buildString {
            append(uri.encodedPath?.ifEmpty { "/" } ?: "/")
            uri.encodedQuery?.let { append('?').append(it) }
            uri.encodedFragment?.let { append('#').append(it) }
        }
        state = PreviewState.Configuring(PreviewRequest(host, uri.port.takeIf { it > 0 }?.toString() ?: "80", path))
        return true
    }
}

@Composable
internal fun PreviewDialog(controller: PreviewController, access: LinkAccess, open: (Uri) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val links = CurrentLinks.current
    val request = controller.current ?: return
    var port by remember(request) { mutableStateOf(request.port) }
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
                val parsed = runCatching {
                    val parts = line.split(' ', limit = 3)
                    require(parts.size == 3)
                    Triple(parts[0].toLong(), parts[1], Uri.parse(parts[2]))
                }.getOrElse {
                    failure.compareAndSet("Preview stopped", "Invalid preview response")
                    null
                }
                if (parsed != null) {
                    val (seconds, code, uri) = parsed
                    ready(seconds, code, uri)
                    withContext(Dispatchers.IO) { runCatching { reader.read() } }
                }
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
