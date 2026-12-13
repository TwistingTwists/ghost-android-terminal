package dev.local.ghostterm.ui

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.TerminalInput
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.core.input.PasteController
import dev.local.ghostterm.core.input.OrderedTerminal
import dev.local.ghostterm.core.config.effectiveBar
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.Recorder
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.ui.input.rememberTerminalPaste
import dev.local.ghostterm.ui.input.PasteIndicator
import dev.local.ghostterm.ui.shortcuts.TerminalShortcut
import dev.local.ghostterm.ui.shortcuts.TerminalShortcutBar
import dev.local.ghostterm.ui.shortcuts.barModel
import dev.local.ghostterm.ui.workspace.SessionOverlayBanner
import dev.local.ghostterm.ui.workspace.sessionOverlay
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun FocusTerminal(
    info: TerminalPane,
    session: TerminalSession,
    pasteController: PasteController,
    showKeyboardOnOpen: Boolean,
    onKeyboardRequested: () -> Unit,
    fontSize: Float,
    onFontSizeChange: (Float) -> Unit,
    fullscreen: Boolean,
    drawerOpen: Boolean,
    onFullscreen: (Boolean) -> Unit,
    navigation: SessionNavigation,
    onClose: () -> Unit,
    onNewSession: () -> Unit,
    onCopy: (String) -> Unit,
    onPaste: () -> ClipData?,
    onOpenLink: (Uri) -> Unit,
    onSystemBars: (fullscreen: Boolean, reader: Boolean) -> Unit,
    feedback: Feedback,
    dictationEngines: DictationEngines,
    dictationStore: DictationStore,
    recorder: Recorder,
    config: ConfigStore,
) {
    val ordered = remember(session, pasteController) { OrderedTerminal(session, pasteController) }
    val frame by session.frame.collectAsStateWithLifecycle()
    val notice = info.local?.let(::sessionOverlay)
    val keyboardHeight = WindowInsets.ime.getBottom(LocalDensity.current)
    val keyboardVisible = keyboardHeight > 0
    val liveKeyboardHeight by rememberUpdatedState(keyboardHeight)
    val dictation = rememberTerminalDictation(ordered, dictationEngines, dictationStore, recorder)
    val dictationState by dictation.state.collectAsStateWithLifecycle()
    val configState by config.observe().collectAsStateWithLifecycle()
    val input = remember(ordered) { TerminalInput(ordered) }
    val ctrl by input.ctrlLatched.collectAsStateWithLifecycle()
    val paste = rememberTerminalPaste(pasteController)
    var view by remember { mutableStateOf<TerminalView?>(null) }
    LaunchedEffect(view, showKeyboardOnOpen) {
        val terminalView = view
        if (showKeyboardOnOpen && terminalView != null) {
            terminalView.requestKeyboardOnWindowFocus()
            onKeyboardRequested()
        }
    }
    var dictationSettings by rememberSaveable { mutableStateOf(false) }
    var configScreen by rememberSaveable { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    var snapshot by rememberSaveable { mutableStateOf<String?>(null) }
    var takenAt by rememberSaveable { mutableStateOf("") }
    var menuKeyboardHeight by remember { mutableIntStateOf(0) }
    var readerKeyboardHeight by rememberSaveable { mutableIntStateOf(0) }
    var restoringKeyboard by remember { mutableStateOf(false) }
    var drawerKeyboardHeight by rememberSaveable { mutableIntStateOf(0) }
    val immersive = fullscreen && snapshot == null
    val terminalInsets = if (immersive) WindowInsets.ime.only(WindowInsetsSides.Bottom) else WindowInsets.safeDrawing
    val barRows = remember(configState.config, immersive, keyboardVisible) {
        barModel(
            effectiveBar(configState.config, fullscreen = immersive, keyboardVisible = keyboardVisible),
            fullscreen = immersive,
            keyboardVisible = keyboardVisible,
        )
    }

    DisposableEffect(immersive, configScreen, snapshot != null) {
        // The reader is a light page and the config screen a dark one; neither keeps the immersive
        // bars the terminal hides.
        onSystemBars(immersive && !configScreen, snapshot != null && !configScreen)
        onDispose { onSystemBars(false, false) }
    }

    fun press(key: TerminalKey, modifiers: KeyModifiers = KeyModifiers()) =
        feedback.perform { input.key(key, modifiers) }

    fun enter(text: String) = feedback.perform { input.type(text) }

    /**
     * A custom key's `send` is literal: `\n` is Enter and a latched Ctrl must not turn a single
     * letter into a control code. The latch is consumed, as every other key press consumes it.
     */
    fun sendLiteral(text: String) = feedback.perform { input.sendLiteral(text) }

    fun clearSelection() {
        session.selectCell(0, 0, SelectionEdit.Clear)
        selecting = false
        view?.selectionCleared()
    }

    DisposableEffect(session) {
        onDispose { session.selectCell(0, 0, SelectionEdit.Clear) }
    }
    fun pasteClipboard() {
        if (snapshot == null) paste.clipboard(onPaste)
    }

    fun openReader() {
        snapshot = session.frame.value.text()
        takenAt = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
        readerKeyboardHeight = menuKeyboardHeight
        view?.clearFocus()
        view?.hideKeyboard()
    }

    fun closeReader() {
        restoringKeyboard = readerKeyboardHeight > 0
        snapshot = null
    }

    LaunchedEffect(restoringKeyboard) {
        if (restoringKeyboard) {
            view?.performClick()
            withTimeoutOrNull(900) { snapshotFlow { liveKeyboardHeight }.first { it >= readerKeyboardHeight } }
            restoringKeyboard = false
            view?.reportGrid()
        }
    }

    // The drawer covers the lower half of a phone, so the keyboard goes while it is open and comes
    // back at the same height afterwards — the same restore the reader uses, for the same reason.
    LaunchedEffect(drawerOpen, view) {
        if (drawerOpen) {
            drawerKeyboardHeight = liveKeyboardHeight
            view?.hideKeyboard()
        } else if (drawerKeyboardHeight > 0) {
            val height = drawerKeyboardHeight
            drawerKeyboardHeight = 0
            view?.performClick()
            withTimeoutOrNull(900) { snapshotFlow { liveKeyboardHeight }.first { it >= height } }
        }
    }

    if (dictationSettings) {
        DictationSettings(dictationStore, dictationEngines) { dictationSettings = false }
    }

    BackHandler(enabled = configScreen || snapshot != null || fullscreen || selecting) {
        when {
            configScreen -> configScreen = false
            snapshot != null -> closeReader()
            selecting -> clearSelection()
            else -> onFullscreen(false)
        }
    }

    val onDictation = if (snapshot == null) {
        terminalDictationAction(dictation, dictationEngines, dictationState)
    } else null
    val keepScreen = if (dictationState is DictationState.Recording) Modifier.keepScreenOn() else Modifier
    Box(Modifier.fillMaxSize().then(keepScreen)) {
        Column(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(terminalInsets),
        ) {
            if (!immersive && snapshot == null) FeedbackBanner(feedback)
            if (!immersive) {
                if (selecting) {
                    TerminalSelectionHeader(
                        onCopy = {
                            session.selectionText()?.let(onCopy)
                            clearSelection()
                        },
                        onCancel = ::clearSelection,
                    )
                } else {
                    TerminalSessionHeader(
                        session = info,
                        navigation = navigation,
                        onFullscreen = { onFullscreen(true) },
                        onOpenMenu = { menuKeyboardHeight = keyboardHeight },
                        onDetach = onClose,
                        actions = listOfNotNull(
                            TerminalMenuAction("Reader", ::openReader),
                            TerminalMenuAction("Live output") { session.scroll(0) },
                            TerminalMenuAction("Smaller text") { onFontSizeChange((fontSize - 1).coerceAtLeast(7f)) },
                            TerminalMenuAction("Larger text") { onFontSizeChange((fontSize + 1).coerceAtMost(26f)) },
                            TerminalMenuAction("Copy screen") { onCopy(frame.text()) },
                            TerminalMenuAction("Paste", ::pasteClipboard),
                            TerminalMenuAction("Dictation settings") { dictationSettings = true },
                            TerminalMenuAction("Terminal config") {
                                view?.clearFocus()
                                view?.hideKeyboard()
                                configScreen = true
                            },
                            TerminalMenuAction("Rename session", navigation.rename),
                            if (info.local != null) TerminalMenuAction("Close session", onClose) else null,
                        ),
                    )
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
                    factory = { TerminalView(it).also { terminalView -> view = terminalView } },
                    update = { terminalView ->
                        terminalView.isFocusableInTouchMode = snapshot == null
                        terminalView.isFocusable = snapshot == null
                        terminalView.importantForAccessibility = if (snapshot == null) android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                            else android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        terminalView.fontSizeSp = fontSize
                        if (snapshot == null) terminalView.frame = navigation.displayFrame?.invoke(frame) ?: frame
                        terminalView.onFontSizeChange = onFontSizeChange
                        terminalView.onInput = { if (snapshot == null) enter(it) }
                        terminalView.onKey = { key, modifiers -> if (snapshot == null) press(key, modifiers) }
                        terminalView.onGrid = { grid -> if (snapshot == null && !restoringKeyboard) session.resize(grid) }
                        terminalView.onScroll = { if (snapshot == null) session.scroll(it) }
                        terminalView.onTouchScroll = { lines, x, y -> if (snapshot == null) session.scrollAt(lines, x, y) }
                        terminalView.onTap = { x, y, modifiers ->
                            snapshot == null && input.tap(x, y, modifiers)
                        }
                        terminalView.onSelect = { column, row, edit ->
                            session.selectCell(column, row, edit).also { selecting = it }
                        }
                        terminalView.onSelectRange = { displayed, range ->
                            session.selectRange(displayed, range).also { selecting = it }
                        }
                        terminalView.onCopySelection = { session.selectionText()?.let(onCopy) }
                        terminalView.onOpenLink = { uri ->
                            if (snapshot == null) {
                                input.clearCtrl()
                                feedback.perform { onOpenLink(uri) }
                            }
                        }
                        terminalView.isCtrlLatched = input::isCtrlLatched
                        terminalView.inputSuspended = notice != null || navigation.inputPaused
                        terminalView.keyboardOnTap = { tapShowsKeyboard(configState.config.bar.revealOnTap, it, info.local == null) }
                        terminalView.onPaste = ::pasteClipboard
                        terminalView.onImage = if (snapshot == null) paste.keyboardHandler else null
                        terminalView.reportGrid()
                    },
                )
                if (snapshot == null) {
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
            val railInsets = if (immersive) {
                Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            } else Modifier
            TerminalShortcutBar(
                model = barRows,
                ctrlLatched = ctrl,
                keyboardVisible = keyboardVisible,
                expandedAllowed = snapshot == null,
                dictation = { label, description ->
                    if (onDictation != null) {
                        DictationButton(dictationState, label, description, onDictation)
                    }
                },
                modifier = railInsets,
                onShortcut = { shortcut ->
                    when (shortcut) {
                        is TerminalShortcut.Key -> press(shortcut.key)
                        is TerminalShortcut.Send -> sendLiteral(shortcut.text)
                        TerminalShortcut.ToggleCtrl -> input.toggleCtrl()
                        TerminalShortcut.Interrupt -> enter("\u0003")
                        TerminalShortcut.ToggleKeyboard -> if (keyboardVisible) view?.hideKeyboard() else view?.performClick()
                        TerminalShortcut.ExitFullscreen -> onFullscreen(false)
                    }
                },
            )
        }
        if (immersive) {
            Box(Modifier.align(Alignment.TopStart).displayCutoutPadding()) { FeedbackBanner(feedback) }
        }
        if (configScreen) {
            TerminalConfigScreen(config, configState, onDismiss = { configScreen = false })
        } else snapshot?.let { captured ->
            Surface(Modifier.fillMaxSize(), color = Color(0xfff8f7f3), contentColor = Color(0xff222b34)) {
                Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    FeedbackBanner(feedback)
                    val actions = ButtonDefaults.textButtonColors(contentColor = Color(0xff254e42))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = ::closeReader, colors = actions) { Text("‹ Back to live") }
                        TextButton(onClick = { onCopy(captured) }, colors = actions) { Text("Copy") }
                    }
                    Text(info.title, style = MaterialTheme.typography.headlineSmall)
                    Text("Snapshot · $takenAt", color = Color(0xff53645b), style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider(Modifier.padding(top = 16.dp, bottom = 12.dp), color = Color(0xffd9dfd9))
                    Box(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())) {
                        SelectionContainer {
                            Text(captured, fontFamily = FontFamily.Monospace, softWrap = false,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}
