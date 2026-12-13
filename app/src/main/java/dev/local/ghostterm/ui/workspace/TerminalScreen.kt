package dev.local.ghostterm.ui.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import androidx.compose.runtime.remember
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.input.PasteCapabilities
import dev.local.ghostterm.runtime.LocalImageStore
import dev.local.ghostterm.ui.input.rememberPasteController
import dev.local.ghostterm.core.dictation.Recorder
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.ui.FocusTerminal
import dev.local.ghostterm.ui.TerminalPane
import dev.local.ghostterm.ui.SessionNavigation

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
    navigation: WorkspaceNavigation,
) = key(current.id) {
    val session = remember(current.id) { actions.attach(current.id) }
    if (session != null) {
        val scope = rememberCoroutineScope()
        val app = androidx.compose.ui.platform.LocalContext.current.applicationContext
        HistoryOrTerminal(session, current, state.fontSize, navigation.openDrawer) {
            val owner = LocalLifecycleOwner.current
            val context by produceState<String?>(null, owner, current.connected) {
                value = null
                if (current.connected) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        value = actions.sessionActions().foreground(current.id)?.let {
                            listOfNotNull(it.program, it.directory).joinToString(" · ")
                        }
                        delay(2500)
                    }
                }
            }
            FocusTerminal(
                info = TerminalPane(current),
                session = session,
                pasteController = rememberPasteController(
                    session, PasteCapabilities.TextAndImages,
                    remember(app, current.environment) { LocalImageStore(app.filesDir, current.environment) },
                ),
                showKeyboardOnOpen = state.keyboardSession == current.id,
                onKeyboardRequested = actions::keyboardRequested,
                fontSize = state.fontSize,
                onFontSizeChange = actions::resizeFont,
                fullscreen = state.fullscreen,
                drawerOpen = navigation.covered,
                onFullscreen = actions::setFullscreen,
                navigation = SessionNavigation(
                    count = state.count,
                    add = { actions.open(current.environment) },
                    choose = { actions.sessionActions().choose(true) },
                    step = { delta -> state.neighbor(delta)?.let(actions::select) },
                    rename = { actions.rename(current) },
                    open = navigation.openDrawer,
                    context = context,
                    readHistory = { privateMode ->
                        scope.launch(terminalIo) {
                            if (privateMode) dev.local.ghostterm.link.Library.vault(app).privateMode(current.id.value, true)
                            session.history?.freeze()
                        }
                    },
                ),
                onClose = { actions.sessionActions().requestClose(current.id) },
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
}
