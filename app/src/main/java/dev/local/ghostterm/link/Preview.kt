package dev.local.ghostterm.link

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.input.KeyboardType
import dev.local.ghostterm.io.SocketPair
import dev.local.ghostterm.io.socketPairFlow
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal val CurrentPreview = staticCompositionLocalOf<PreviewController> { error("Ghost Link is locked") }

internal data class PreviewRequest(val host: Host, val port: String, val path: String)

/**
 * Port preview tunnel lifecycle. Browser-launch errors live strictly on the active [Serving]
 * attempt and never enter shared notification state alongside preview credentials or URIs.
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
 *     |                               hidden,          |
 *     |                               browserError?)   |
 *     |                          |        |            |
 *     |   [hide(): hidden=true,  |    [ended():        |
 *     |    browserError=null]    |     browserError=null]
 *     |                          v        v            v
 *     |                          |      Stopped(request, message) --[start(): fresh attempt]--> Connecting
 *     +----[close(): clear]------+----------------------------------------------------------------+
 * ```
 */
private sealed class PreviewState<out U : Any>(
    open val request: PreviewRequest?,
    val message: String = "",
    val hidden: Boolean = false,
) {
    data object Closed : PreviewState<Nothing>(null)
    class Configuring(override val request: PreviewRequest) : PreviewState<Nothing>(request)
    sealed class Running<out U : Any>(
        val attempt: Any,
        override val request: PreviewRequest,
        message: String,
        hidden: Boolean,
    ) : PreviewState<U>(request, message, hidden) {
        abstract fun withHidden(value: Boolean): Running<U>
    }
    class Connecting(attempt: Any, request: PreviewRequest, hidden: Boolean = false) :
        Running<Nothing>(attempt, request, "Connecting…", hidden) {
        override fun withHidden(value: Boolean) = if (hidden == value) this else Connecting(attempt, request, value)
    }
    class Serving<U : Any>(
        attempt: Any,
        request: PreviewRequest,
        val url: U,
        message: String,
        hidden: Boolean = false,
        val browserError: String? = null,
    ) : Running<U>(attempt, request, message, hidden) {
        override fun withHidden(value: Boolean): Serving<U> =
            if (value) {
                if (hidden && browserError == null) this else Serving(attempt, request, url, message, true, null)
            } else {
                if (!hidden) this else Serving(attempt, request, url, message, false, browserError)
            }

        fun withBrowserError(error: String?): Serving<U> =
            if (browserError == error) this else Serving(attempt, request, url, message, hidden, error)
    }
    class Stopped(request: PreviewRequest, message: String) : PreviewState<Nothing>(request, message)
}

internal typealias PreviewOpener = (
    CoroutineScope, LinkAccess, PreviewRequest, (Long, String, Uri) -> Unit, (String) -> Unit,
) -> AutoCloseable

internal typealias PreviewTransportOpener<U> = (
    CoroutineScope, LinkAccess, PreviewRequest, (Long, String, U) -> Unit, (String) -> Unit,
) -> AutoCloseable

internal class PreviewMachine<U : Any>(
    private val open: PreviewTransportOpener<U>,
    private val portOf: (U) -> Int,
) {
    private var state by mutableStateOf<PreviewState<U>>(PreviewState.Closed)
    private var transport: AutoCloseable? = null
    val current get() = state.request
    val running get() = state is PreviewState.Running<*>
    val status get() = state.message
    val hidden get() = state.hidden
    val browserError: String? get() = (state as? PreviewState.Serving<U>)?.browserError
    val currentAttempt: Any? get() = (state as? PreviewState.Serving<U>)?.attempt

    fun hide() {
        (state as? PreviewState.Running<U>)?.let { state = it.withHidden(true) }
    }

    fun browserUrl(): U? = (state as? PreviewState.Serving<U>)?.url

    fun reportBrowserError(attempt: Any, message: String?) {
        val serving = state as? PreviewState.Serving<U> ?: return
        if (serving.attempt !== attempt) return
        state = serving.withBrowserError(message)
    }

    fun request(host: Host) {
        (state as? PreviewState.Running<U>)?.let { state = it.withHidden(false) }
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
            val description = "Phone port ${portOf(uri)} · until $until\nUsername: ghost\nPassword: $code\nUse this code only for this preview. Don’t save it."
            state = PreviewState.Serving(attempt, request, uri, description, current.hidden)
        }) { message ->
            if ((state as? PreviewState.Running<*>)?.attempt === attempt) {
                transport = null
                state = PreviewState.Stopped(request, message)
            }
        }
    }

    fun intercept(host: Host, scheme: String?, userInfo: String?, hostName: String?, encodedPath: String?, encodedQuery: String?, encodedFragment: String?, port: Int): Boolean {
        if (!scheme.equals("http", true) || userInfo != null ||
            hostName?.lowercase() !in setOf("localhost", "127.0.0.1", "[::1]")) return false
        (state as? PreviewState.Running<U>)?.let { state = it.withHidden(false) }
        if (current != null) return true
        val path = buildString {
            append(encodedPath?.ifEmpty { "/" } ?: "/")
            encodedQuery?.let { append('?').append(it) }
            encodedFragment?.let { append('#').append(it) }
        }
        state = PreviewState.Configuring(PreviewRequest(host, port.takeIf { it > 0 }?.toString() ?: "80", path))
        return true
    }
}

