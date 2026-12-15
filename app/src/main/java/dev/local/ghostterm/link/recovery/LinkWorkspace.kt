package dev.local.ghostterm.link

import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.terminal.SessionWork
import kotlinx.coroutines.withContext

/** Owns one unlocked library across activity recreation. Dismissal and locking end its lifetime. */
internal class LinkWorkspace(app: Application) : AndroidViewModel(app) {
    private val socket = Library.execSocket(app)
    private val vault = Library.vault(app)
    private val cache = app.cacheDir
    var access by mutableStateOf<LinkAccess?>(null)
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

    fun unlock(next: LinkAccess) {
        lock()
        socket.setUnlockedAccess(next)
        access = next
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
        val active = access ?: return
        endPairing()
        preview.close()
        select(null)
        transfers.values.forEach { it.cancel() }
        transfers.clear()
        socket.setUnlockedAccess(null)
        active.close()
        access = null
    }

    override fun onCleared() = lock()
}
