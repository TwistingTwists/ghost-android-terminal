package dev.local.ghostterm.ui.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.ui.dictation.DictationSettings
import dev.local.ghostterm.ui.notices.NoticeHostBar
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.feedbackNoticeCandidate
import kotlinx.coroutines.launch

private val DrawerBackground = Brush.linearGradient(0f to Color(0xff22272b), 0.6f to Color(0xff121518))
private val DrawerColumnWidth = 300.dp
internal val PermanentDrawerWidth = 600.dp

internal class WorkspaceNavigation(
    val fullscreen: Boolean,
    private val changeFullscreen: (Boolean) -> Unit,
    private val permanent: Boolean,
    private val drawerOpen: Boolean,
    private val tab: WorkspaceTab,
    val openDrawer: () -> Unit,
    private val navigate: (WorkspaceTab) -> Unit,
    private val selectionActive: MutableState<Boolean> = mutableStateOf(false),
    val toggleDrawer: () -> Unit = openDrawer,
) {
    @Composable
    fun ReserveSelectionEdge() {
        DisposableEffect(selectionActive) {
            selectionActive.value = true
            onDispose { selectionActive.value = false }
        }
    }

    fun setFullscreen(enabled: Boolean) = changeFullscreen(enabled)
    fun show(tab: WorkspaceTab) = navigate(tab)
    fun sessionsVisible(reading: Boolean) =
        tab == WorkspaceTab.Sessions && (drawerOpen || (permanent && !reading))

    val covered get() = drawerOpen || tab != WorkspaceTab.Sessions
    val drawerVisible get() = permanent || drawerOpen
    val drawerButton: (() -> Unit) get() = toggleDrawer
}

/**
 * Wide layout: pinned <--top-bar toggle--> collapsed --edge swipe--> pinned
 * Compact and fullscreen: closed --top-bar toggle / edge swipe--> modal --dismiss / Back--> closed
 * Fullscreen and row actions leave the saved wide layout choice alone.
 */
@Composable
internal fun WorkspaceScaffold(
    title: String,
    create: (() -> Unit)?,
    rows: @Composable (dismiss: () -> Unit) -> Unit,
    management: @Composable (WorkspaceTab) -> Unit,
    fullscreen: Boolean,
    setFullscreen: (Boolean) -> Unit,
    tab: WorkspaceTab,
    show: (WorkspaceTab) -> Unit,
    managementFeedback: Feedback? = null,
    managementCovered: Boolean = false,
    developerMode: Boolean = false,
    content: @Composable (WorkspaceNavigation) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        var collapsed by rememberSaveable { mutableStateOf(false) }
        val wide = maxWidth >= PermanentDrawerWidth && !fullscreen
        val permanent = wide && !collapsed
        val selectionActive = remember { mutableStateOf(false) }
        val drawer = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        val visible = !wide && (drawer.isOpen || drawer.targetValue == DrawerValue.Open)
        val keyFocus = remember { FocusRequester() }
        LaunchedEffect(visible) { if (visible) keyFocus.requestFocus() }
        val open: () -> Unit = {
            if (wide) collapsed = false else scope.launch { drawer.open() }
        }
        val close: () -> Unit = { scope.launch { drawer.close() } }
        val toggle: () -> Unit = {
            if (wide) collapsed = !collapsed
            else scope.launch { if (drawer.isOpen) drawer.close() else drawer.open() }
        }
        val width = minOf(DrawerColumnWidth, maxWidth - 40.dp).coerceAtLeast(0.dp)
        LaunchedEffect(wide) { if (wide) drawer.snapTo(DrawerValue.Closed) }

        // Keep content at one composition site across resizes and fullscreen transitions.
        Row(Modifier.fillMaxSize().then(
            if (visible) Modifier.onPreviewKeyEvent { event ->
                if (event.key != Key.Back) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyUp) close()
                true
            }.focusRequester(keyFocus).focusable() else Modifier,
        )) {
            if (permanent) {
                Box(
                    Modifier.width(DrawerColumnWidth).fillMaxHeight()
                        .background(DrawerBackground),
                ) {
                    SessionDrawer(
                        title, create, rows, null, show, dismissible = false,
                        onDismiss = {}, developerMode = developerMode,
                    )
                }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            ModalNavigationDrawer(
                modifier = Modifier.weight(1f).clipToBounds()
                    .then(if (permanent) Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)) else Modifier),
                drawerState = drawer,
                gesturesEnabled = visible,
                scrimColor = SessionDrawerScrim,
                drawerContent = {
                    ModalDrawerSheet(
                        drawerState = drawer,
                        modifier = Modifier.width(width).background(DrawerBackground, SessionDrawerShape),
                        drawerShape = SessionDrawerShape,
                        drawerContainerColor = Color.Transparent,
                        drawerContentColor = MaterialTheme.colorScheme.onSurface,
                        drawerTonalElevation = 0.dp,
                        windowInsets = WindowInsets.safeDrawing,
                    ) {
                        if (visible) SessionDrawer(
                            title, create, rows,
                            if (fullscreen) ({ setFullscreen(false) }) else null,
                            show, dismissible = true, onDismiss = close, developerMode = developerMode,
                        )
                    }
                },
            ) {
                Box(Modifier.fillMaxSize()) {
                    content(WorkspaceNavigation(
                        fullscreen, setFullscreen, permanent, visible, tab, open, show, selectionActive, toggle,
                    ))
                    if (!permanent && !visible && !selectionActive.value) EdgeSwipe(open)
                }
            }
            BackHandler(enabled = visible, onBack = close)
        }
    }
    WorkspaceSettings(tab, management, managementFeedback, managementCovered) { show(WorkspaceTab.Sessions) }
}

