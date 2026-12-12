package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SessionActions(
    private val sessions: Sessions,
    private val mutableState: MutableStateFlow<WorkspaceState>,
    private val scope: CoroutineScope,
    private val attach: (SessionId) -> TerminalSession?,
) {
    suspend fun foreground(id: SessionId) = withContext(terminalIo) { attach(id)?.foreground() }

    fun choose(open: Boolean) {
        mutableState.update { it.copy(choosing = open) }
    }

    fun pin(id: SessionId) {
        mutableState.update {
            it.copy(pinned = if (id in it.pinned) it.pinned - id else it.pinned + id)
        }
    }

    fun cancelClose() {
        mutableState.update { it.copy(confirmClose = null) }
    }

    fun requestClose(id: SessionId) {
        val info = sessions.list.value.find { it.id == id } ?: return
        if (info.exitCode != null) return close(id)
        scope.launch {
            val program = foreground(id)?.program
            if (info.canCloseDirectly(program)) close(id)
            else mutableState.update { it.copy(confirmClose = id) }
        }
    }

    fun closeExited() {
        mutableState.value.sessions.filter { it.exitCode != null && it.id !in mutableState.value.pinned }
            .forEach { close(it.id) }
    }

    fun close(id: SessionId) {
        val active = mutableState.value.current?.id == id
        mutableState.update { it.copy(pinned = it.pinned - id, confirmClose = null) }
        sessions.close(id)
        if (active && sessions.list.value.isEmpty()) {
            mutableState.update { it.copy(fullscreen = false, drawerOpen = false) }
        }
    }
}
