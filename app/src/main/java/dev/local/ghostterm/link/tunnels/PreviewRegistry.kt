package dev.local.ghostterm.link

import androidx.compose.runtime.*
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope

internal data class PreviewRequest(val host: Host, val port: String, val path: String)
internal typealias PreviewTransportOpener<U> = (
    CoroutineScope, LinkAccess, PreviewRequest, (Long, String, U) -> Unit, (String) -> Unit,
) -> AutoCloseable

/**
 * The unlocked workspace owns one attempt per host identity and numeric remote port.
 * Showing or hiding the panel never opens a socket. Only confirmation starts a tunnel.
 *
 * ```
 * Hidden --[request or link]--> Panel(host, optional port/path) --[dismiss]--> Hidden
 *                                 |
 *                             [confirm]
 *                                 v
 * Absent --[new key]--> Connecting --> Serving
 *                          |              |
 *                          +---[ended]----+--> Stopped --[retry]--> new attempt
 * Any entry --[stop, forget host or lock]--> Absent
 * ```
 */
internal class PreviewRegistry<U : Any>(private val open: PreviewTransportOpener<U>) {
    private val entries = mutableStateListOf<PreviewMachine<U>>()
    val tunnels: List<PreviewMachine<U>> get() = entries
    var current by mutableStateOf<PreviewRequest?>(null)
        private set

    fun request(host: Host, port: String = "", path: String = "/") {
        current = PreviewRequest(host, port, path)
    }

    fun hide() {
        current = null
        entries.forEach { it.clearBrowserError() }
    }

    fun start(scope: CoroutineScope, access: LinkAccess, port: String) {
        val draft = current ?: return
        val number = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return
        val request = draft.copy(port = number.toString(), path = if (draft.port == number.toString()) draft.path else "/")
        current = PreviewRequest(request.host, "", "/")
        connect(scope, access, request)
    }

    fun retry(scope: CoroutineScope, access: LinkAccess, entry: PreviewMachine<U>) {
        if (current == null || entry !in entries || entry.running) return
        connect(scope, access, entry.retryRequest())
    }

    private fun connect(scope: CoroutineScope, access: LinkAccess, request: PreviewRequest) {
        val existing = entries.find { it.request.host.id == request.host.id && it.request.port == request.port }
        if (existing != null) {
            if (existing.running) {
                existing.selectPath(request.path)
                entries.remove(existing)
                entries.add(0, existing)
                return
            }
            stop(existing)
        }
        val entry = PreviewMachine<U>(request)
        entries.add(0, entry)
        entry.start(scope, access, open)
    }

    fun stop(entry: PreviewMachine<U>) {
        if (entries.remove(entry)) entry.close()
    }

    fun updateHosts(hosts: List<Host>) {
        val byId = hosts.associateBy { it.id }
        current?.let { draft ->
            val updated = byId[draft.host.id]
            if (updated != null && updated != draft.host) {
                current = draft.copy(host = updated)
            }
        }
        entries.forEach { entry ->
            byId[entry.request.host.id]?.let(entry::updateHost)
        }
    }

    fun forget(hostId: String) {
        if (current?.host?.id == hostId) hide()
        entries.filter { it.request.host.id == hostId }.forEach(::stop)
    }

    fun close() {
        hide()
        entries.toList().forEach(::stop)
    }
}

private sealed interface PreviewState<out U> {
    data object Connecting : PreviewState<Nothing>
    class Serving<U>(val url: U, val code: String, val until: String?) : PreviewState<U> {
        var browserError by mutableStateOf<String?>(null)
    }
    class Stopped(val message: String) : PreviewState<Nothing>
    data object Closed : PreviewState<Nothing>
}

/** Each entry is also the identity of its one attempt. A closed entry never runs again. */
internal class PreviewMachine<U : Any>(initialRequest: PreviewRequest) {
    var request by mutableStateOf(initialRequest)
        private set
    private var state by mutableStateOf<PreviewState<U>>(PreviewState.Connecting)
    private var transport: AutoCloseable? = null
    private val serving get() = state as? PreviewState.Serving<U>
    val running get() = state == PreviewState.Connecting || serving != null
    val url get() = serving?.url
    val code get() = serving?.code
    val until get() = serving?.until
    val failure get() = (state as? PreviewState.Stopped)?.message
    var path by mutableStateOf(initialRequest.path)
        private set
    val browserError get() = serving?.browserError

    fun updateHost(host: Host) {
        if (state == PreviewState.Closed) return
        require(host.id == request.host.id)
        if (request.host != host) request = request.copy(host = host)
    }

    fun retryRequest() = request.copy(path = path)

    fun selectPath(value: String) {
        path = value
        clearBrowserError()
    }

    fun clearBrowserError() { serving?.browserError = null }

    fun reportBrowserError(message: String) {
        serving?.browserError = message
    }

    fun close() {
        state = PreviewState.Closed
        transport?.close()
        transport = null
    }

    private fun ended(message: String) {
        if (!running) return
        state = PreviewState.Stopped(message)
        transport = null
    }

    private fun ready(seconds: Long, code: String, uri: U) {
        if (state != PreviewState.Connecting) return
        val until = if (seconds <= 0) null else java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
            .format(java.util.Date(System.currentTimeMillis() + seconds * 1000))
        state = PreviewState.Serving(uri, code, until)
    }

    fun start(scope: CoroutineScope, access: LinkAccess, open: PreviewTransportOpener<U>) {
        check(state == PreviewState.Connecting && transport == null)
        val handle = try {
            open(scope, access, request, ::ready, ::ended)
        } catch (cancelled: CancellationException) {
            close()
            throw cancelled
        } catch (_: Exception) {
            ended("Couldn’t open a tunnel. Try again.")
            return
        }
        if (running) transport = handle else handle.close()
    }
}
