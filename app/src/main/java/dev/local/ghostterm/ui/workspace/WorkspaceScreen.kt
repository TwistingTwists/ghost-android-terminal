package dev.local.ghostterm.ui.workspace

import android.content.ClipData
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.bridge.CatalogBridgeService.Target
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.runtime.PhoneStorage
import dev.local.ghostterm.ui.input.LocalSharedImages
import dev.local.ghostterm.ui.input.noticeCandidate
import dev.local.ghostterm.ui.notices.NoticeHostBar
import dev.local.ghostterm.ui.terminal.feedbackNoticeCandidate

internal class WorkspaceWindow(
    val copy: (label: String, text: String, sensitive: Boolean) -> Unit,
    val clip: () -> ClipData?,
    val openInBrowser: (Uri) -> Unit,
    val systemBars: (fullscreen: Boolean) -> Unit,
    val openAccessibilitySettings: () -> Unit,
    val startStore: (Target) -> Unit,
)

/** The launcher and every local shell use the same sidebar and settings destinations. */
@Composable
internal fun WorkspaceScreen(
    actions: Workspace,
    window: WorkspaceWindow,
    terminal: @Composable (WorkspaceState, SessionInfo, WorkspaceNavigation) -> Unit,
) {
    val state by actions.observe().collectAsStateWithLifecycle()
    val shares = LocalSharedImages.current
    val shareDialogOpen = shares?.dialogOpen == true
    val workspaceDialogOpen = state.askForPhoneStorage ||
        state.pendingClose != null ||
        state.choosing ||
        state.pendingRename != null
    LaunchedEffect(actions) { actions.enter() }
    WorkspaceScaffold(
        fullscreen = state.fullscreen, setFullscreen = actions::setFullscreen,
        tab = state.tab, show = actions::show,
        managementFeedback = actions.managementFeedback,
        managementCovered = workspaceDialogOpen || shareDialogOpen,
        management = { tab ->
            if (tab == WorkspaceTab.Distros) DistrosScreen(state, actions)
            else ControlScreen(state, actions, window)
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
            val receipts = remember(actions.workspaceFeedback, feedbackReceipt, shares, sharedReceipt) {
                buildList(2) {
                    feedbackReceipt?.let { add(feedbackNoticeCandidate(actions.workspaceFeedback, it)) }
                    shares?.noticeCandidate(sharedReceipt)?.let(::add)
                }
            }
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).imePadding()) {
                NoticeHostBar(
                    liveChips = emptyList(),
                    receipts = receipts,
                    eligible = !navigation.covered && !workspaceDialogOpen && !shareDialogOpen,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
                SessionsScreen(state, actions, navigation.drawerButton)
            }
        }
    }
    dialogs(state, actions)
}

@Composable
private fun dialogs(state: WorkspaceState, actions: Workspace) {
    if (state.askForPhoneStorage) PhoneStoragePrompt(actions)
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
