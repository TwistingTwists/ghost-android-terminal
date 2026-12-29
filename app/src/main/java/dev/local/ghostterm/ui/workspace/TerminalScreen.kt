package dev.local.ghostterm.ui.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.reader.LocalHistoryStore
import dev.local.ghostterm.ui.notices.LocalAmbientNotices
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.terminal.feedbackNoticeCandidate
import kotlinx.coroutines.launch

@Composable
internal fun TerminalScreen(
    state: WorkspaceState,
    current: SessionInfo,
    actions: Workspace,
    window: WorkspaceWindow,
    navigation: WorkspaceNavigation,
) = key(current.id) {
    val session = remember(current.id) { actions.attach(current.id) }
    if (session != null) {
        val scope = rememberCoroutineScope()
        val historyStore = LocalHistoryStore.current
        val services = LocalTerminalServices.current
        val ambient = LocalAmbientNotices.current
        val workspaceReceipt by actions.workspaceFeedback.observe().collectAsStateWithLifecycle()
        val combinedNotices = remember(ambient.receipts, actions.workspaceFeedback, workspaceReceipt) {
            buildList(ambient.receipts.size + 1) {
                addAll(ambient.receipts)
                workspaceReceipt?.let { add(feedbackNoticeCandidate(actions.workspaceFeedback, it)) }
            }
        }
        val workspaceDialogOpen = state.pendingClose != null ||
            state.choosing ||
            state.pendingRename != null
        HistoryOrTerminal(session, current, state.fontSize, navigation.drawerButton, backEnabled = !navigation.covered) {
            FocusTerminal(
                info = TerminalPane(current),
                binding = services.localWork.bind(current, session, services),
                showKeyboardOnOpen = state.keyboardSession == current.id,
                onKeyboardRequested = actions::keyboardRequested,
                fontSize = state.fontSize,
                onFontSizeChange = actions::resizeFont,
                workspace = navigation,
                navigation = SessionNavigation(
                    count = state.count,
                    add = { actions.open(current.environment) },
                    choose = { actions.sessionActions().choose(true) },
                    step = { delta -> state.neighbor(delta)?.let(actions::select) },
                    rename = { actions.rename(current) },
                    open = navigation.toggleDrawer,
                    context = null,
                    readHistory = { privateMode ->
                        scope.launch(services.dispatchers.io) {
                            if (privateMode) historyStore.privateMode(current.id.value, true)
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
                liveChipsProvider = ambient.liveChipsProvider,
                notices = combinedNotices,
                noticeCovered = workspaceDialogOpen || ambient.covered,
                onOpenTransfers = ambient.onOpenTransfers,
            )
        }
    }
}
