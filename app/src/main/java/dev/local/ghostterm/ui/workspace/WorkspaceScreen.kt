package dev.local.ghostterm.ui.workspace

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.bridge.CatalogBridgeService.Target
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.runtime.PhoneStorage
import dev.local.ghostterm.ui.FeedbackBanner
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

/**
 * One navigation surface: a Termux-style drawer that lists sessions, opens shells and reaches
 * Distros and Control.
 *
 * The drawer is a sheet over the terminal below 600 dp, a permanent column at 600 dp and wider, and
 * — because it carries `Exit fullscreen` — the only control fullscreen needs besides the rail's
 * Exit key. Distros and Control stay full-width pages with a back row, since they are not sessions.
 */
@Composable
internal fun WorkspaceScreen(
    actions: Workspace,
    window: WorkspaceWindow,
    feedback: Feedback,
    terminal: @Composable (state: WorkspaceState, session: SessionInfo, openDrawer: () -> Unit) -> Unit,
) {
    val state by actions.observe().collectAsStateWithLifecycle()
    val session = state.current.takeIf { state.tab == WorkspaceTab.Sessions }
    val insets = if (session != null) Modifier else Modifier.safeDrawingPadding().imePadding()
    LaunchedEffect(actions) { actions.enter() }

    if (session == null) {
        Column(Modifier.fillMaxSize().then(insets)) {
            if (state.tab != WorkspaceTab.Sessions) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { actions.show(WorkspaceTab.Sessions) }) { Text("‹ Terminal") }
                    Text(state.tab.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
                }
            }
            FeedbackBanner(feedback)
            when (state.tab) {
                WorkspaceTab.Sessions -> SessionsScreen(state, actions)
                WorkspaceTab.Distros -> DistrosScreen(state, actions)
                WorkspaceTab.Control -> ControlScreen(state, actions, window)
            }
        }
        dialogs(state, actions)
        return
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Fullscreen hides the column like every other system surface, so it falls back to the sheet.
        if (maxWidth >= PermanentDrawerWidth && !state.fullscreen) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.width(DrawerColumnWidth).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                    DrawerPane(state, actions, session.id, dismissible = false, onDismiss = {})
                }
                VerticalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                Box(Modifier.weight(1f).fillMaxHeight()) { terminal(state, session, {}) }
            }
            return@BoxWithConstraints
        }

        val maxSheetWidth = (maxWidth - 48.dp).coerceAtLeast(0.dp)
        val drawerState = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        val close = { scope.launch { drawerState.close() }; Unit }
        BackHandler(enabled = drawerState.isOpen) { close() }
        LaunchedEffect(drawerState) {
            snapshotFlow { drawerState.currentValue }.collect { actions.setDrawerOpen(it == DrawerValue.Open) }
        }
        ModalNavigationDrawer(
            drawerState = drawerState,
            // EdgeSwipe opens the closed drawer. Material handles outside taps while it is open.
            gesturesEnabled = drawerState.isOpen,
            drawerContent = {
                ModalDrawerSheet(drawerState = drawerState, modifier = Modifier.widthIn(max = maxSheetWidth)) {
                    DrawerPane(state, actions, session.id, dismissible = true, onDismiss = close)
                }
            },
        ) {
            Box(Modifier.fillMaxSize()) {
                terminal(state, session, { scope.launch { drawerState.open() }; Unit })
                if (drawerState.isClosed) EdgeSwipe(onOpen = { scope.launch { drawerState.open() }; Unit })
            }
        }
    }
    dialogs(state, actions)
}

@Composable
private fun DrawerPane(
    state: WorkspaceState,
    actions: Workspace,
    current: SessionId,
    dismissible: Boolean,
    onDismiss: () -> Unit,
) {
    SessionDrawer(
        running = state.sessions.drawerRunning(current),
        exited = state.sessions.drawerExited(current),
        current = current,
        environments = drawerEnvironments(state, actions::open, actions::openSsh),
        modes = listOf(
            DrawerAction("Distros") { actions.show(WorkspaceTab.Distros) },
            DrawerAction("Control") { actions.show(WorkspaceTab.Control) },
        ),
        exit = if (state.fullscreen) DrawerAction("Exit fullscreen") { actions.setFullscreen(false) } else null,
        notice = state.drawerNotice(actions),
        dismissible = dismissible,
        onDismiss = onDismiss,
        onSelect = actions::select,
    )
}

/** A left-edge drag opens the drawer; a tap is left to the terminal underneath. */
@Composable
private fun BoxScope.EdgeSwipe(onOpen: () -> Unit) {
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
    if (state.askForPhoneStorage) PhoneStoragePrompt(actions)
    state.rename?.let { RenameDialog(it, actions) }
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
