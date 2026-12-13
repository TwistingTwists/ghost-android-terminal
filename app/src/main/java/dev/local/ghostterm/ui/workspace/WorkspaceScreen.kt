package dev.local.ghostterm.ui.workspace

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.bridge.CatalogBridgeService.Target
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.runtime.PhoneStorage
import dev.local.ghostterm.terminalGraph
import dev.local.ghostterm.ui.DictationSettings
import dev.local.ghostterm.ui.FeedbackBanner
import dev.local.ghostterm.ui.TerminalConfigScreen
import kotlinx.coroutines.launch

/** From this width up the drawer is permanent and the terminal takes what is left. */
internal val PermanentDrawerWidth = 600.dp

/** How wide the drawer column is when it is a column rather than a sheet. */
private val DrawerColumnWidth = 300.dp

/** The strip a left-edge swipe starts on while the drawer is closed. */
private val EdgeSwipeWidth = 14.dp

private val EdgeSwipeThreshold = 28.dp

internal class WorkspaceWindow(
    val copy: (label: String, text: String, sensitive: Boolean) -> Unit,
    val clip: () -> ClipData?,
    val openInBrowser: (Uri) -> Unit,
    val systemBars: (fullscreen: Boolean, reader: Boolean) -> Unit,
    val openAccessibilitySettings: () -> Unit,
    val startStore: (Target) -> Unit,
)

/** The launcher and every local shell use the same sidebar and settings destinations. */
@Composable
internal fun WorkspaceScreen(
    actions: Workspace,
    window: WorkspaceWindow,
    feedback: Feedback,
    terminal: @Composable (state: WorkspaceState, session: SessionInfo, openDrawer: () -> Unit) -> Unit,
) {
    val state by actions.observe().collectAsStateWithLifecycle()
    val graph = LocalContext.current.terminalGraph
    val back = { actions.show(WorkspaceTab.Sessions) }
    var dictation by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(actions) { actions.enter() }
    BackHandler(enabled = state.tab != WorkspaceTab.Sessions, onBack = back)
    when (state.tab) {
        WorkspaceTab.Config -> {
            val config by graph.config.observe().collectAsStateWithLifecycle()
            TerminalConfigScreen(graph.config, config, back)
        }
        WorkspaceTab.Distros, WorkspaceTab.Control -> Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back) { Text("‹ Terminal") }
                Text(state.tab.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
            }
            FeedbackBanner(feedback)
            if (state.tab == WorkspaceTab.Distros) DistrosScreen(state, actions)
            else ControlScreen(state, actions, window)
        }
        WorkspaceTab.Sessions -> WithSidebar(state, actions, { dictation = true }) { open ->
            val session = state.current
            if (session != null) terminal(state, session, open ?: { actions.sessionActions().choose(true) })
            else Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                FeedbackBanner(feedback)
                SessionsScreen(state, actions, open)
            }
        }
    }
    if (dictation) DictationSettings(graph.dictationStore, graph.dictationEngines) { dictation = false }
    dialogs(state, actions)
}

@Composable
private fun WithSidebar(
    state: WorkspaceState,
    actions: Workspace,
    onDictation: () -> Unit,
    content: @Composable (open: (() -> Unit)?) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= PermanentDrawerWidth && !state.fullscreen) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(DrawerColumnWidth).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                    SessionDrawer(state, actions, onDictation, dismissible = false, onDismiss = {})
                }
                VerticalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                Box(Modifier.weight(1f).fillMaxHeight()) { content(null) }
            }
            return@BoxWithConstraints
        }

        val drawer = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        val open: () -> Unit = { scope.launch { drawer.open() } }
        val close: () -> Unit = { scope.launch { drawer.close() } }
        val visible = drawer.isOpen || drawer.targetValue == DrawerValue.Open
        val width = minOf(DrawerColumnWidth, maxWidth - 40.dp).coerceAtLeast(0.dp)
        LaunchedEffect(visible) { actions.setDrawerOpen(visible) }
        DisposableEffect(actions) { onDispose { actions.setDrawerOpen(false) } }
        ModalNavigationDrawer(
            drawerState = drawer,
            // Terminal drag gestures belong to the application except on the left edge.
            gesturesEnabled = visible,
            drawerContent = {
                ModalDrawerSheet(
                    drawerState = drawer,
                    modifier = Modifier.width(width),
                    drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    windowInsets = WindowInsets.safeDrawing,
                ) {
                    if (visible) SessionDrawer(state, actions, onDictation, dismissible = true, onDismiss = close)
                }
            },
        ) {
            Box(Modifier.fillMaxSize()) {
                content(open)
                if (!visible) EdgeSwipe(onOpen = open)
            }
        }
    }
}

