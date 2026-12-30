package dev.local.ghostterm.link

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.ui.terminal.SessionWork
import kotlinx.coroutines.launch

/** Operation requested from the system document picker. */
internal enum class FilePickOp {
    OPEN_SOURCE,
    SAVE_DESTINATION,
}

/**
 * Single-slot system document picker state bound to an access lifetime and initiating host.
 *
 * ```
 *   Idle --[beginPick(hostId, op)]--> Picking(accessToken, hostId, op)
 *   Picking --[deliver(uri != null)]--> Ready(accessToken, hostId, op, uri)  (if access & host still valid; else Idle)
 *   Picking --[deliver(uri == null)]--> Idle
 *   Picking / Ready --[invalidate(hostId | lock | forget)]--> Idle
 *   Ready --[consume(accessToken, hostId, op)]--> Idle  (returns uri once)
 * ```
 */
internal sealed interface PickerState<out T : Any> {
    data object Idle : PickerState<Nothing>
    data class Picking(val accessToken: Long, val hostId: String, val op: FilePickOp) : PickerState<Nothing>
    data class Ready<out T : Any>(
        val accessToken: Long,
        val hostId: String,
        val op: FilePickOp,
        val target: T,
    ) : PickerState<T>
}

/** Mutually exclusive files dialog overlay owned by [FilePickerController]. */
internal sealed interface FilesDialog {
    data object Closed : FilesDialog
    data class Host(val hostId: String) : FilesDialog
    data object AllTransfers : FilesDialog
}

/**
 * Retains picker requests and Files dialog selection across configuration changes.
 * Parameterized on [T] so lifecycle rules are testable on the JVM without Android [Uri] stubs.
 */
internal class FilePickerController<T : Any> {
    private val hostGenerations = mutableMapOf<String, Long>()
    private var unlocked = false
    private var activeHostGeneration = 0L

    var accessToken: Long = 0L
        private set
    var state by mutableStateOf<PickerState<T>>(PickerState.Idle)
        private set
    var dialog by mutableStateOf<FilesDialog>(FilesDialog.Closed)
        private set

    val selectedFilesHostId: String? get() = (dialog as? FilesDialog.Host)?.hostId
    val filesListOpen: Boolean get() = dialog is FilesDialog.AllTransfers
    val pickerActive: Boolean get() = state is PickerState.Picking

    fun onUnlock() {
        unlocked = true
        accessToken += 1L
        activeHostGeneration = 0L
        state = PickerState.Idle
        dialog = FilesDialog.Closed
    }

    fun onLock() {
        unlocked = false
        accessToken += 1L
        activeHostGeneration = 0L
        state = PickerState.Idle
        dialog = FilesDialog.Closed
    }

    /** Enforces one outstanding request per launcher and discards any stale Ready target. */
    fun beginPick(hostId: String, op: FilePickOp): Boolean {
        if (!unlocked || hostId.isBlank() || state is PickerState.Picking) return false
        activeHostGeneration = hostGenerations[hostId] ?: 0L
        state = PickerState.Picking(accessToken, hostId, op)
        return true
    }

    /** Delivers a launcher result only if access, request state, and host generation still match. */
    fun deliver(target: T?, hostExists: ((String) -> Boolean)? = null): Boolean {
        val current = state as? PickerState.Picking ?: return false
        if (target == null) {
            state = PickerState.Idle
            return false
        }
        val genMatches = activeHostGeneration == (hostGenerations[current.hostId] ?: 0L)
        val valid = unlocked &&
            current.accessToken == accessToken &&
            genMatches &&
            (hostExists?.invoke(current.hostId) ?: true)
        return if (valid) {
            state = PickerState.Ready(current.accessToken, current.hostId, current.op, target)
            true
        } else {
            state = PickerState.Idle
            false
        }
    }

    /** Returns the ready target at most once when access, host, operation, and generation match. */
    fun consume(hostId: String, op: FilePickOp): T? {
        val current = state as? PickerState.Ready<T> ?: return null
        val genMatches = activeHostGeneration == (hostGenerations[hostId] ?: 0L)
        val valid = unlocked &&
            current.accessToken == accessToken &&
            current.hostId == hostId &&
            current.op == op &&
            genMatches
        state = PickerState.Idle
        return if (valid) current.target else null
    }

    fun invalidateHost(hostId: String) {
        val requestHost = when (val current = state) {
            is PickerState.Picking -> current.hostId
            is PickerState.Ready -> current.hostId
            PickerState.Idle -> null
        }
        if (requestHost == hostId) {
            activeHostGeneration = 0L
            state = PickerState.Idle
        }
    }

    fun onHostForgotten(hostId: String) {
        hostGenerations[hostId] = (hostGenerations[hostId] ?: 0L) + 1L
        invalidateHost(hostId)
        if ((dialog as? FilesDialog.Host)?.hostId == hostId) dialog = FilesDialog.Closed
    }

    fun openFiles(hostId: String, hostsLoaded: Boolean = false, knownHostIds: Set<String> = emptySet()): Boolean {
        if (!unlocked || hostId.isBlank()) return false
        if (hostsLoaded && hostId !in knownHostIds) return false
        dialog = FilesDialog.Host(hostId)
        return true
    }

    fun openFilesList(): Boolean {
        if (!unlocked) return false
        dialog = FilesDialog.AllTransfers
        return true
    }

    fun closeFiles() {
        if (dialog is FilesDialog.Host) dialog = FilesDialog.Closed
    }

    fun closeFilesList() {
        if (dialog is FilesDialog.AllTransfers) dialog = FilesDialog.Closed
    }

