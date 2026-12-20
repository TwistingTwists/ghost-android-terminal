package dev.local.ghostterm.ui.workspace

import android.content.ClipData
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.SessionSelection
import dev.local.ghostterm.core.SelectionToken
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.TerminalInput
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.config.effectiveBar
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.ui.terminal.TerminalReaderHeader
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.local.ghostterm.core.input.PasteController
import dev.local.ghostterm.core.input.PasteNotice
import dev.local.ghostterm.core.input.PasteState
import dev.local.ghostterm.ui.input.ImageLibrary
import dev.local.ghostterm.ui.input.LocalSharedImages
import dev.local.ghostterm.ui.input.SharedImageBar
import dev.local.ghostterm.ui.input.TerminalPaste
import dev.local.ghostterm.ui.input.noticeCandidate
import dev.local.ghostterm.ui.input.pasteLabel
import dev.local.ghostterm.ui.input.rememberTerminalPaste
import dev.local.ghostterm.ui.notices.LiveChip
import dev.local.ghostterm.ui.notices.NoticeCandidate
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import dev.local.ghostterm.ui.notices.TerminalNoticeOverlay
import kotlinx.coroutines.delay
import dev.local.ghostterm.ui.shortcuts.BarModel
import dev.local.ghostterm.ui.shortcuts.TerminalShortcut
import dev.local.ghostterm.ui.shortcuts.TerminalShortcutBar
import dev.local.ghostterm.ui.shortcuts.barModel
import dev.local.ghostterm.ui.terminal.DictationButton
import dev.local.ghostterm.ui.terminal.DictationSubtitle
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.selection.SelectionAttempt
import dev.local.ghostterm.ui.terminal.TerminalDisplay
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.terminal.TerminalPort
import dev.local.ghostterm.ui.terminal.scroll.HistoryScroll
import dev.local.ghostterm.ui.terminal.InputBinding
import dev.local.ghostterm.ui.terminal.feedbackNoticeCandidate
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.local.ghostterm.ui.terminal.tapShowsKeyboard
import dev.local.ghostterm.ui.terminal.terminalDictationAction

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
    liveChips: List<LiveChip> = emptyList(),
    notices: List<NoticeCandidate> = emptyList(),
    noticeCovered: Boolean = false,
    reserveTopEnd: Boolean = false,
    onOpenTransfers: (() -> Unit)? = null,
) = key(info.id) {
    val services = LocalTerminalServices.current
    val feedback = binding.feedback
    val session = binding.terminal
    val history = remember(session) {
        HistoryScroll({ session.frame.value }, session::previewHistory, session::moveHistory)
    }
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
        val visible = interactive && !library && !workspace.fullscreen && !pane.selecting && info.local.connected
        navigation.copy(context = foregroundLabel(session, visible))
    }
    val immersive = workspace.fullscreen
    val terminalInsets = terminalInsets(immersive, keyboardHeight > 0)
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
    val dictationAction = if (!pane.reading) {
        terminalDictationAction(dictation, services.dictationEngines, dictationState, binding.engine())
    } else null
    val keepScreen = if (dictationState is DictationState.Recording) Modifier.keepScreenOn() else Modifier
    Box(Modifier.fillMaxSize().then(keepScreen)) {
        Column(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(terminalInsets),
        ) {
            pane.HeaderSlot(
                liveHeader = {
                    if (!immersive) pane.Header(info, binding, header, workspace, onCopy, onClose,
                        fontSize, onFontSizeChange, ::pasteClipboard) { library = true }
                    if (interactive) SharedImageBar(pasteController, info.destination, navigation.inputPaused || notice != null)
                },
                readerHeader = {
                    val frozen = snapshot ?: return@HeaderSlot
                    TerminalReaderHeader(info, header, { onCopy(frozen.copy()) }, pane::closeReader)
                    navigation.statusBar?.invoke()
                    SharedImageBar(pasteController, info.destination, paused = true, readOnly = true)
                },
            )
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
                        pane.present(terminalView, workspace.covered, onCopy, liveFrame?.value) { frame ->
                            terminalView.bind(
                                display = TerminalDisplay(
                                    frame = navigation.displayFrame?.invoke(frame) ?: frame,
                                    fontSizeSp = fontSize,
                                    inputSuspended = !interactive || notice != null || navigation.inputPaused,
                                ),
                                port = terminalPort(
                                    interactive, pane, session, history, workspace, input, feedback, paste,
                                    onCopy, onOpenLink, onFontSizeChange,
                                    revealOnTap = configState.config.bar.revealOnTap,
                                    remote = info.local == null,
                                    enter = ::enter, press = ::press, pasteClipboard = ::pasteClipboard,
                                ),
                            )
                        }
                    },
                )
                if (!pane.reading) {
                    DictationSubtitle(dictationState, Modifier.align(Alignment.BottomCenter).padding(12.dp))
                }
                TerminalNotices(
                    dictationState = dictationState,
                    dictationDialogOpen = dictationAction?.covered == true,
                    noticeCovered = noticeCovered || pane.reading || library || workspace.covered,
                    immersive = immersive,
                    barVisible = barRows.visible,
                    sessionOverlay = notice,
                    onNewSession = onNewSession,
                    pasteController = pasteController,
                    feedback = feedback,
                    liveChips = liveChips,
                    notices = notices,
                    reserveTopEnd = reserveTopEnd,
                    onOpenTransfers = onOpenTransfers,
                )
            }
            ShortcutRail(barRows, immersive, workspace, input, feedback, keyboardVisible, ctrl, pane, dictationState, dictationAction?.trigger)
        }
        // A custom config can hide the entire shortcut bar, including its sidebar button.
        if (immersive && !barRows.visible) FullscreenOverlay(workspace.openDrawer)
    }
}

