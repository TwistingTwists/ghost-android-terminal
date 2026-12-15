package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.GuestPorts

@Composable
internal fun SessionsScreen(state: WorkspaceState, actions: Workspace, openDrawer: (() -> Unit)?) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (openDrawer != null) {
                IconButton(onClick = openDrawer, modifier = Modifier.semantics { contentDescription = "Open sidebar" }) {
                    WorkspaceGlyph(WorkspaceIcon.Menu)
                }
            }
            Text("Ghost Terminal", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).padding(start = 8.dp))
            IconButton(
                onClick = { actions.show(WorkspaceTab.Config) },
                modifier = Modifier.semantics { contentDescription = "Terminal settings" },
            ) { WorkspaceGlyph(WorkspaceIcon.Settings) }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
        Column(
            Modifier.widthIn(max = 560.dp).align(Alignment.CenterHorizontally)
                .verticalScroll(rememberScrollState())
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionLabel("On this phone")
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column {
                    WorkspaceAction(WorkspaceIcon.Shell, "Open Android shell") { actions.open(Environment.Android) }
                    for (guest in listOf(Environment.Alpine, Environment.Ubuntu)) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                        GuestLaunch(guest, state.distro(guest), actions)
                    }
                }
            }
            SectionLabel("Remote access")
            WorkspaceAction(WorkspaceIcon.Link, "Ghost Link & saved history", highlighted = true,
                onClick = OpenLibrary.current)
            for (guest in Environment.entries.filter { it != Environment.Android && state.distro(it).isReady }) {
                WorkspaceAction(WorkspaceIcon.Control, "Start ${guest.label} SSH server", "Port ${GuestPorts.ssh(guest)}") {
                    actions.openSsh(guest)
                }
            }
        }
    }
}

@Composable
private fun GuestLaunch(guest: Environment, distro: DistroState, actions: Workspace) {
    val name = guest.label
    when {
        distro.isReady -> WorkspaceAction(WorkspaceIcon.Shell, "Open $name") { actions.open(guest) }
        distro is DistroState.Installing -> GuestProgress(name, distro.stage, downloadBar(distro.bytes, distro.total).progress) {
            actions.cancelSetup(guest)
        }
        distro is DistroState.SettingUp -> GuestProgress(name, distro.stage, null) { actions.cancelSetup(guest) }
        else -> {
            val failure = distro as? DistroState.Failed
            WorkspaceAction(WorkspaceIcon.Distros, if (failure == null) "Set up $name" else "Retry $name setup",
                failure?.message) { actions.setup(guest) }
            if (distro.hasUnconfiguredShell) {
                WorkspaceAction(WorkspaceIcon.Shell, "Open existing $name shell") { actions.open(guest) }
            }
        }
    }
}

@Composable
private fun GuestProgress(name: String, stage: String, progress: Float?, cancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$name · $stage", style = MaterialTheme.typography.titleSmall)
        if (progress == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        TextButton(onClick = cancel) { Text("Cancel setup") }
    }
}