    /** Prunes missing hosts only once the vault has finished loading so rotation preserves state. */
    fun pruneMissingHosts(hostsLoaded: Boolean, knownHostIds: Set<String>) {
        if (!hostsLoaded) return
        val selected = (dialog as? FilesDialog.Host)?.hostId
        if (selected != null && selected !in knownHostIds) {
            dialog = FilesDialog.Closed
        }
        val requestHost = when (val current = state) {
            is PickerState.Picking -> current.hostId
            is PickerState.Ready -> current.hostId
            PickerState.Idle -> null
        }
        if (requestHost != null && requestHost !in knownHostIds) {
            activeHostGeneration = 0L
            state = PickerState.Idle
        }
    }
}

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

/**
 * Owns the unlocked hub feedback queue across `LinkedScreen` detach (`onEnd()`),
 * closing it immediately on `lock()` and minting a fresh empty queue on `unlock()`.
 *
 * ```
 *   Locked(closed) --[unlock()]--> Unlocked(open Feedback)
 *     ^                                |        ^
 *     |                                +--------+ (survives onEnd() detach)
 *     +------------[lock()]------------+ (closes queue, discards backlog; unlock never resurrects)
 * ```
 */
internal class HubFeedbackState(
    private val newQueue: () -> Feedback,
) {
    var current by mutableStateOf(newQueue().apply { close() })
        private set

    fun onUnlock() {
        current.close()
        current = newQueue()
    }

    fun onLock() {
        current.close()
    }
}

/** Owns one unlocked library across activity recreation. Dismissal and locking end its lifetime. */
internal class LinkWorkspace(app: Application) : AndroidViewModel(app) {
    private val library = (app as? LinkLibraryOwner)?.library ?: error("Missing Link library")
    private val socket = library.socket
    private val deviceNames = library.deviceNames
    val vault = library.vault
    fun clearPlainAccess() = socket.clearPlainAccess()
    private val cache = app.cacheDir
    val access get() = identity.active
    var identity by mutableStateOf<AccessState>(AccessState.Locked)
        private set
    var connection by mutableStateOf<LinkConnection?>(null)
        private set
    val preview = PreviewController()
    internal val filePicker = FilePickerController<Uri>()
    private val hubFeedbackState = HubFeedbackState { Feedback(parentScope = viewModelScope) }
    val hubFeedback: Feedback get() = hubFeedbackState.current
    val transfers = TransferHub(viewModelScope, app)
    private val drafts = mutableMapOf<Pair<String, String>, SessionWork>()
    private var pairing: Pairing? = null
    var hub: HubController? = null
        private set

    fun createShell(host: Host, remote: Remote) {
        hub?.change(Attach(host, remote, true, null)) { vault.remember(remote) }
    }

    fun recoverShell(shell: Remote) {
        hub?.change {
            check(vault.remotes().none { it.id == shell.id } && vault.hosts().none { it.id == shell.id }) {
                "This shortcut already exists."
            }
            vault.remember(shell)
        }
    }

    fun terminateShell(host: Host, remote: Remote) {
        val current = access ?: return
        hub?.change {
            current.call(host.ticket, LinkOp.Terminate, remote.id)
            vault.forget(remote.id)
        }
    }

    fun removeShortcut(remote: Remote) { hub?.change { vault.forget(remote.id) } }
    fun clearHistory() { hub?.change { vault.clear() } }

    fun renameHost(host: Host, localName: String?, onError: ((String) -> Unit)? = null) {
        hub?.change(onError = onError) { deviceNames.set(host.id, localName) }
    }

    fun showAttachment(next: Attach?) {
        if (next == null) viewModelScope.launch(vault.io) { hubFeedback.perform { vault.resume(null) } }
        select(next)
        hub?.refresh()
    }

    fun pairing() = pairing ?: Pairing(viewModelScope, checkNotNull(access), vault).also { pairing = it }
    fun endPairing() {
        pairing?.close()
        pairing = null
    }

    fun retryPreview(entry: PreviewMachine<Uri>) {
        access?.let { preview.retry(viewModelScope, it, entry) }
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
        filePicker.onUnlock()
        hubFeedbackState.onUnlock()
        transfers.onUnlock(next)
        hub = HubController(
            viewModelScope,
            vault.io,
            hubFeedback,
            vault::loadHub,
            ::onHostsUpdated,
            deviceNames.current,
        ) {
            if (connection == null) select(it)
        }
        hub?.refresh()
    }

    private fun onHostsUpdated(hosts: List<Host>) {
        transfers.setHosts(hosts)
        preview.updateHosts(hosts)
        val active = connection ?: return
        val updated = hosts.find { it.id == active.attachment.host.id } ?: return
        if (updated != active.attachment.host) {
            active.update(active.attachment.copy(host = updated))
        }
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

    fun forget(host: Host) {
        hub?.change(before = { releaseHost(host) }) { vault.forget(host.id) }
    }

    private suspend fun releaseHost(host: Host) {
        filePicker.onHostForgotten(host.id)
        preview.forget(host.id)
        transfers.releaseHost(host)
    }

    fun lock() {
        val active = access
        identity = AccessState.Locked
        filePicker.onLock()
        hub?.close()
        hub = null
        hubFeedbackState.onLock()
        transfers.onLock()
        vault.clearMemoryCache()
        if (active == null) return
        endPairing()
        preview.close()
        select(null)
        socket.setUnlockedAccess(null)
        active.close()
    }

    override fun onCleared() = lock()
}
