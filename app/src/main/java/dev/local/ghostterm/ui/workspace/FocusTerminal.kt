package dev.local.ghostterm.ui.workspace

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalInput
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.core.config.effectiveBar
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.ui.terminal.FrozenScreen
import dev.local.ghostterm.ui.terminal.TerminalReaderHeader
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.local.ghostterm.ui.components.FeedbackBanner
import dev.local.ghostterm.ui.input.SharedImageBar
import dev.local.ghostterm.ui.input.ImageLibrary
import dev.local.ghostterm.ui.input.PasteIndicator
import dev.local.ghostterm.ui.input.rememberTerminalPaste
import dev.local.ghostterm.ui.shortcuts.BarModel
import dev.local.ghostterm.ui.shortcuts.TerminalShortcut
import dev.local.ghostterm.ui.shortcuts.TerminalShortcutBar
import dev.local.ghostterm.ui.shortcuts.barModel
import dev.local.ghostterm.ui.terminal.DictationButton
import dev.local.ghostterm.ui.terminal.DictationSubtitle
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalDisplay
import dev.local.ghostterm.ui.terminal.TerminalMenuAction
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.terminal.TerminalPort
import dev.local.ghostterm.ui.terminal.TerminalSelectionHeader
import dev.local.ghostterm.ui.terminal.TerminalSessionHeader
import dev.local.ghostterm.ui.terminal.TerminalView
import dev.local.ghostterm.ui.terminal.InputBinding
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.local.ghostterm.ui.terminal.tapShowsKeyboard
import dev.local.ghostterm.ui.terminal.terminalDictationAction
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun FocusTerminal(
    info: TerminalPane,
    binding: InputBinding,
    showKeyboardOnOpen: Boolean,
    onKeyboardRequested: () -> Unit,
    fontSize: Float,
    onFontSizeChange: (Float) -> Unit,
    workspace: WorkspaceNavigation,
    navigation: SessionNavigation,
    onClose: () -> Unit,
    onNewSession: (() -> Unit)?,
    onCopy: (String) -> Unit,
    onPaste: () -> ClipData?,
    onOpenLink: (Uri) -> Unit,
    onSystemBars: (fullscreen: Boolean) -> Unit,
) = key(info.id) {
    val services = LocalTerminalServices.current
    val feedback = services.feedback
    val session = binding.terminal
    val pasteController = binding.paste
    val pane = rememberViewport(session, workspace, showKeyboardOnOpen, onKeyboardRequested, onSystemBars)
    val snapshot = pane.snapshot
    val liveFrame = if (snapshot == null) session.frame.collectAsStateWithLifecycle() else null
    val notice = info.local?.let(::sessionOverlay)
    val keyboardHeight = WindowInsets.ime.getBottom(LocalDensity.current)
    val keyboardVisible = if (pane.reading) pane.hadKeyboard else keyboardHeight > 0
    val dictation = binding.dictation
    if (!pane.reading) LifecycleStartEffect(binding) {
        binding.focus()
        onStopOrDispose { binding.blur() }
    }
    val dictationState by dictation.state.collectAsStateWithLifecycle()
    val configState by services.config.observe().collectAsStateWithLifecycle()
    val input = remember(session) { TerminalInput(session) }
    val ctrl by input.ctrlLatched.collectAsStateWithLifecycle()
    val paste = rememberTerminalPaste(pasteController)
    var library by remember { mutableStateOf(false) }
    if (library) ImageLibrary { library = false }
    val interactive = !workspace.covered && !pane.reading
    val header = if (info.local == null) navigation else {
        val visible = interactive && !workspace.fullscreen && !pane.selecting && info.local.connected
        navigation.copy(context = foregroundLabel(session, visible))
    }
    val immersive = workspace.fullscreen
    val focus = remember { TerminalFocus() }
    val terminalInsets = if (immersive) WindowInsets.ime.only(WindowInsetsSides.Bottom) else WindowInsets.safeDrawing
    val barRows = remember(configState.config, immersive, keyboardVisible) {
        barModel(
            effectiveBar(configState.config, fullscreen = immersive, keyboardVisible = keyboardVisible),
            fullscreen = immersive,
            keyboardVisible = keyboardVisible,
        )
    }
    fun press(key: TerminalKey, modifiers: KeyModifiers = KeyModifiers()) =
        feedback.perform { input.key(key, modifiers) }

    fun enter(text: String) = feedback.perform { input.type(text) }
    fun pasteClipboard() {
        if (interactive && !pane.reading) paste.clipboard(onPaste)
    }
    val onDictation = if (!pane.reading) {
        terminalDictationAction(dictation, services.dictationEngines, dictationState, binding.engine())
    } else null
    val keepScreen = if (dictationState is DictationState.Recording) Modifier.keepScreenOn() else Modifier
    Box(Modifier.fillMaxSize().then(keepScreen)) {
        Column(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(terminalInsets),
        ) {
            if (snapshot != null) {
                val height = with(LocalDensity.current) { pane.headerHeight.toDp() }
                Column(Modifier.fillMaxWidth().height(height)) {
                    TerminalReaderHeader(info, header, { onCopy(snapshot.copy()) }, pane::closeReader)
                    navigation.statusBar?.invoke()
                    SharedImageBar(pasteController, info.destination, paused = true, readOnly = true)
                }
            } else {
                Column(Modifier.onSizeChanged { pane.headerHeight = it.height }) {
                    if (!immersive) FeedbackBanner(feedback)
                    if (!immersive) pane.Header(info, binding, header, workspace, onCopy, onClose,
                        fontSize, onFontSizeChange, ::pasteClipboard) { library = true }
                    if (interactive) SharedImageBar(pasteController, info.destination, navigation.inputPaused || notice != null)
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val margins = configState.config.terminal
                AndroidView(
                    modifier = Modifier.fillMaxSize().background(Color(0xff101214))
                        .padding(horizontal = if (immersive) 0.dp else 8.dp)
                        .absolutePadding(
                            left = margins.marginLeftDp.dp.coerceAtMost(maxWidth / 2),
                            top = margins.marginTopDp.dp.coerceAtMost(maxHeight / 2),
                        ),
                    factory = pane::createView,
                    update = { terminalView ->
                        // A live frame can invalidate this update before Compose switches modes.
                        val frozen = pane.snapshot
                        if (frozen != null) {
                            focus.update(terminalView, interactive = false, covered = true)
                            terminalView.read(frozen, onCopy)
                            return@AndroidView
                        }
                        val frame = liveFrame?.value ?: return@AndroidView
                        terminalView.bind(
                            display = TerminalDisplay(
                                frame = navigation.displayFrame?.invoke(frame) ?: frame,
                                fontSizeSp = fontSize,
                                inputSuspended = !interactive || notice != null || navigation.inputPaused,
                            ),
                            port = TerminalPort(
                                input = TerminalPort.Input(
                                    onInput = { if (interactive) enter(it) },
                                    onKey = { key, modifiers -> if (interactive) press(key, modifiers) },
                                    onPaste = ::pasteClipboard,
                                    onImage = if (interactive) paste.keyboardHandler else null,
                                    isCtrlLatched = input::isCtrlLatched,
                                ),
                                viewport = TerminalPort.Viewport(
                                    onGrid = { grid -> if (interactive && pane.gridReady) session.resize(grid) },
                                    onTouchScroll = { lines, x, y -> if (!pane.reading) session.scrollAt(lines, x, y) },
                                    onTap = { x, y, modifiers -> !pane.reading && input.tap(x, y, modifiers) },
                                    onOpenLink = { uri ->
                                        if (!pane.reading) {
                                            input.clearCtrl()
                                            feedback.perform { onOpenLink(uri) }
                                        }
                                    },
                                    onFontSizeChange = onFontSizeChange,
                                    keyboardOnTap = { tapShowsKeyboard(configState.config.bar.revealOnTap, it, info.local == null) },
                                ),
                                selection = TerminalPort.Selection(
                                    onScroll = { if (!pane.reading) session.scroll(it) },
                                    onSelect = { column, row, edit -> pane.selectCell(session, column, row, edit) },
                                    onSelectRange = { displayed, range -> pane.selectRange(session, displayed, range) },
                                    onCopySelection = { session.selectionText()?.let(onCopy) },
                                ),
                            ),
                        )
                        focus.update(terminalView, interactive, workspace.covered)
                        terminalView.reportGrid()
                    },
                )
                if (!pane.reading) {
                    notice?.let {
                        SessionOverlayBanner(
                            it,
                            Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                            onNewSession = onNewSession,
                        )
                    }
                    DictationSubtitle(dictationState, Modifier.align(Alignment.BottomCenter).padding(12.dp))
                    PasteIndicator(pasteController, Modifier.align(Alignment.BottomEnd).padding(8.dp))
                }
            }
            ShortcutRail(barRows, immersive, workspace, input, keyboardVisible, ctrl, pane, dictationState, onDictation)
        }
        // A custom config can hide the entire shortcut bar, including its sidebar button.
        if (immersive) FullscreenOverlay(feedback, barRows.visible, workspace.openDrawer)
    }
}

/**
 * Soft-keyboard suppression and grid-delivery gate across overlays and the reader.
 *
 * ```
 *   Ready --[cover(visible=true)]--> Suppressed --[restore()]--> Restoring --[ime/timeout]--> Ready
 *     ^                                  ^                           |                          ^
 *     |                                  +---------[cover()]---------+                          |
 *     |                                                                                         |
 *     +--[closeReader(height>0)]--> RestoringReader --[ime/timeout]-----------------------------+
 *                                      |       ^
 *                                 [cover()] [restore()]
 *                                      v       |
 *                                  SuppressedReader
 * ```
 */
internal enum class KeyboardPhase {
    Ready, Suppressed, SuppressedReader, Restoring, RestoringReader;

    fun cover(visible: Boolean): KeyboardPhase = when (this) {
        Ready -> if (visible) Suppressed else Ready
        Suppressed, Restoring -> Suppressed
        SuppressedReader, RestoringReader -> SuppressedReader
    }

    fun restore(): KeyboardPhase = when (this) {
        Suppressed -> Restoring
        SuppressedReader -> RestoringReader
        Ready, Restoring, RestoringReader -> this
    }
}

private class TerminalViewport(
    readerHeight: MutableIntState, ime: MutableState<KeyboardPhase>,
) {
    var snapshot by mutableStateOf<FrozenScreen?>(null)
        private set
    var headerHeight = 0
    private var readerKeyboardHeight by readerHeight
    val hadKeyboard get() = readerKeyboardHeight > 0
    private var keyboard by ime
    val reading get() = snapshot != null
    val gridReady get() = keyboard == KeyboardPhase.Ready
    private var view by mutableStateOf<TerminalView?>(null)
    var selecting by mutableStateOf(false)
        private set
    private var menuKeyboardHeight by mutableIntStateOf(0)

    fun createView(context: android.content.Context) = TerminalView(context).also { view = it }

    fun selectCell(session: TerminalSession, column: Int, row: Int, edit: SelectionEdit): Boolean =
        session.selectCell(column, row, edit).also { selecting = it }

    fun selectRange(session: TerminalSession, displayed: dev.local.ghostterm.core.Frame, range: dev.local.ghostterm.core.CellRange): Boolean =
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
        val immersive = fullscreen
        DisposableEffect(immersive, workspace.covered) {
            onSystemBars(immersive && !workspace.covered)
            onDispose { onSystemBars(false) }
        }
        DisposableEffect(session) {
            onDispose { session.selectCell(0, 0, SelectionEdit.Clear) }
        }
        LaunchedEffect(showKeyboardOnOpen, interactive, view) {
            val terminal = view ?: return@LaunchedEffect
            if (interactive && showKeyboardOnOpen) {
                if (gridReady) terminal.requestKeyboardOnWindowFocus()
                onKeyboardRequested()
            }
        }
        LaunchedEffect(workspace.covered, view, reading) {
            val terminal = view ?: return@LaunchedEffect
            if (workspace.covered) {
                keyboard = keyboard.cover(!reading && liveKeyboardHeight > 0)
                terminal.hideKeyboard()
            } else if (interactive) {
                keyboard = keyboard.restore()
                val reader = keyboard == KeyboardPhase.RestoringReader
                if (reader) terminal.performClick()
                else if (!gridReady) terminal.requestKeyboardOnWindowFocus()
                if (!gridReady) {
                    val minimum = if (reader) readerKeyboardHeight else 1
                    withTimeoutOrNull(900) { snapshotFlow { liveKeyboardHeight }.first { it >= minimum } }
                    keyboard = KeyboardPhase.Ready
                    // The final size change can arrive while resize delivery is suspended.
                    terminal.reportGrid()
                }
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
        readerKeyboardHeight = menuKeyboardHeight
        snapshot = screen
        terminal.read(screen, onCopy)
    }

    fun closeReader() {
        keyboard = if (readerKeyboardHeight > 0) KeyboardPhase.RestoringReader else KeyboardPhase.Ready
        snapshot = null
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
            keyboard = keyboard.cover(menuKeyboardHeight > 0)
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
private fun rememberViewport(
    session: TerminalSession, workspace: WorkspaceNavigation, showKeyboardOnOpen: Boolean,
    onKeyboardRequested: () -> Unit, onSystemBars: (Boolean) -> Unit,
): TerminalViewport {
    val readerHeight = remember { mutableIntStateOf(0) }
    val restore = rememberSaveable { mutableStateOf(KeyboardPhase.Ready) }
    val pane = remember { TerminalViewport(readerHeight, restore) }
    pane.Bind(session, workspace, showKeyboardOnOpen, onKeyboardRequested, onSystemBars)
    return pane
}

@Composable
private fun ShortcutRail(
    barRows: BarModel, immersive: Boolean, workspace: WorkspaceNavigation, input: TerminalInput,
    keyboardVisible: Boolean, ctrl: Boolean, pane: TerminalViewport, dictationState: DictationState,
    onDictation: (() -> Unit)?,
) {
    val feedback = LocalTerminalServices.current.feedback
    val railInsets = if (immersive) {
        Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
    } else Modifier
    TerminalShortcutBar(
        model = barRows,
        ctrlLatched = ctrl,
        keyboardVisible = keyboardVisible,
        expandedAllowed = true,
        dictation = { label, description ->
            if (onDictation != null) {
                DictationButton(dictationState, label, description, onDictation)
            }
        },
        modifier = if (pane.reading) railInsets.clearAndSetSemantics {} else railInsets,
        sidebar = if (immersive) ({ SidebarButton(workspace.openDrawer) }) else null,
        onShortcut = { shortcut ->
            if (pane.reading || workspace.covered) return@TerminalShortcutBar
            when (shortcut) {
                is TerminalShortcut.Key -> feedback.perform { input.key(shortcut.key) }
                is TerminalShortcut.Send -> feedback.perform { input.sendLiteral(shortcut.text) }
                TerminalShortcut.ToggleCtrl -> input.toggleCtrl()
                TerminalShortcut.Interrupt -> feedback.perform { input.type("\u0003") }
                TerminalShortcut.ToggleKeyboard -> pane.toggleKeyboard(keyboardVisible)
                TerminalShortcut.ExitFullscreen -> workspace.setFullscreen(false)
            }
        },
    )
}

@Composable
private fun BoxScope.FullscreenOverlay(feedback: Feedback, barVisible: Boolean, open: () -> Unit) {
    Row(Modifier.align(Alignment.TopStart).displayCutoutPadding()) {
        if (!barVisible) SidebarButton(open)
        FeedbackBanner(feedback)
    }
}

@Composable
private fun SidebarButton(open: () -> Unit) {
    FilledTonalIconButton(
        onClick = open,
        modifier = Modifier.size(48.dp).semantics { contentDescription = "Open sidebar" },
    ) { WorkspaceGlyph(WorkspaceIcon.Menu) }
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

    fun update(view: TerminalView, interactive: Boolean, covered: Boolean) {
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