// The keyboard can cover the status bar area even when the bars themselves are hidden.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun terminalInsets(immersive: Boolean, imeOpen: Boolean): WindowInsets {
    if (!immersive) return WindowInsets.safeDrawing
    val bottom = WindowInsets.ime.only(WindowInsetsSides.Bottom)
    if (!imeOpen) return bottom
    val top = WindowInsets.statusBarsIgnoringVisibility.union(WindowInsets.displayCutout)
    return bottom.union(top.only(WindowInsetsSides.Top))
}

@Composable
private fun ShortcutRail(
    barRows: BarModel, immersive: Boolean, workspace: WorkspaceNavigation, input: TerminalInput,
    feedback: Feedback, keyboardVisible: Boolean, ctrl: Boolean, pane: TerminalViewport,
    dictationState: DictationState, onDictation: (() -> Unit)?,
) {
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
private fun TerminalNotices(
    dictationState: DictationState,
    dictationDialogOpen: Boolean,
    noticeCovered: Boolean,
    immersive: Boolean,
    barVisible: Boolean,
    sessionOverlay: SessionOverlay?,
    onNewSession: (() -> Unit)?,
    pasteController: PasteController,
    feedback: Feedback,
    liveChips: List<LiveChip>,
    notices: List<NoticeCandidate>,
    reserveTopEnd: Boolean,
    onOpenTransfers: (() -> Unit)?,
) {
    val pasteStatus by pasteController.observe().collectAsStateWithLifecycle()
    val feedbackReceipt by feedback.observe().collectAsStateWithLifecycle()
    val shares = LocalSharedImages.current
    val sharedReceipt = shares?.observeNotice()?.collectAsStateWithLifecycle()?.value
    val shareDialogOpen = shares?.dialogOpen == true
    val eligible = !noticeCovered && !dictationDialogOpen && !shareDialogOpen
    val pasteActive = pasteStatus.active
    var pasteTick by remember(pasteController) { mutableIntStateOf(0) }
    if (pasteActive != null && eligible) {
        LaunchedEffect(pasteController) {
            while (true) {
                delay(120)
                pasteTick = (pasteTick + 1) % 4
            }
        }
    }
    val combinedLiveChips = remember(liveChips, sessionOverlay, onNewSession, pasteActive, pasteTick) {
        buildList(liveChips.size + 2) {
            addAll(liveChips)
            sessionOverlay?.let { add(it.toLiveChip(onNewSession)) }
            pasteActive?.let { add(pasteLiveChip(it, pasteTick)) }
        }
    }
    val pasteNotice = pasteStatus.notice
    val combinedReceipts = remember(notices, pasteController, pasteNotice, feedback, feedbackReceipt, shares, sharedReceipt) {
        buildList(notices.size + 3) {
            addAll(notices)
            pasteNotice?.let { add(pasteNoticeCandidate(pasteController, it)) }
            feedbackReceipt?.let { add(feedbackNoticeCandidate(feedback, it)) }
            shares?.noticeCandidate(sharedReceipt)?.let(::add)
        }
    }
    val dictationTranscriptVisible =
        (dictationState as? DictationState.Recording)?.subtitle?.isNotBlank() == true
    val reserveEdge = immersive && !barVisible
    TerminalNoticeOverlay(
        liveChips = combinedLiveChips,
        receipts = combinedReceipts,
        eligible = eligible,
        reserveTopStart = reserveEdge,
        reserveTopEnd = reserveTopEnd,
        reserveBottomCenter = dictationTranscriptVisible,
        respectBottomCutout = reserveEdge,
        onOpenTransfers = onOpenTransfers,
    )
}

private fun pasteLiveChip(state: PasteState.Active, tick: Int): LiveChip = LiveChip(
    key = "local-paste-active",
    text = pasteLabel(state, tick),
    progress = null,
    tone = NoticeTone.Progress,
    source = NoticeSourceOrder.PASTE,
)

private fun pasteNoticeCandidate(
    controller: PasteController,
    notice: PasteNotice,
): NoticeCandidate = NoticeCandidate(
    id = notice.id,
    admittedAtMs = notice.receipt.admittedAtMs,
    source = NoticeSourceOrder.PASTE,
    text = pasteLabel(notice.result, 0),
    tone = when (notice.result) {
        PasteState.PathSent -> NoticeTone.Success
        is PasteState.Failed -> NoticeTone.Error
        else -> NoticeTone.Warning
    },
    omitted = notice.omitted,
    dismiss = { controller.dismiss(notice.id) },
    present = { id, token -> controller.present(id, token) },
    hide = { token -> controller.hide(token) },
)

@Composable
private fun BoxScope.FullscreenOverlay(open: () -> Unit) {
    Box(Modifier.align(Alignment.TopStart).displayCutoutPadding()) {
        SidebarButton(open)
    }
}

@Composable
private fun SidebarButton(open: () -> Unit) {
    FilledTonalIconButton(
        onClick = open,
        modifier = Modifier.size(48.dp).semantics { contentDescription = "Open sidebar" },
    ) { WorkspaceGlyph(WorkspaceIcon.Menu) }
}

private fun terminalPort(
    interactive: Boolean,
    pane: TerminalViewport,
    session: dev.local.ghostterm.core.TerminalSession,
    history: HistoryScroll,
    workspace: WorkspaceNavigation,
    input: TerminalInput,
    feedback: Feedback,
    paste: TerminalPaste,
    onCopy: (String) -> Unit,
    onOpenLink: (Uri) -> Unit,
    onFontSizeChange: (Float) -> Unit,
    revealOnTap: Boolean,
    remote: Boolean,
    enter: (String) -> Unit,
    press: (TerminalKey, KeyModifiers) -> Unit,
    pasteClipboard: () -> Unit,
) = TerminalPort(
    input = TerminalPort.Input(
        onInput = { if (interactive) enter(it) },
        onKey = { key, modifiers -> if (interactive) press(key, modifiers) },
        onPaste = pasteClipboard,
        onImage = if (interactive) paste.keyboardHandler else null,
        isCtrlLatched = input::isCtrlLatched,
    ),
    viewport = TerminalPort.Viewport(
        onGrid = { grid -> pane.resize(session, grid, workspace.covered) },
        history = history,
        onTouchScroll = { lines, x, y -> if (!pane.reading) session.scrollAt(lines, x, y) },
        onTap = { x, y, modifiers -> !pane.reading && input.tap(x, y, modifiers) },
        onOpenLink = { uri ->
            if (!pane.reading) {
                input.clearCtrl()
                feedback.perform { onOpenLink(uri) }
            }
        },
        onFontSizeChange = onFontSizeChange,
        keyboardOnTap = { tapShowsKeyboard(revealOnTap, it, remote) },
    ),
    selection = TerminalPort.Selection(
        onScroll = { if (!pane.reading) session.scroll(it) },
        begin = { displayed, column, row, range ->
            val source = session.selection
            source.beginDisplayed(displayed, session.frame.value, column, row, range)?.let { token ->
                SelectionAttempt(
                    edit = { x, y, operation -> source.edit(token, x, y, operation) },
                    text = { source.text(token) },
                    clear = { source.clear(token) },
                    isActive = { token.isActive },
                    adjustBounds = { left, right -> source.adjustBounds(token, left, right) },
                    copy = onCopy,
                )
            }
        },
    ),
)

/**
 * Compose can still display the first A after the runtime publishes A -> B -> A.
 * Only cursor paint may differ. The runtime checks the captured reference under its lock,
 * so another publication between comparison and begin still fails without a retry.
 */
internal fun SessionSelection.beginDisplayed(
    displayed: Frame, current: Frame, column: Int, row: Int, range: CellRange?,
): SelectionToken? {
    if (displayed !== current) {
        val painted = displayed.copy(cursor = current.cursor, cursorStyle = current.cursorStyle,
            cursorBlinking = current.cursorBlinking)
        if (painted != current) return null
    }
    return begin(current, column, row, range)
}
