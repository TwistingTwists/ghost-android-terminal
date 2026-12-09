package dev.local.ghostterm.ui.workspace

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.bridge.CatalogBridgeService.Target
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.runtime.PhoneStorage
import dev.local.ghostterm.ui.FeedbackBanner

internal class WorkspaceWindow(
    val copy: (label: String, text: String, sensitive: Boolean) -> Unit,
    val clip: () -> ClipData?,
    val openInBrowser: (Uri) -> Unit,
    val systemBars: (fullscreen: Boolean, reader: Boolean) -> Unit,
    val openAccessibilitySettings: () -> Unit,
    val startStore: (Target) -> Unit,
)

@Composable
internal fun WorkspaceScreen(
    actions: Workspace,
    window: WorkspaceWindow,
    feedback: Feedback,
    terminal: @Composable (WorkspaceState, SessionInfo) -> Unit,
) {
    val state by actions.observe().collectAsStateWithLifecycle()
    val current = state.current
    val showTerminal = state.tab == WorkspaceTab.Sessions && current != null
    val insets = if (showTerminal) Modifier else Modifier.safeDrawingPadding().imePadding()

    BackHandler(enabled = state.tab != WorkspaceTab.Sessions) { actions.show(WorkspaceTab.Sessions) }
    LaunchedEffect(actions) { actions.enter() }

    Column(Modifier.fillMaxSize().then(insets)) {
        if (state.tab != WorkspaceTab.Sessions) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { actions.show(WorkspaceTab.Sessions) }) { Text("‹ Terminal") }
                Text(state.tab.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
            }
        }
        if (!showTerminal) FeedbackBanner(feedback)
        when (state.tab) {
            WorkspaceTab.Sessions -> if (current == null) SessionsScreen(state, actions) else terminal(state, current)
            WorkspaceTab.Distros -> DistrosScreen(state, actions)
            WorkspaceTab.Control -> ControlScreen(state, actions, window)
        }
    }

    ConnectionsSheet(state, actions)
    if (state.askForPhoneStorage) PhoneStoragePrompt(actions)
    state.rename?.let { RenameDialog(it, actions) }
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
