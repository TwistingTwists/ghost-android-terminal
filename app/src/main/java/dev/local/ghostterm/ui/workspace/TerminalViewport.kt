package dev.local.ghostterm.ui.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.ui.terminal.FrozenScreen
import dev.local.ghostterm.ui.terminal.InputBinding
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalMenuAction
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.terminal.TerminalSelectionActions
import dev.local.ghostterm.ui.terminal.TerminalSessionHeader
import dev.local.ghostterm.ui.terminal.TerminalView
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** One per shell. Keep focus, Reader and keyboard lifetimes independent. */
internal class TerminalViewport(private val keyboard: KeyboardGate) {
    private val focus = TerminalFocus()
    private var imeGrid: ImeGridGate? = null
    var snapshot by mutableStateOf<FrozenScreen?>(null)
        private set
    private var headerHeight = 0
    val hadKeyboard get() = keyboard.pendingHeight > 0
    val reading get() = snapshot != null
    private var view by mutableStateOf<TerminalView?>(null)
    val selecting get() = !reading && view?.selection?.active != null
    private var menuKeyboardHeight by mutableIntStateOf(0)

    fun createView(context: android.content.Context) = TerminalView(context).also { view ->
        view.inputFocus.onKeyboardDismissed = keyboard::dismiss
        this.view = view
    }

    fun resize(session: TerminalSession, grid: Grid, covered: Boolean) {
        if (!covered && !reading && keyboard.ready && imeGrid?.ready == true) session.resize(grid)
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
            // Snapshot the platform inset before removing focus can start the hide animation.
            if (covered && terminal.hasFocus() && keyboard.ready) {
                val insets = ViewCompat.getRootWindowInsets(terminal)
                keyboard.cover(insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0)
            }
            bindLive(liveFrame)
            focus.update(terminal, covered)
            if (!covered && keyboard.ready) terminal.reportGrid()
        }
    }

    fun stopScroll() { view?.stopScroll() }

    fun toggleKeyboard(visible: Boolean) {
        if (visible) view?.hideKeyboard() else view?.performClick()
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    fun Bind(
        session: TerminalSession, workspace: WorkspaceNavigation, showKeyboardOnOpen: Boolean,
        onKeyboardRequested: () -> Unit, onSystemBars: (Boolean) -> Unit,
    ) {
        val ime = WindowInsets.ime
        val density = LocalDensity.current
        val target = WindowInsets.imeAnimationTarget
        val imeHeight = ime.getBottom(density)
        val previousIme = remember(view) { mutableIntStateOf(imeHeight) }
        LaunchedEffect(view, imeHeight, workspace.covered, reading) {
            if (view == null) return@LaunchedEffect
            val previous = previousIme.intValue
            previousIme.intValue = imeHeight
            if (previous > 0 && imeHeight == 0 && !workspace.covered && !reading) keyboard.dismiss()
        }
        LaunchedEffect(session, view, ime, target, density) {
            val terminal = view ?: return@LaunchedEffect
            val read = { ImeGridGate.Insets(ime.getBottom(density), target.getBottom(density)) }
            val gate = ImeGridGate(read)
            imeGrid = gate
            gate.observe(snapshotFlow(read), awaitLayout = { moving ->
                // A canceled animation can leave a stale target. Accept a quiet height in that case.
                if (moving) delay(120)
                // Allow the shortcut rail to recompose and the terminal to finish layout.
                withFrameNanos { }
                withFrameNanos { }
            }, reportGrid = terminal::reportGrid)
        }
        val fullscreen = workspace.fullscreen
        val interactive = !workspace.covered && !reading
        DisposableEffect(fullscreen, workspace.covered) {
            onSystemBars(fullscreen && !workspace.covered)
            onDispose { onSystemBars(false) }
        }
        if (view?.selection?.selected == true) workspace.ReserveSelectionEdge()
        DisposableEffect(session) {
            onDispose { view?.selection?.clear() }
        }
        LaunchedEffect(showKeyboardOnOpen, interactive, view) {
            val terminal = view ?: return@LaunchedEffect
            if (interactive && showKeyboardOnOpen) {
                if (keyboard.ready) terminal.requestKeyboardOnWindowFocus()
                onKeyboardRequested()
            }
        }
        LaunchedEffect(workspace.covered, view, reading, ime, density) {
            val terminal = view ?: return@LaunchedEffect
            if (workspace.covered) {
                if (!reading) keyboard.cover(ime.getBottom(density))
                terminal.hideKeyboard()
            } else if (interactive) {
                keyboard.restore(
                    request = terminal::requestKeyboardOnWindowFocus,
                    awaitHeight = { minimum -> snapshotFlow { ime.getBottom(density) }.first { it >= minimum } },
                    reportGrid = terminal::reportGrid,
                )
            }
        }

        BackHandler(enabled = !workspace.covered && reading) {
            if (view?.clearReaderSelection() != true) closeReader()
        }
        BackHandler(enabled = !workspace.covered && !reading && (fullscreen || selecting)) {
            if (selecting) view?.selection?.clear() else workspace.setFullscreen(false)
        }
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
        val ime = WindowInsets.ime
        val density = LocalDensity.current
        val attempt = view?.selection?.active
        val selection = remember(attempt) {
            attempt?.let { active ->
                TerminalSelectionActions(
                    onCopy = { view?.selection?.copy(active) },
                    onCancel = { view?.selection?.clear(active) },
                )
            }
        }
        fun settings(tab: WorkspaceTab) {
            keyboard.cover(menuKeyboardHeight)
            workspace.show(tab)
        }
        TerminalSessionHeader(
            session = info,
            navigation = navigation,
            onFullscreen = { workspace.setFullscreen(true) },
            onOpenMenu = { menuKeyboardHeight = ime.getBottom(density) },
            onDetach = onClose,
            actions = listOfNotNull(
                TerminalMenuAction("Reader", { openReader(binding, onCopy) }),
                TerminalMenuAction("Live output", binding.reading::live),
                TerminalMenuAction("Smaller text") { onFontSizeChange((fontSize - 1).coerceAtLeast(7f)) },
                TerminalMenuAction("Larger text") { onFontSizeChange((fontSize + 1).coerceAtMost(26f)) },
                TerminalMenuAction("Copy screen") { onCopy((view?.frame ?: session.frame.value).text()) },
                TerminalMenuAction("Paste", pasteClipboard),
                TerminalMenuAction("Saved images") { library() },
                TerminalMenuAction("Dictation settings") { settings(WorkspaceTab.Dictation) },
                TerminalMenuAction("Terminal config") { settings(WorkspaceTab.Config) },
                TerminalMenuAction("Rename session", navigation.rename),
                if (info.local != null) TerminalMenuAction("Close session", onClose) else null,
            ),
            selection = selection,
        )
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
 *   Idle --[covered]--> Captured --[interactive]--> Idle (requestHardwareFocus)
 * ```
 *
 * Hardware focus and soft keyboard visibility are independent. Capture focus before disabling it;
 * TerminalInputFocus keeps the request pending until the view can actually take focus again.
 */
private class TerminalFocus {
    private enum class Phase { Idle, Captured }
    private var phase = Phase.Idle

    fun update(view: TerminalView, covered: Boolean) {
        val interactive = !covered
        if (covered) {
            phase = Phase.Captured
            view.inputFocus.cancelHardwareFocus()
        }
        view.isFocusableInTouchMode = interactive
        view.isFocusable = interactive
        view.importantForAccessibility = if (interactive) android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (interactive && phase == Phase.Captured) {
            phase = Phase.Idle
            view.inputFocus.requestHardwareFocus()
        }
    }
}