internal class PreviewController(open: PreviewOpener = ::openPreview) {
    private val machine = PreviewMachine<Uri>(open = open, portOf = { it.port })
    val current get() = machine.current
    val running get() = machine.running
    val status get() = machine.status
    val hidden get() = machine.hidden
    val browserError: String? get() = machine.browserError
    val currentAttempt: Any? get() = machine.currentAttempt

    fun hide() = machine.hide()
    fun browserUrl(): Uri? = machine.browserUrl()
    fun reportBrowserError(attempt: Any, message: String?) = machine.reportBrowserError(attempt, message)
    fun request(host: Host) = machine.request(host)
    fun close() = machine.close()
    fun start(scope: CoroutineScope, access: LinkAccess, port: String) = machine.start(scope, access, port)

    fun intercept(host: Host, uri: Uri): Boolean = machine.intercept(
        host = host,
        scheme = uri.scheme,
        userInfo = uri.userInfo,
        hostName = uri.host,
        encodedPath = uri.encodedPath,
        encodedQuery = uri.encodedQuery,
        encodedFragment = uri.encodedFragment,
        port = uri.port,
    )
}

@Composable
internal fun PreviewDialog(controller: PreviewController, access: LinkAccess, open: (Uri) -> Unit) {
    val links = CurrentLinks.current
    val request = controller.current ?: return
    var port by remember(request) { mutableStateOf(request.port) }
    val running = controller.running
    val status = controller.status
    val browserError = controller.browserError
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
                if (!browserError.isNullOrEmpty()) {
                    Text(browserError, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (running) {
                val attempt = controller.currentAttempt
                val uri = controller.browserUrl()
                if (attempt != null && uri != null) {
                    TextButton(onClick = {
                        try {
                            open(uri)
                            controller.reportBrowserError(attempt, null)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: RuntimeException) {
                            controller.reportBrowserError(attempt, "No browser available")
                        }
                    }) { Text("Open in browser") }
                }
            }
            else TextButton(enabled = valid, onClick = { links.startPreview(port) }) { Text("Start preview") }
        },
        dismissButton = {
            if (running) TextButton(onClick = { controller.hide() }) { Text("Hide") }
            TextButton(onClick = controller::close) { Text(if (running) "Stop preview" else "Cancel") }
        },
    )
}

private sealed interface PreviewEvent {
    data class Ready(val seconds: Long, val code: String, val uri: Uri) : PreviewEvent
    data class Ended(val message: String) : PreviewEvent
}

private fun openPreview(
    scope: CoroutineScope,
    access: LinkAccess, request: PreviewRequest, ready: (Long, String, Uri) -> Unit, ended: (String) -> Unit,
): AutoCloseable {
    val failure = java.util.concurrent.atomic.AtomicReference("Preview stopped")
    val pair = SocketPair()
    val events = socketPairFlow<PreviewEvent>(
        workerName = "ghost-preview",
        io = terminalIo,
        ownedPair = pair,
        worker = { fd ->
            try {
                access.call(request.host.ticket, "preview", request.port + request.path, control = fd)
            } catch (e: Exception) {
                failure.set(e.message ?: "Preview failed")
            }
        },
        read = { input, emit ->
            val reader = input.bufferedReader()
            val line = runCatching { reader.readLine() }.getOrNull()
            if (line != null) {
                val parsed = runCatching {
                    val parts = line.split(' ', limit = 3)
                    require(parts.size == 3)
                    PreviewEvent.Ready(parts[0].toLong(), parts[1], Uri.parse(parts[2]))
                }.getOrElse {
                    failure.compareAndSet("Preview stopped", "Invalid preview response")
                    null
                }
                if (parsed != null) {
                    emit(parsed)
                    runCatching { reader.read() }
                }
            }
            emit(PreviewEvent.Ended(failure.get()))
        },
    )
    val job = scope.launch {
        events.collect { event ->
            when (event) {
                is PreviewEvent.Ready -> ready(event.seconds, event.code, event.uri)
                is PreviewEvent.Ended -> ended(event.message)
            }
        }
    }
    // A cancelled scope can skip collection entirely.
    job.invokeOnCompletion { pair.close() }
    return AutoCloseable {
        pair.close()
        job.cancel()
    }
}
