package dev.local.ghostterm.ui.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/** A cold stream. Every subscription samples immediately and owns its own delay. */
private fun TerminalSession.foregroundLabels(io: CoroutineDispatcher) = flow {
    while (true) {
        emit(withContext(io) { foreground() }?.let { listOfNotNull(it.program, it.directory).joinToString(" · ") })
        delay(2_500)
    }
}.distinctUntilChanged()

/** Keep the last label in Reader without keeping its poller alive. */
@Composable
internal fun foregroundLabel(session: TerminalSession, visible: Boolean): String? {
    val io = LocalTerminalServices.current.dispatchers.io
    val labels = remember(session, visible, io) {
        if (visible) session.foregroundLabels(io) else emptyFlow()
    }
    val label by labels.collectAsStateWithLifecycle(initialValue = null)
    return label
}
