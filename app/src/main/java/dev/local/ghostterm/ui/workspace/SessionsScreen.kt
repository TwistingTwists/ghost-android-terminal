package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.ui.RowStatus
import dev.local.ghostterm.ui.SessionRow

@Composable
internal fun SessionsScreen(state: WorkspaceState, actions: Workspace) {
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Ghost Terminal", style = MaterialTheme.typography.headlineMedium)
        val alpine = state.distro(Environment.Alpine)
        when {
            alpine.isReady -> {
                Button(onClick = { actions.open(Environment.Alpine) }) { Text("Open Alpine") }
                TextButton(onClick = actions::openSsh) { Text("Connect via SSH") }
            }
            alpine is DistroState.Failed -> {
                Text(alpine.message, color = MaterialTheme.colorScheme.error)
                Button(onClick = { actions.setup(Environment.Alpine) }) { Text("Retry setup") }
            }
            alpine is DistroState.Installing -> AlpineProgress(alpine.stage, alpine.bytes, alpine.total, actions)
            alpine is DistroState.SettingUp -> AlpineProgress(alpine.stage, 0L, null, actions)
            else -> Button(onClick = { actions.setup(Environment.Alpine) }) { Text("Set up Alpine") }
        }
        if (alpine.hasUnconfiguredShell) {
            TextButton(onClick = { actions.open(Environment.Alpine) }) { Text("Open existing Alpine shell") }
        }
        OutlinedButton(onClick = { actions.showConnections(true) }) { Text("Connections") }
        TextButton(onClick = { actions.open(Environment.Android) }) { Text("Open Android shell") }
    }
}

@Composable
private fun AlpineProgress(stage: String, bytes: Long, total: Long?, actions: Workspace) {
    Text(stage)
    val progress = downloadBar(bytes, total).progress
    if (progress == null) LinearProgressIndicator()
    else LinearProgressIndicator(progress = { progress })
    TextButton(onClick = { actions.cancelSetup(Environment.Alpine) }) { Text("Cancel setup") }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectionsSheet(state: WorkspaceState, actions: Workspace) {
    if (state.showConnections) {
        ModalBottomSheet(onDismissRequest = { actions.showConnections(false) }) {
            SessionPicker(state, actions)
        }
    }
}

@Composable
private fun SessionPicker(state: WorkspaceState, actions: Workspace) {
    val current = state.current?.id
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
        .padding(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
        Text("Connections", style = MaterialTheme.typography.headlineSmall)
        val sessions = state.sessions
        val running = sessions.filter { it.exitCode == null }
        val exited = sessions.filter { it.exitCode != null }
        // A group with no sessions goes with its label: an empty "Exited" heading over nothing
        // reads as a state the sheet failed to load rather than as an absent one.
        listOf("Running" to running, "Exited" to exited).forEach { (group, entries) ->
            if (entries.isEmpty()) return@forEach
            Text(
                group,
                Modifier.padding(top = 14.dp, bottom = 4.dp),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            entries.forEach { session ->
                SessionRow(
                    name = session.title,
                    detail = session.pickerDetail(),
                    status = session.pickerStatus(current),
                    statusText = session.pickerStatusText(),
                    selected = session.id == current,
                    onClick = { actions.select(session.id) },
                )
            }
        }
        Text(
            "New local shell",
            Modifier.padding(top = 16.dp, bottom = 5.dp),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Environment.entries.forEach { environment ->
                if (environment == Environment.Android || state.distro(environment).hasShell) {
                    OutlinedButton(onClick = { actions.open(environment) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 5.dp)) {
                        Text(environment.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (state.distro(Environment.Alpine).isReady) {
            OutlinedButton(onClick = actions::openSsh,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp).heightIn(min = 48.dp)) {
                Text("Connect via SSH", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { actions.show(WorkspaceTab.Distros) }, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) {
                Text("Distros", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(onClick = { actions.show(WorkspaceTab.Control) }, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) {
                Text("Control", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * The dot a connection row shows: [RowStatus.Active] for the session on screen,
 * [RowStatus.Running] for the other live shells, and [RowStatus.Exited] — the hollow ring — once
 * the shell has exited.
 */
private fun SessionInfo.pickerStatus(current: SessionId?): RowStatus = when {
    exitCode != null -> RowStatus.Exited
    id == current -> RowStatus.Active
    else -> RowStatus.Running
}

/**
 * The leading word when the state has to be spelled out: "Exited (0)". Null for a live shell,
 * which keeps the plain status label.
 */
private fun SessionInfo.pickerStatusText(): String? = exitCode?.let { "Exited ($it)" }

/**
 * The rest of the row's state line. Every session in this app is a shell on this phone, so the
 * environment is the whole context; the exit code now belongs to the status word, not here.
 */
private fun SessionInfo.pickerDetail(): String = "${environment.label} · This phone"

