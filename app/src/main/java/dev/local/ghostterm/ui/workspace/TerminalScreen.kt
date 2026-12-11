package dev.local.ghostterm.ui.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.dictation.Recorder
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.ui.FocusTerminal

@Composable
internal fun TerminalScreen(
    state: WorkspaceState,
    current: SessionInfo,
    actions: Workspace,
    window: WorkspaceWindow,
    feedback: Feedback,
    dictationEngines: DictationEngines,
    dictationStore: DictationStore,
    recorder: Recorder,
    config: ConfigStore,
    openDrawer: () -> Unit,
) = key(current.id) {
    val session = remember(current.id) { actions.attach(current.id) }
    if (session != null) {
        FocusTerminal(
            info = current,
            session = session,
            showKeyboardOnOpen = state.keyboardSession == current.id,
            onKeyboardRequested = actions::keyboardRequested,
            fontSize = state.fontSize,
            onFontSizeChange = actions::resizeFont,
            fullscreen = state.fullscreen,
            drawerOpen = state.drawerOpen,
            onFullscreen = actions::setFullscreen,
            onOpenDrawer = openDrawer,
            onRename = { actions.rename(current) },
            onClose = { actions.close(current.id) },
            onNewSession = { actions.reopen(current) },
            onCopy = { window.copy("Terminal", it, false) },
            onPaste = window.clip,
            onOpenLink = window.openInBrowser,
            onSystemBars = window.systemBars,
            feedback = feedback,
            dictationEngines = dictationEngines,
            dictationStore = dictationStore,
            recorder = recorder,
            config = config,
        )
    }
}
