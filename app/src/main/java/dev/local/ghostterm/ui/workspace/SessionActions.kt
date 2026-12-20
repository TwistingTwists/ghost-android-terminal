package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.TerminalSession
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SessionActions(
    private val sessions: Sessions,
    private val mutableState: MutableStateFlow<WorkspaceState>,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val attach: (SessionId) -> TerminalSession?,
) {
    suspend fun foreground(id: SessionId) = withContext(io) { attach(id)?.foreground() }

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
        scope.launch {
            val program = foreground(id)?.program
            if (info.canCloseDirectly(program)) close(id)
            else mutableState.update { if (it.session(id) != null) it.copy(confirmClose = id) else it }
        }
    }

    fun close(id: SessionId) {
        sessions.close(id)
    }
}
