package dev.local.ghostterm.ui.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.ui.terminal.FrozenScreen
import dev.local.ghostterm.ui.terminal.InputBinding
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalMenuAction
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.terminal.TerminalSelectionHeader
import dev.local.ghostterm.ui.terminal.TerminalSessionHeader
import dev.local.ghostterm.ui.terminal.TerminalView
import kotlinx.coroutines.flow.first

/** One per shell. Keep focus, Reader and keyboard lifetimes independent. */
internal class TerminalViewport(private val keyboard: KeyboardGate) {
    private val focus = TerminalFocus()
    var snapshot by mutableStateOf<FrozenScreen?>(null)
        private set
    private var headerHeight = 0
    val hadKeyboard get() = keyboard.pendingHeight > 0
    val reading get() = snapshot != null
    private var view by mutableStateOf<TerminalView?>(null)
    var selecting by mutableStateOf(false)
        private set
    private var menuKeyboardHeight by mutableIntStateOf(0)

    fun createView(context: android.content.Context) = TerminalView(context).also { view = it }

    fun resize(session: TerminalSession, grid: Grid, covered: Boolean) {
        if (!covered && !reading && keyboard.ready) session.resize(grid)
    }

    fun present(
        terminal: TerminalView, covered: Boolean, copy: (String) -> Unit,
        liveFrame: Frame?, bindLive: (Frame) -> Unit,
    ) {
        val frozen = snapshot
        if (frozen != null) {
            focus.update(terminal, covered = true)
            terminal.read(frozen, copy)
        } else if (liveFrame != null) {
            bindLive(liveFrame)
            focus.update(terminal, covered)
            if (!covered && keyboard.ready) terminal.reportGrid()
        }
    }

    fun selectCell(session: TerminalSession, column: Int, row: Int, edit: SelectionEdit): Boolean =
        session.selectCell(column, row, edit).also { selecting = it }

    fun selectRange(session: TerminalSession, displayed: Frame, range: CellRange): Boolean =
        session.selectRange(displayed, range).also { selecting = it }

    fun toggleKeyboard(visible: Boolean) {
        if (visible) view?.hideKeyboard() else view?.performClick()
    }

    @Composable
    fun Bind(
        session: TerminalSession, workspace: WorkspaceNavigation, showKeyboardOnOpen: Boolean,
        onKeyboardRequested: () -> Unit, onSystemBars: (Boolean) -> Unit,
    ) {
        val liveKeyboardHeight by rememberUpdatedState(WindowInsets.ime.getBottom(LocalDensity.current))
        val fullscreen = workspace.fullscreen
        val interactive = !workspace.covered && !reading
        DisposableEffect(fullscreen, workspace.covered) {
            onSystemBars(fullscreen && !workspace.covered)
            onDispose { onSystemBars(false) }
        }
        DisposableEffect(session) {
            onDispose { session.selectCell(0, 0, SelectionEdit.Clear) }
        }
        LaunchedEffect(showKeyboardOnOpen, interactive, view) {
            val terminal = view ?: return@LaunchedEffect
            if (interactive && showKeyboardOnOpen) {
                if (keyboard.ready) terminal.requestKeyboardOnWindowFocus()
                onKeyboardRequested()
            }
        }
        LaunchedEffect(workspace.covered, view, reading) {
            val terminal = view ?: return@LaunchedEffect
            if (workspace.covered) {
                if (!reading) keyboard.cover(liveKeyboardHeight)
                terminal.hideKeyboard()
            } else if (interactive) {
                keyboard.restore(
                    request = terminal::requestKeyboardOnWindowFocus,
                    awaitHeight = { minimum -> snapshotFlow { liveKeyboardHeight }.first { it >= minimum } },
                    reportGrid = terminal::reportGrid,
                )
            }
        }

        BackHandler(enabled = !workspace.covered && reading) {
            if (view?.clearReaderSelection() != true) closeReader()
        }
        BackHandler(enabled = !workspace.covered && !reading && (fullscreen || selecting)) {
            if (selecting) clearSelection(session) else workspace.setFullscreen(false)
        }
    }

    private fun clearSelection(session: TerminalSession) {
        session.selectCell(0, 0, SelectionEdit.Clear)
        selecting = false
        view?.selectionCleared()
    }

