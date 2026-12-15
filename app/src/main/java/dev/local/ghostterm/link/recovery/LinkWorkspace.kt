package dev.local.ghostterm.link

import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.terminal.SessionWork
import kotlinx.coroutines.withContext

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
    private val transfers = mutableMapOf<String, HostTransfer>()
    private val drafts = mutableMapOf<Pair<String, String>, SessionWork>()
    private var pairing: Pairing? = null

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

    fun transfer(host: Host): HostTransfer = transfers.getOrPut(host.id) {
        HostTransfer(viewModelScope, getApplication<Application>(), checkNotNull(access), host)
    }

    suspend fun forget(host: Host) {
        if (preview.current?.host?.id == host.id) preview.close()
        transfers.remove(host.id)?.stop()
        withContext(terminalIo) { vault.forget(host.id) }
    }

    fun lock() {
        val active = access
        identity = AccessState.Locked
        if (active == null) return
        endPairing()
        preview.close()
        select(null)
        transfers.values.forEach { it.cancel() }
        transfers.clear()
        socket.setUnlockedAccess(null)
        active.close()
    }

    override fun onCleared() = lock()
}
