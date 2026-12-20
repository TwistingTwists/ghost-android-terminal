package dev.local.ghostterm.link

import android.net.Uri
import androidx.compose.runtime.staticCompositionLocalOf
import dev.local.ghostterm.io.SocketPair
import dev.local.ghostterm.io.socketPairFlow
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkOp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal typealias PreviewController = PreviewRegistry<Uri>
internal val CurrentPreview = staticCompositionLocalOf<PreviewController> { error("Ghost Link is locked") }
internal fun PreviewController() = PreviewRegistry<Uri>(::openPreview)

internal fun PreviewController.intercept(host: Host, uri: Uri): Boolean {
    if (!uri.scheme.equals("http", true) || uri.userInfo != null ||
        uri.host?.lowercase() !in setOf("localhost", "0.0.0.0", "127.0.0.1", "[::1]")) return false
    val path = buildString {
        append(uri.encodedPath?.ifEmpty { "/" } ?: "/")
        uri.encodedQuery?.let { append('?').append(it) }
        uri.encodedFragment?.let { append('#').append(it) }
    }
    if (path.startsWith("/") && !path.startsWith("//") && '\\' !in path) {
        request(host, uri.port.takeIf { it > 0 }?.toString() ?: "80", path)
    }
    return true
}

internal fun PreviewMachine<Uri>.browserUrl(): Uri? = url?.let { source ->
    Uri.parse("${source.scheme}://${source.encodedAuthority}$path")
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
        io = access.io,
        ownedPair = pair,
        worker = { fd ->
            try {
                access.call(request.host.ticket, LinkOp.Preview, request.port + request.path, control = fd)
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
