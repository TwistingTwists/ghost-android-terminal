package dev.local.ghostterm.ui.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** A cold stream. Every subscription samples immediately and owns its own delay. */
private fun TerminalSession.foregroundLabels() = flow {
    while (true) {
        emit(foreground()?.let { listOfNotNull(it.program, it.directory).joinToString(" · ") })
        delay(2_500)
    }
}.distinctUntilChanged().flowOn(terminalIo)

/** Keep the last label in Reader without keeping its poller alive. */
@Composable
internal fun foregroundLabel(session: TerminalSession, visible: Boolean): String? {
    val labels = remember(session, visible) {
        if (visible) session.foregroundLabels() else emptyFlow()
    }
    val label by labels.collectAsStateWithLifecycle(initialValue = null)
    return label
}
