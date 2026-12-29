package dev.local.ghostterm.ui.workspace

import android.content.ClipData
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.ui.input.LocalSharedImages
import dev.local.ghostterm.ui.input.noticeCandidate
import dev.local.ghostterm.ui.notices.LocalAmbientNotices
import dev.local.ghostterm.ui.notices.NoticeHostBar
import dev.local.ghostterm.ui.terminal.feedbackNoticeCandidate
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass

internal class WorkspaceWindow(
    val copy: (label: String, text: String, sensitive: Boolean) -> Unit,
    val clip: () -> ClipData?,
    val openInBrowser: (Uri) -> Unit,
    val systemBars: (fullscreen: Boolean) -> Unit,
    val appVersion: String = "",
)

/** The launcher and every local shell use the same sidebar and settings destinations. */
@Composable
internal fun WorkspaceScreen(
    actions: Workspace,
    window: WorkspaceWindow,
    terminal: @Composable (WorkspaceState, SessionInfo, WorkspaceNavigation) -> Unit,
) {
    val state by actions.observe().collectAsStateWithLifecycle()
    val ambient = LocalAmbientNotices.current
    val shares = LocalSharedImages.current
    val shareDialogOpen = shares?.dialogOpen == true
    val workspaceDialogOpen = state.pendingClose != null ||
        state.choosing ||
        state.pendingRename != null
    LaunchedEffect(actions) { actions.enter() }
    WorkspaceScaffold(
        fullscreen = state.fullscreen, setFullscreen = actions::setFullscreen,
        tab = state.tab, show = actions::show,
        managementFeedback = actions.managementFeedback,
        managementCovered = workspaceDialogOpen || shareDialogOpen || ambient.covered,
        developerMode = state.developerMode.enabled,
        management = { tab ->
            when (tab) {
                WorkspaceTab.Distros -> DistrosScreen(state, actions)
                WorkspaceTab.Control -> if (state.developerMode.enabled) ControlScreen(state, actions, window)
                WorkspaceTab.About -> AboutScreen(state, actions, window.appVersion)
                else -> Unit
            }
        },
        title = if (state.running.isEmpty()) "Workspace" else "Sessions · ${state.running.size}",
        create = { actions.sessionActions().choose(true) },
        rows = { dismiss -> LocalSessionRows(state, actions, dismiss) },
    ) { navigation ->
        val session = state.current
        if (session != null) terminal(state, session, navigation)
        else {
            val feedbackReceipt by actions.workspaceFeedback.observe().collectAsStateWithLifecycle()
            val sharedReceipt = shares?.observeNotice()?.collectAsStateWithLifecycle()?.value
            val receipts = remember(ambient.receipts, actions.workspaceFeedback, feedbackReceipt, shares, sharedReceipt) {
                buildList(ambient.receipts.size + 2) {
                    addAll(ambient.receipts)
                    feedbackReceipt?.let { add(feedbackNoticeCandidate(actions.workspaceFeedback, it)) }
                    shares?.noticeCandidate(sharedReceipt)?.let(::add)
                }
            }
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).imePadding()) {
                NoticeHostBar(
                    liveChipsProvider = ambient.liveChipsProvider,
                    receipts = receipts,
                    eligible = !navigation.covered && !workspaceDialogOpen && !shareDialogOpen && !ambient.covered,
                    onOpenTransfers = ambient.onOpenTransfers,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
                SessionsScreen(state, actions, navigation.drawerButton, navigation.drawerVisible)
            }
        }
    }
    dialogs(state, actions)
}

@Composable
private fun dialogs(state: WorkspaceState, actions: Workspace) {
    val dialogShape = MaterialTheme.shapes.extraLarge
    state.pendingClose?.let { session ->
        AlertDialog(
            onDismissRequest = actions.sessionActions()::cancelClose,
            modifier = Modifier.glass(role = GlassRole.Panel, shape = dialogShape),
            shape = dialogShape,
            containerColor = Color.Transparent,
            tonalElevation = 0.dp,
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
            modifier = Modifier.glass(role = GlassRole.Panel, shape = dialogShape),
            shape = dialogShape,
            containerColor = Color.Transparent,
            tonalElevation = 0.dp,
            title = { Text("New session") },
            text = {
                Column(
                    Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    drawerEnvironments(state, actions::open, actions::openSsh).forEach { option ->
                        val rowShape = MaterialTheme.shapes.medium
                        Surface(
                            onClick = {
                                actions.sessionActions().choose(false)
                                option.onClick()
                            },
                            modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Raised, shape = rowShape),
                            shape = rowShape,
                            color = Color.Transparent,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ) {
                            Box(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                Text(
                                    text = if (option.label == "SSH") "Alpine SSH" else option.label,
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { actions.sessionActions().choose(false) }) { Text("Cancel") } },
        )
    }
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
private fun RenameDialog(rename: RenameSession, actions: Workspace) {
    val dialogShape = MaterialTheme.shapes.extraLarge
    AlertDialog(
        onDismissRequest = actions::dismissRename,
        modifier = Modifier.glass(role = GlassRole.Panel, shape = dialogShape),
        shape = dialogShape,
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
        title = { Text("Rename session") },
        text = { OutlinedTextField(rename.name, actions::editName, singleLine = true, label = { Text("Name") }) },
        confirmButton = { TextButton(onClick = actions::saveName) { Text("Save") } },
        dismissButton = { TextButton(onClick = actions::dismissRename) { Text("Cancel") } },
    )
}
