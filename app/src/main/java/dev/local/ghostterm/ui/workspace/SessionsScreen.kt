package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment

@Composable
internal fun SessionsScreen(state: WorkspaceState, actions: Workspace) {
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Ghost Terminal", style = MaterialTheme.typography.headlineMedium)
        TextButton(onClick = dev.local.ghostterm.link.OpenLibrary.current) { Text("Ghost Link & saved history") }
        val alpine = state.distro(Environment.Alpine)
        when {
            alpine.isReady -> {
                Button(onClick = { actions.open(Environment.Alpine) }) { Text("Open Alpine") }
                TextButton(onClick = { actions.openSsh(Environment.Alpine) }) { Text("Connect via SSH") }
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
        TextButton(onClick = { actions.show(WorkspaceTab.Distros) }) { Text("Distros") }
        TextButton(onClick = { actions.show(WorkspaceTab.Control) }) { Text("Control") }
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
