package dev.local.ghostterm.link

import android.app.Application
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Owns per-host [HostTransfer] instances and the unlocked [OfferWatcher] for one [LinkWorkspace].
 * Allocates [HostTransfer] owners lazily only when Files is opened or a non-null remote offer arrives.
 */
internal class TransferHub(
    private val scope: CoroutineScope,
    private val createTransfer: (LinkAccess, () -> Host) -> HostTransfer,
    private val createWatcher: (LinkAccess, (Host, List<FileOffer>) -> Unit) -> OfferWatcher = { access, onOffers ->
        OfferWatcher(
            scope = scope,
            source = LinkHostOfferSource(access),
            ioDispatcher = access.io,
            onOffers = onOffers,
        )
    },
) : AutoCloseable {
    constructor(scope: CoroutineScope, app: Application) : this(
        scope = scope,
        createTransfer = { access, host -> HostTransfer(scope, app, access, host) },
    )

    private sealed interface HubState {
        data object Locked : HubState
        data class Unlocked(
            val access: LinkAccess,
            val watcher: OfferWatcher,
            @Volatile var hosts: Map<String, Host> = emptyMap(),
            val owners: MutableMap<String, HostTransferEntry> = mutableMapOf(),
        ) : HubState
    }

    private val entries = MutableStateFlow<List<HostTransferEntry>>(emptyList())
    private var state: HubState = HubState.Locked
    private var visible = false

    /** Read-only snapshot of existing host transfer owners, including idle owners holding receipts. */
    val snapshot: StateFlow<List<HostTransferEntry>> = entries.asStateFlow()

    fun onUnlock(next: LinkAccess) {
        onLock()
        lateinit var created: OfferWatcher
        created = createWatcher(next) { host, offers -> onRemoteOffers(created, host, offers) }
        state = HubState.Unlocked(next, created)
        created.setVisible(visible)
    }

    fun onLock() {
        val previous = state as? HubState.Unlocked ?: return
        state = HubState.Locked
        previous.watcher.close()
        val existingTransfers = previous.owners.values.toList()
        previous.owners.clear()
        if (existingTransfers.isNotEmpty()) entries.value = emptyList()
        existingTransfers.forEach { it.transfer.close() }
    }

    fun setHosts(next: List<Host>) {
        val unlocked = state as? HubState.Unlocked ?: return
        val byId = next.associateBy { it.id }
        unlocked.hosts = byId
        var changed = false
        for (id in unlocked.owners.keys.toList()) {
            val entry = unlocked.owners[id] ?: continue
            val updated = byId[id] ?: continue
            if (updated != entry.host) {
                unlocked.owners[id] = entry.copy(host = updated)
                changed = true
            }
        }
        if (changed) publish(unlocked)
        unlocked.watcher.setHosts(next)
    }

    fun setVisible(next: Boolean) {
        visible = next
        (state as? HubState.Unlocked)?.watcher?.setVisible(next)
    }

    /** Returns an existing transfer owner for [hostId] without allocating a new one. */
    fun existing(hostId: String): HostTransfer? =
        (state as? HubState.Unlocked)?.owners?.get(hostId)?.transfer

    fun forHost(host: Host): HostTransfer {
        val unlocked = state as? HubState.Unlocked
            ?: throw IllegalStateException("Transfer hub is locked.")
        val current = unlocked.owners[host.id]
        if (current != null && !current.transfer.isClosed) return current.transfer
        // Resolve each new operation against the current ticket without cancelling an active copy.
        val created = createTransfer(unlocked.access) { unlocked.hosts[host.id] ?: host }
        unlocked.owners[host.id] = HostTransferEntry(unlocked.hosts[host.id] ?: host, created)
        publish(unlocked)
        return created
    }

    suspend fun releaseHost(host: Host) {
        val unlocked = state as? HubState.Unlocked ?: return
        unlocked.watcher.forgetHost(host.id)
        unlocked.hosts = unlocked.hosts - host.id
        val removed = unlocked.owners.remove(host.id)
        if (removed != null) {
            publish(unlocked)
            removed.transfer.closeAndJoin()
        }
    }

    override fun close() = onLock()

    private fun onRemoteOffers(sourceWatcher: OfferWatcher, host: Host, offers: List<FileOffer>) {
        scope.launch {
            val unlocked = state as? HubState.Unlocked ?: return@launch
            if (unlocked.watcher !== sourceWatcher) return@launch
            val current = unlocked.hosts[host.id] ?: return@launch
            if (current.ticket != host.ticket) return@launch
            if (offers.isNotEmpty()) {
                forHost(current).onRemoteOffers(offers)
            } else {
                existing(host.id)?.onRemoteOffers(emptyList())
            }
        }
    }

    private fun publish(unlocked: HubState.Unlocked) {
        entries.value = unlocked.owners.values.sortedBy { it.host.id }
    }
}