/** A separate window takes keyboard and Back focus without disposing the terminal. */
@Composable
private fun WorkspaceSettings(
    tab: WorkspaceTab,
    management: @Composable (WorkspaceTab) -> Unit,
    managementFeedback: Feedback?,
    managementCovered: Boolean,
    back: () -> Unit,
) {
    if (tab == WorkspaceTab.Sessions) return
    val services = LocalTerminalServices.current
    if (tab == WorkspaceTab.Dictation) {
        DictationSettings(services.dictationStore, services.dictationEngines, services.dispatchers.io, back)
        return
    }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        if (tab == WorkspaceTab.Config) {
            val config by services.config.observe().collectAsStateWithLifecycle()
            TerminalConfigScreen(services.config, config, back)
        } else Surface(Modifier.fillMaxSize()) {
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = back) { Text("‹ Terminal") }
                    Text(tab.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
                }
                managementFeedback?.let { feedback ->
                    val receipt by feedback.observe().collectAsStateWithLifecycle()
                    val eligible = (tab == WorkspaceTab.Distros || tab == WorkspaceTab.Control) && !managementCovered
                    NoticeHostBar(
                        liveChips = emptyList(),
                        receipts = receipt?.let { listOf(feedbackNoticeCandidate(feedback, it)) }.orEmpty(),
                        eligible = eligible,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
                management(tab)
            }
        }
    }
}

@Composable
private fun BoxScope.EdgeSwipe(onOpen: () -> Unit) {
    val open by rememberUpdatedState(onOpen)
    Box(
        // Android caps exclusion at 200 dp per edge. Keep hit testing inside the same
        // centered band so Back owns the rest of the edge even on tall displays.
        Modifier.align(Alignment.CenterStart).width(14.dp).height(192.dp).systemGestureExclusion()
            .pointerInput(Unit) {
                var travelled = 0f
                detectHorizontalDragGestures(
                    onDragStart = { travelled = 0f },
                    onDragEnd = { if (travelled > 28.dp.toPx()) open() },
                    onHorizontalDrag = { _, delta -> travelled += delta },
                )
            },
    )
}
