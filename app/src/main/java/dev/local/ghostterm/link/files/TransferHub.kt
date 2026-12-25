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
    private val app: Application,
) : AutoCloseable {
    private val owners = mutableMapOf<String, HostTransferEntry>()
    private val entries = MutableStateFlow<List<HostTransferEntry>>(emptyList())
    private var access: LinkAccess? = null
    private var watcher: OfferWatcher? = null
    private var hosts: List<Host> = emptyList()
    private var visible = false

    /** Read-only snapshot of existing host transfer owners, including idle owners holding receipts. */
    val snapshot: StateFlow<List<HostTransferEntry>> = entries.asStateFlow()

    fun onUnlock(next: LinkAccess) {
        onLock()
        access = next
        lateinit var created: OfferWatcher
        created = OfferWatcher(
            scope = scope,
            source = LinkHostOfferSource(next),
            ioDispatcher = next.io,
            onOffers = { host, offers -> onRemoteOffers(created, host, offers) },
        )
        watcher = created
        created.setVisible(visible)
    }

    fun onLock() {
        watcher?.close()
        watcher = null
        access = null
        hosts = emptyList()
        val existingTransfers = owners.values.toList()
        owners.clear()
        if (existingTransfers.isNotEmpty()) publish()
        existingTransfers.forEach { it.transfer.close() }
    }

    fun setHosts(next: List<Host>) {
        hosts = next
        val byId = next.associateBy { it.id }
        var changed = false
        for (id in owners.keys.toList()) {
            val entry = owners[id] ?: continue
            val updated = byId[id] ?: continue
            if (updated != entry.host) {
                owners[id] = entry.copy(host = updated)
                changed = true
            }
        }
        if (changed) publish()
        watcher?.setHosts(next)
    }

    fun setVisible(next: Boolean) {
        visible = next
        watcher?.setVisible(next)
    }

    /** Returns an existing transfer owner for [hostId] without allocating a new one. */
    fun existing(hostId: String): HostTransfer? = owners[hostId]?.transfer

    fun forHost(host: Host): HostTransfer {
        val current = owners[host.id]
        if (current != null && !current.transfer.isClosed) return current.transfer
        val created = HostTransfer(scope, app, checkNotNull(access), host)
        owners[host.id] = HostTransferEntry(host, created)
        publish()
        return created
    }

    suspend fun releaseHost(host: Host) {
        watcher?.forgetHost(host.id)
        hosts = hosts.filterNot { it.id == host.id }
        val removed = owners.remove(host.id)
        if (removed != null) {
            publish()
            removed.transfer.closeAndJoin()
        }
    }

    override fun close() = onLock()

    private fun onRemoteOffers(sourceWatcher: OfferWatcher, host: Host, offers: List<FileOffer>) {
        scope.launch {
            if (watcher !== sourceWatcher || access == null) return@launch
            if (hosts.none { it.id == host.id }) return@launch
            if (offers.isNotEmpty()) {
                forHost(host).onRemoteOffers(offers)
            } else {
                existing(host.id)?.onRemoteOffers(emptyList())
            }
        }
    }

    private fun publish() {
        entries.value = owners.values.sortedBy { it.host.id }
    }
}