/** A left-edge drag opens the drawer; a tap is left to the terminal underneath. */
@Composable
internal fun BoxScope.EdgeSwipe(onOpen: () -> Unit) {
    val threshold = with(LocalDensity.current) { EdgeSwipeThreshold.toPx() }
    Box(
        Modifier.align(Alignment.CenterStart).fillMaxHeight().width(EdgeSwipeWidth)
            .pointerInput(onOpen) {
                var travelled = 0f
                detectHorizontalDragGestures(
                    onDragStart = { travelled = 0f },
                    onDragEnd = { if (travelled > threshold) onOpen() },
                    onHorizontalDrag = { _, delta -> travelled += delta },
                )
            },
    )
}

@Composable
private fun dialogs(state: WorkspaceState, actions: Workspace) {
    state.pendingClose?.let { session ->
        AlertDialog(
            onDismissRequest = actions.sessionActions()::cancelClose,
            title = { Text("Close ${session.title}?") },
            text = { Text("This ends the session and may stop running commands. You’ll lose its scrollback.") },
            confirmButton = {
                TextButton(onClick = { actions.sessionActions().close(session.id) }) { Text("Close", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = actions.sessionActions()::cancelClose) { Text("Cancel") } },
        )
    }
    if (state.choosing) {
        AlertDialog(
            onDismissRequest = { actions.sessionActions().choose(false) },
            title = { Text("New session") },
            text = {
                Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    drawerEnvironments(state, actions::open, actions::openSsh).forEach { option ->
                        TextButton(modifier = Modifier.fillMaxWidth(), onClick = {
                            actions.sessionActions().choose(false)
                            option.onClick()
                        }) { Text(if (option.label == "SSH") "Alpine SSH" else option.label) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { actions.sessionActions().choose(false) }) { Text("Cancel") } },
        )
    }
    if (state.askForPhoneStorage) PhoneStoragePrompt(actions)
    state.pendingRename?.let { RenameDialog(it, actions) }
}

/** What the drawer says about a guest that is not ready to open a shell yet. */
internal fun WorkspaceState.drawerNotice(actions: Workspace): DrawerNotice? {
    val environment = Environment.entries.firstOrNull { it != Environment.Android && distro(it) !is DistroState.Ready }
        ?: return null
    return when (val state = distro(environment)) {
        is DistroState.Installing -> DrawerNotice("Downloading ${environment.label} · ${state.stage}", "Cancel") {
            actions.cancelSetup(environment)
        }
        is DistroState.SettingUp -> DrawerNotice("Setting up ${environment.label} · ${state.stage}", "Cancel") {
            actions.cancelSetup(environment)
        }
        is DistroState.Failed -> DrawerNotice(state.message, if (state.installed) "Retry" else "Install") {
            actions.setup(environment)
        }
        DistroState.Absent -> DrawerNotice("${environment.label} is not installed.", "Install") {
            actions.setup(environment)
        }
        else -> DrawerNotice("${environment.label} needs its shell tools.", "Set up") {
            actions.setup(environment)
        }
    }
}

/**
 * A new shell per environment that can actually start one, plus one SSH action per ready guest.
 * Alpine keeps the plain "SSH" label and port 2222; Ubuntu's listener is the second action.
 */
internal fun drawerEnvironments(
    state: WorkspaceState,
    open: (Environment) -> Unit,
    openSsh: (Environment) -> Unit,
): List<DrawerAction> =
    Environment.entries
        .filter { environment -> environment == Environment.Android || state.distro(environment).hasShell }
        .map { environment -> DrawerAction(environment.label) { open(environment) } }
        .let { shells ->
            shells + Environment.entries
                .filter { it != Environment.Android && state.distro(it).isReady }
                .map { environment -> DrawerAction(sshLabel(environment)) { openSsh(environment) } }
        }

/** The drawer's label for a guest's SSH listener; Alpine keeps the name it shipped with. */
internal fun sshLabel(environment: Environment): String = when (environment) {
    Environment.Alpine -> "SSH"
    Environment.Ubuntu -> "Ubuntu SSH"
    Environment.Android -> throw IllegalArgumentException("Android has no SSH listener.")
}

@Composable
private fun PhoneStoragePrompt(actions: Workspace) {
    AlertDialog(
        onDismissRequest = actions::continueWithoutStorage,
        title = { Text("Mount phone storage in Alpine?") },
        text = { Text("Grant Android file access to let Alpine programs read and change shared files at ${PhoneStorage.ALPINE_PATH}.") },
        confirmButton = {
            TextButton(onClick = { actions.requestPhoneStorage(openAlpineAfter = true) }) { Text("Grant storage access") }
        },
        dismissButton = {
            TextButton(onClick = actions::continueWithoutStorage) { Text("Continue without storage") }
        },
    )
}

@Composable
private fun RenameDialog(rename: RenameSession, actions: Workspace) {
    AlertDialog(
        onDismissRequest = actions::dismissRename,
        title = { Text("Rename session") },
        text = { OutlinedTextField(rename.name, actions::editName, singleLine = true, label = { Text("Name") }) },
        confirmButton = { TextButton(onClick = actions::saveName) { Text("Save") } },
        dismissButton = { TextButton(onClick = actions::dismissRename) { Text("Cancel") } },
    )
}

@Composable
internal fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
