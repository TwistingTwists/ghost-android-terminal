package dev.local.ghostterm.link

import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.terminal.SessionWork
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Read-only snapshot entry for an existing [HostTransfer] owner. Observing never allocates. */
internal data class HostTransferEntry(
    val host: Host,
    val transfer: HostTransfer,
)

/**
 * Biometric and unlocked identity lifecycle for [LinkWorkspace].
 *
 * ```
 *   Locked --[request(Open)]--> Authorizing(action, prev) --[unlock(req)]--> Unlocked(access)
 *     ^ ^                           |       |                                     |  ^
 *     | | [background() / lock()]   |       +--[failed(req)]--> Failed(prev) -----+  |
 *     | +---------------------------+                                                |
 *     |                             +--[failed(req, invalidated)]--> Invalidated     |
 *     +--[lock() / background(biometric)]--------------------------------------------+
 * ```
 */
internal sealed class AccessState(val active: LinkAccess?, val message: String = "") {
    data object Locked : AccessState(null)
    class Unlocked(access: LinkAccess) : AccessState(access)
    class Authorizing(val action: LockAction, previous: LinkAccess?) : AccessState(previous)
    class Failed(previous: LinkAccess?, reason: String) : AccessState(previous, reason)
    class Invalidated(reason: String) : AccessState(null, reason)
}

/** Owns one unlocked library across activity recreation. Dismissal and locking end its lifetime. */
internal class LinkWorkspace(app: Application) : AndroidViewModel(app) {
    private val socket = Library.execSocket(app)
    private val vault = Library.vault(app)
    private val cache = app.cacheDir
    val access get() = identity.active
    var identity by mutableStateOf<AccessState>(AccessState.Locked)
        private set
    var connection by mutableStateOf<LinkConnection?>(null)
        private set
    val preview = PreviewController()
    private val transferOwners = mutableMapOf<String, HostTransferEntry>()
    private val transferEntries = MutableStateFlow<List<HostTransferEntry>>(emptyList())
    /** Read-only snapshot of existing host transfer owners, including idle owners holding receipts. */
    val transfersSnapshot: StateFlow<List<HostTransferEntry>> = transferEntries.asStateFlow()
    private val drafts = mutableMapOf<Pair<String, String>, SessionWork>()
    private var pairing: Pairing? = null

    private fun publishTransfers() {
        transferEntries.value = transferOwners.values.sortedBy { it.host.id }
    }

    fun pairing() = pairing ?: Pairing(viewModelScope, checkNotNull(access), vault).also { pairing = it }
    fun endPairing() {
        pairing?.close()
        pairing = null
    }

    fun startPreview(port: String) = preview.start(viewModelScope, checkNotNull(access), port)

    fun request(action: LockAction) {
        if (identity is AccessState.Authorizing || identity is AccessState.Invalidated) return
        val allowed = when (action) {
            LockAction.Open -> access == null
            LockAction.Enable -> access?.biometric == false
            LockAction.Disable -> access?.biometric == true
        }
        if (allowed) identity = AccessState.Authorizing(action, access)
    }

    fun background() {
        if (access?.biometric == true) lock()
        else if (identity is AccessState.Authorizing) {
            identity = access?.let { AccessState.Unlocked(it) } ?: AccessState.Locked
        }
    }

    fun failed(request: AccessState.Authorizing, reason: String, invalidated: Boolean = false) {
        if (identity !== request) return
        if (invalidated) {
            lock()
            identity = AccessState.Invalidated(reason)
        } else identity = AccessState.Failed(access, reason)
    }

    fun unlock(request: AccessState.Authorizing, next: LinkAccess) {
        if (identity !== request) {
            next.close()
            return
        }
        lock()
        socket.setUnlockedAccess(next)
        identity = AccessState.Unlocked(next)
    }

    fun select(next: Attach?) {
        val old = connection
        if (next != null && old != null && old.matches(next)) {
            old.update(next)
            return
        }
        old?.close()
        if (next == null) {
            drafts.values.forEach { it.close() }
            drafts.clear()
        }
        connection = next?.let {
            val work = drafts.getOrPut(it.host.id to it.remote.id) { SessionWork(viewModelScope) }
            LinkConnection(viewModelScope, checkNotNull(access), vault, cache, it, work)
        }
    }

    /** Returns an existing transfer owner for [hostId] without allocating a new one. */
    fun existingTransfer(hostId: String): HostTransfer? = transferOwners[hostId]?.transfer

    fun transfer(host: Host): HostTransfer {
        val existing = transferOwners[host.id]
        if (existing != null && !existing.transfer.isClosed) return existing.transfer
        val created = HostTransfer(viewModelScope, getApplication<Application>(), checkNotNull(access), host)
        transferOwners[host.id] = HostTransferEntry(host, created)
        publishTransfers()
        return created
    }

    suspend fun forget(host: Host) {
        if (preview.current?.host?.id == host.id) preview.close()
        val removed = transferOwners.remove(host.id)
        if (removed != null) {
            publishTransfers()
            removed.transfer.closeAndJoin()
        }
        withContext(terminalIo) { vault.forget(host.id) }
    }

    fun lock() {
        val active = access
        identity = AccessState.Locked
        val existingTransfers = transferOwners.values.toList()
        transferOwners.clear()
        if (existingTransfers.isNotEmpty()) publishTransfers()
        existingTransfers.forEach { it.transfer.close() }
        if (active == null) return
        endPairing()
        preview.close()
        select(null)
        socket.setUnlockedAccess(null)
        active.close()
    }

    override fun onCleared() = lock()
}
