package dev.local.ghostterm.ui

import android.content.ClipData
import android.net.Uri
import android.view.inputmethod.InputConnection
import androidx.compose.ui.platform.LocalContext
import dev.local.ghostterm.TerminalApp
import dev.local.ghostterm.runtime.PastedImages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.TerminalSession
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun FocusTerminal(
    info: SessionInfo,
    session: TerminalSession,
    showKeyboardOnOpen: Boolean,
    onKeyboardRequested: () -> Unit,
    fontSize: Float,
    onFontSizeChange: (Float) -> Unit,
    onSwitchSession: () -> Unit,
    onRename: () -> Unit,
    onClose: () -> Unit,
    onCopy: (String) -> Unit,
    onPaste: () -> ClipData?,
    onOpenLink: (Uri) -> Unit,
    onSystemBars: (fullscreen: Boolean, reader: Boolean) -> Unit,
    errorBanner: @Composable () -> Unit,
    onError: (String) -> Unit,
) {
    val frame by session.frame.collectAsStateWithLifecycle()
    val keyboardHeight = WindowInsets.ime.getBottom(LocalDensity.current)
    val keyboardVisible = keyboardHeight > 0
    val liveKeyboardHeight by rememberUpdatedState(keyboardHeight)
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val dictation = rememberTerminalDictation(session)
    var view by remember { mutableStateOf<TerminalView?>(null) }
    LaunchedEffect(view, showKeyboardOnOpen) {
        val terminalView = view
        if (showKeyboardOnOpen && terminalView != null) {
            terminalView.requestKeyboardOnWindowFocus()
            onKeyboardRequested()
        }
    }
    var dictationSettings by rememberSaveable { mutableStateOf(false) }
    var ctrl by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var snapshot by rememberSaveable { mutableStateOf<String?>(null) }
    var takenAt by rememberSaveable { mutableStateOf("") }
    var menuKeyboardHeight by remember { mutableIntStateOf(0) }
    var readerKeyboardHeight by rememberSaveable { mutableIntStateOf(0) }
    var restoringKeyboard by remember { mutableStateOf(false) }
    val immersive = fullscreen && snapshot == null
    val terminalInsets = if (immersive) WindowInsets.ime.only(WindowInsetsSides.Bottom) else WindowInsets.safeDrawing

    DisposableEffect(immersive, snapshot != null) {
        onSystemBars(immersive, snapshot != null)
        onDispose { onSystemBars(false, false) }
    }

    fun perform(action: () -> Unit) {
        runCatching(action).onFailure { onError(it.message ?: "Terminal action failed.") }
    }

    fun press(key: TerminalKey, modifiers: KeyModifiers = KeyModifiers()) = perform {
        session.key(key, modifiers.copy(ctrl = ctrl || modifiers.ctrl))
        ctrl = false
    }

    fun enter(text: String) = perform {
        val input = if (ctrl && text.length == 1 && text[0].uppercaseChar() in 'A'..'Z') {
            (text[0].uppercaseChar().code - 64).toChar().toString()
        } else text
        ctrl = false
        session.send(input.toByteArray())
    }

    fun clearSelection() {
        session.selectCell(0, 0, SelectionEdit.Clear)
        selecting = false
        view?.selectionCleared()
    }

    DisposableEffect(session) {
        onDispose { session.selectCell(0, 0, SelectionEdit.Clear) }
    }

    fun pasteImage(uri: Uri, mime: String?, release: () -> Unit = {}) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val path = withContext(Dispatchers.IO) { PastedImages.import(context, uri, info.environment, mime) }
                session.paste(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onError(error.message ?: "Image paste failed.")
            } finally {
                release()
            }
        }
    }

    fun pasteClipboard() = perform {
        val clip = onPaste() ?: error("The clipboard is empty.")
        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null && (clip.description.hasMimeType("image/*") ||
                context.contentResolver.getType(uri)?.startsWith("image/") == true)) {
            pasteImage(uri, clip.description.filterMimeTypes("image/*")?.firstOrNull())
        } else {
            session.paste(item.text?.toString() ?: error("Copy text or an image to paste."))
        }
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

    if (dictationSettings) {
        DictationSettings((context as TerminalApp).dictationStore) { dictationSettings = false }
    }

    BackHandler(enabled = snapshot != null || fullscreen || selecting) {
        if (snapshot != null) closeReader() else if (selecting) clearSelection() else fullscreen = false
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(terminalInsets),
        ) {
            if (!immersive && snapshot == null) errorBanner()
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
                        onSwitchSession = onSwitchSession,
                        onFullscreen = { fullscreen = true },
                        onOpenMenu = { menuKeyboardHeight = keyboardHeight },
                        actions = listOf(
                            TerminalMenuAction("Reader", ::openReader),
                            TerminalMenuAction("Live output") { session.scroll(0) },
                            TerminalMenuAction("Smaller text") { onFontSizeChange((fontSize - 1).coerceAtLeast(7f)) },
                            TerminalMenuAction("Larger text") { onFontSizeChange((fontSize + 1).coerceAtMost(26f)) },
                            TerminalMenuAction("Copy screen") { onCopy(frame.text()) },
                            TerminalMenuAction("Paste", ::pasteClipboard),
                            TerminalMenuAction("Dictation settings") { dictationSettings = true },
                            TerminalMenuAction("Rename session", onRename),
                            TerminalMenuAction("Close session", onClose),
                        ),
                    )
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(
                    modifier = Modifier.matchParentSize().background(Color(0xff101214))
                        .padding(horizontal = if (immersive) 0.dp else 8.dp),
                    factory = { TerminalView(it).also { terminalView -> view = terminalView } },
                    update = { terminalView ->
                        terminalView.isFocusableInTouchMode = snapshot == null
                        terminalView.isFocusable = snapshot == null
                        terminalView.importantForAccessibility = if (snapshot == null) android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                            else android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        terminalView.fontSizeSp = fontSize
                        if (snapshot == null) terminalView.frame = frame
                        terminalView.onFontSizeChange = onFontSizeChange
                        terminalView.onInput = { if (snapshot == null) enter(it) }
                        terminalView.onKey = { key, modifiers -> if (snapshot == null) press(key, modifiers) }
                        terminalView.onGrid = { grid -> if (snapshot == null && !restoringKeyboard) session.resize(grid) }
                        terminalView.onScroll = { if (snapshot == null) session.scroll(it) }
                        terminalView.onTouchScroll = { lines, x, y -> if (snapshot == null) session.scrollAt(lines, x, y) }
                        terminalView.onTap = { x, y, modifiers ->
                            (snapshot == null && session.tap(x, y, modifiers)).also { handled ->
                                if (handled) ctrl = false
                            }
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
                                ctrl = false
                                perform { onOpenLink(uri) }
                            }
                        }
                        terminalView.ctrlLatched = ctrl
                        terminalView.onPaste = ::pasteClipboard
                        terminalView.onImage = { content, flags ->
                            if (snapshot != null || !content.description.hasMimeType("image/*")) false
                            else {
                                val grant = flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0
                                try {
                                    if (grant) content.requestPermission()
                                    pasteImage(content.contentUri, content.description.filterMimeTypes("image/*")?.firstOrNull()) {
                                        if (grant) content.releasePermission()
                                    }
                                    true
                                } catch (error: SecurityException) {
                                    onError("The keyboard could not share this image.")
                                    false
                                }
                            }
                        }
                        terminalView.reportGrid()
                    },
                )
                if (snapshot == null) {
                    DictationSubtitle(dictation, Modifier.align(Alignment.BottomCenter).padding(12.dp))
                }
            }
            val railInsets = if (immersive) {
                Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            } else Modifier
            TerminalShortcutBar(
                ctrlLatched = ctrl,
                keyboardVisible = keyboardVisible,
                expanded = !keyboardVisible && snapshot == null,
                fullscreen = immersive,
                dictation = { if (snapshot == null) DictationButton(session, dictation) },
                modifier = railInsets,
                onShortcut = { shortcut ->
                    when (shortcut) {
                        is TerminalShortcut.Key -> press(shortcut.key)
                        TerminalShortcut.ToggleCtrl -> ctrl = !ctrl
                        TerminalShortcut.Interrupt -> enter("\u0003")
                        TerminalShortcut.ToggleKeyboard -> if (keyboardVisible) view?.hideKeyboard() else view?.performClick()
                        TerminalShortcut.ExitFullscreen -> fullscreen = false
                    }
                },
            )
        }
        if (immersive) {
            Box(Modifier.align(Alignment.TopStart).displayCutoutPadding()) { errorBanner() }
        }
        snapshot?.let { captured ->
            Surface(Modifier.fillMaxSize(), color = Color(0xfff8f7f3), contentColor = Color(0xff222b34)) {
                Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    errorBanner()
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
