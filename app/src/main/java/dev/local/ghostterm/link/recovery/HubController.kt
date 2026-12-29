package dev.local.ghostterm.link

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.config.DevicesConfig
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.reader.PageSummary
import dev.local.ghostterm.reader.SavedPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal data class Attach(val host: Host, val remote: Remote, val create: Boolean, val cached: SavedPage?, val reading: Boolean = false)

internal data class HubState(
    val hosts: List<Host> = emptyList(),
    val remotes: List<Remote> = emptyList(),
    val pages: List<PageSummary> = emptyList(),
    val hostsLoaded: Boolean = false,
    val loading: Boolean = true,
) {
    val knownHostIds: Set<String> = hosts.mapTo(mutableSetOf()) { it.id }
}

internal data class HubSnapshot(val state: HubState, val restored: Attach? = null)

internal fun Vault.loadHub(restoreSession: Boolean): HubSnapshot {
    val pages = pageSummaries()
    return try {
        val hosts = hosts()
        val remotes = remotes()
        val attachment = if (restoreSession && hasResume()) {
            restore(hosts, remotes).also { if (it == null) resume(null) }
        } else null
        HubSnapshot(HubState(hosts, remotes, pages, hostsLoaded = true, loading = false), attachment)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Reading copies and the address book use independent keys.
        HubSnapshot(HubState(pages = pages, loading = false))
    }
}

/**
 * Main-thread owner for one unlock. Reads coalesce, writes invalidate older reads, and local
 * device-name updates re-project loaded hosts in memory without decrypting Vault again.
 *
 * ```
 *   Initial -> Reading(restore) -> Ready -> Reading -> Ready
 *                                  |   |                 ^
 *                                  |   +-> Changing -----+
 *                                  +--[deviceNames changed]--> Ready (re-projected hosts)
 *   Reading + refresh -> discard reply -> Reading
 *   Any + lock -> Closed (cancels reads, writes & deviceNames observer; no late select/feedback/reload)
 * ```
 */
internal class HubController(
    scope: CoroutineScope,
    io: CoroutineDispatcher,
    private val feedback: Feedback,
    private val load: (restore: Boolean) -> HubSnapshot,
    private val onHostsLoaded: ((List<Host>) -> Unit)?,
    private val deviceNames: StateFlow<DevicesConfig> = MutableStateFlow(DevicesConfig()),
    private val select: (Attach) -> Unit,
) : AutoCloseable {
    constructor(
        scope: CoroutineScope,
        io: CoroutineDispatcher,
        feedback: Feedback,
        load: (restore: Boolean) -> HubSnapshot,
        select: (Attach) -> Unit,
    ) : this(scope, io, feedback, load, null, MutableStateFlow(DevicesConfig()), select)

    private val reads = SingleFlight(scope, io)
    private val writes = SingleFlight(scope, io)
    private var pending = false
    var state by mutableStateOf(HubState())
        private set

    private val namesJob: Job = scope.launch {
        deviceNames.collect { devices ->
            if (reads.closed || state.loading || !state.hostsLoaded) return@collect
            val reprojected = state.hosts.map { it.withLocalNames(devices) }
            if (reprojected == state.hosts) return@collect
            state = state.copy(hosts = reprojected)
            onHostsLoaded?.invoke(reprojected)
        }
    }

    fun refresh() {
        if (reads.closed) return
        if (reads.active || writes.active) {
            pending = true
            return
        }
        pending = false
        val restore = state.loading
        reads.launch(
            onSuccess = { result ->
                if (!pending) {
                    val (loaded, attachment) = result
                    if (loaded.hostsLoaded) {
                        val devices = deviceNames.value
                        val projectedHosts = loaded.hosts.map { it.withLocalNames(devices) }
                        state = loaded.copy(hosts = projectedHosts)
                        onHostsLoaded?.invoke(projectedHosts)
                        if (restore && attachment != null) {
                            select(attachment.copy(host = attachment.host.withLocalNames(devices)))
                        }
                    } else {
                        state = state.copy(pages = loaded.pages, loading = false)
                        feedback.report("Can’t unlock saved hosts on this device.")
                    }
                }
            },
            onError = {
                if (!pending) {
                    state = state.copy(loading = false)
                    feedback.report("Couldn’t load Ghost Link.")
                }
            },
            onFinish = { if (pending) refresh() },
        ) { io { load(restore) } }
    }

    fun change(
        attach: Attach? = null,
        onError: ((String) -> Unit)? = null,
        before: suspend () -> Unit = {},
        update: () -> Unit,
    ) {
        if (state.loading || writes.closed) return
        val reportError = onError ?: { feedback.report(it) }
        val accepted = writes.launch(
            onStart = { pending = true },
            onSuccess = {
                if (attach != null) {
                    select(attach.copy(host = attach.host.withLocalNames(deviceNames.value)))
                }
            },
            onError = { reportError(it.message ?: "Couldn’t save changes.") },
            onFinish = ::refresh,
        ) {
            before()
            io { update() }
        }
        if (!accepted) reportError("Wait for the previous change to finish and try again.")
    }

    override fun close() {
        namesJob.cancel()
        reads.close()
        writes.close()
    }
}
