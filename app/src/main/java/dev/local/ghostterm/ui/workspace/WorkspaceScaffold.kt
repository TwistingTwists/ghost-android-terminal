package dev.local.ghostterm.ui.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.terminalGraph
import dev.local.ghostterm.ui.DictationSettings
import dev.local.ghostterm.ui.FeedbackBanner
import dev.local.ghostterm.ui.TerminalConfigScreen
import kotlinx.coroutines.launch

private val DrawerColumnWidth = 300.dp
internal val PermanentDrawerWidth = 600.dp

internal class WorkspaceNavigation(
    val fullscreen: Boolean,
    val setFullscreen: (Boolean) -> Unit,
    val permanent: Boolean,
    val covered: Boolean,
    val openDrawer: () -> Unit,
    val show: (WorkspaceTab) -> Unit,
)

@Composable
internal fun WorkspaceScaffold(
    state: WorkspaceState,
    actions: Workspace,
    window: WorkspaceWindow,
    title: String,
    create: () -> Unit,
    rows: @Composable (dismiss: () -> Unit) -> Unit,
    fullscreen: Boolean = state.fullscreen,
    setFullscreen: (Boolean) -> Unit = actions::setFullscreen,
    tab: WorkspaceTab = state.tab,
    show: (WorkspaceTab) -> Unit = actions::show,
    content: @Composable (WorkspaceNavigation) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val permanent = maxWidth >= PermanentDrawerWidth && !fullscreen
        val drawer = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        val visible = !permanent && (drawer.isOpen || drawer.targetValue == DrawerValue.Open)
        val open: () -> Unit = { if (!permanent) scope.launch { drawer.open() } }
        val close: () -> Unit = { scope.launch { drawer.close() } }
        val width = minOf(DrawerColumnWidth, maxWidth - 40.dp).coerceAtLeast(0.dp)
        LaunchedEffect(permanent) { if (permanent) drawer.snapTo(DrawerValue.Closed) }

        // Keep content at one composition site across resizes and fullscreen transitions.
        Row(Modifier.fillMaxSize()) {
            if (permanent) {
                Box(Modifier.width(DrawerColumnWidth).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                    SessionDrawer(title, create, rows, null, show, dismissible = false, onDismiss = {})
                }
                VerticalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
            }
            ModalNavigationDrawer(
                modifier = Modifier.weight(1f),
                drawerState = drawer,
                gesturesEnabled = visible,
                drawerContent = {
                    ModalDrawerSheet(
                        drawerState = drawer,
                        modifier = Modifier.width(width),
                        drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        windowInsets = WindowInsets.safeDrawing,
                    ) {
                        if (visible) SessionDrawer(title, create, rows,
                            if (fullscreen) ({ setFullscreen(false) }) else null, show, dismissible = true, onDismiss = close)
                    }
                },
            ) {
                Box(Modifier.fillMaxSize()) {
                    content(WorkspaceNavigation(fullscreen, setFullscreen, permanent, visible || tab != WorkspaceTab.Sessions, open, show))
                    if (!permanent && !visible) EdgeSwipe(open)
                }
                BackHandler(enabled = visible, onBack = close)
            }
        }
    }
    WorkspaceSettings(tab, state, actions, window) { show(WorkspaceTab.Sessions) }
    if (state.askForPhoneStorage) PhoneStoragePrompt(actions)
}

/** A separate window takes keyboard and Back focus without disposing the terminal. */
@Composable
private fun WorkspaceSettings(
    tab: WorkspaceTab, state: WorkspaceState, actions: Workspace, window: WorkspaceWindow, back: () -> Unit,
) {
    if (tab == WorkspaceTab.Sessions) return
    val graph = LocalContext.current.terminalGraph
    if (tab == WorkspaceTab.Dictation) {
        DictationSettings(graph.dictationStore, graph.dictationEngines, back)
        return
    }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        if (tab == WorkspaceTab.Config) {
            val config by graph.config.observe().collectAsStateWithLifecycle()
            TerminalConfigScreen(graph.config, config, back)
        } else Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = back) { Text("‹ Terminal") }
                    Text(tab.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
                }
                FeedbackBanner(graph.feedback)
                if (tab == WorkspaceTab.Distros) DistrosScreen(state, actions)
                else ControlScreen(state, actions, window)
            }
        }
    }
}

@Composable
private fun BoxScope.EdgeSwipe(onOpen: () -> Unit) {
    val open by rememberUpdatedState(onOpen)
    Box(
        Modifier.align(Alignment.CenterStart).fillMaxHeight().width(14.dp).systemGestureExclusion()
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