    private fun openReader(binding: InputBinding, onCopy: (String) -> Unit) {
        val terminal = view ?: return
        val screen = terminal.captureLastDrawn() ?: return
        binding.blur()
        keyboard.cover(menuKeyboardHeight)
        snapshot = screen
        terminal.read(screen, onCopy)
    }

    fun closeReader() {
        snapshot = null
    }

    @Composable
    fun HeaderSlot(
        liveHeader: @Composable () -> Unit,
        readerHeader: @Composable () -> Unit,
    ) {
        if (reading) {
            val height = with(LocalDensity.current) { headerHeight.toDp() }
            Column(Modifier.fillMaxWidth().height(height)) { readerHeader() }
        } else {
            Column(Modifier.onSizeChanged { headerHeight = it.height }) { liveHeader() }
        }
    }

    @Composable
    fun Header(
        info: TerminalPane, binding: InputBinding, navigation: SessionNavigation, workspace: WorkspaceNavigation,
        onCopy: (String) -> Unit, onClose: () -> Unit, fontSize: Float, onFontSizeChange: (Float) -> Unit,
        pasteClipboard: () -> Unit, library: () -> Unit,
    ) {
        val session = binding.terminal
        val keyboardHeight = WindowInsets.ime.getBottom(LocalDensity.current)
        fun settings(tab: WorkspaceTab) {
            keyboard.cover(menuKeyboardHeight)
            workspace.show(tab)
        }
        if (selecting) {
            TerminalSelectionHeader(
                onCopy = {
                    session.selectionText()?.let(onCopy)
                    clearSelection(session)
                },
                onCancel = { clearSelection(session) },
            )
        } else {
            TerminalSessionHeader(
                session = info,
                navigation = navigation,
                onFullscreen = { workspace.setFullscreen(true) },
                onOpenMenu = { menuKeyboardHeight = keyboardHeight },
                onDetach = onClose,
                actions = listOfNotNull(
                    TerminalMenuAction("Reader", { openReader(binding, onCopy) }),
                    TerminalMenuAction("Live output") { session.scroll(0) },
                    TerminalMenuAction("Smaller text") { onFontSizeChange((fontSize - 1).coerceAtLeast(7f)) },
                    TerminalMenuAction("Larger text") { onFontSizeChange((fontSize + 1).coerceAtMost(26f)) },
                    TerminalMenuAction("Copy screen") { onCopy(session.frame.value.text()) },
                    TerminalMenuAction("Paste", pasteClipboard),
                    TerminalMenuAction("Saved images") { library() },
                    TerminalMenuAction("Dictation settings") { settings(WorkspaceTab.Dictation) },
                    TerminalMenuAction("Terminal config") { settings(WorkspaceTab.Config) },
                    TerminalMenuAction("Rename session", navigation.rename),
                    if (info.local != null) TerminalMenuAction("Close session", onClose) else null,
                ),
            )
        }
    }
}

@Composable
internal fun rememberViewport(
    session: TerminalSession, workspace: WorkspaceNavigation, showKeyboardOnOpen: Boolean,
    onKeyboardRequested: () -> Unit, onSystemBars: (Boolean) -> Unit,
): TerminalViewport {
    val gate = rememberSaveable(saver = Saver(
        save = { gate: KeyboardGate -> gate.pendingHeight },
        restore = { KeyboardGate(it) },
    )) { KeyboardGate() }
    val pane = remember(gate) { TerminalViewport(gate) }
    pane.Bind(session, workspace, showKeyboardOnOpen, onKeyboardRequested, onSystemBars)
    return pane
}

/**
 * Hardware focus preservation across covering overlays.
 *
 * ```
 *   Idle --[covered & hasFocus]--> Captured --[interactive]--> Idle (requestFocus)
 * ```
 *
 * Hardware focus and soft keyboard visibility are independent. Capture focus before disabling it.
 */
private class TerminalFocus {
    private enum class Phase { Idle, Captured }
    private var phase = Phase.Idle

    fun update(view: TerminalView, covered: Boolean) {
        val interactive = !covered
        if (covered && view.hasFocus()) phase = Phase.Captured
        view.isFocusableInTouchMode = interactive
        view.isFocusable = interactive
        view.importantForAccessibility = if (interactive) android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (interactive && phase == Phase.Captured) {
            phase = Phase.Idle
            view.requestFocus()
        }
    }
}
