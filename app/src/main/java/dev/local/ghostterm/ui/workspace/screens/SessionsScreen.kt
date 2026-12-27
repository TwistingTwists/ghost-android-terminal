package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.GuestPorts
import dev.local.ghostterm.ui.components.SectionLabel
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass

@Composable
internal fun SessionsScreen(state: WorkspaceState, actions: Workspace, openDrawer: (() -> Unit)?) {
    Column(Modifier.fillMaxSize()) {
        val headerShape = RoundedCornerShape(25.dp)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)
                .glass(role = GlassRole.Panel, shape = headerShape),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (openDrawer != null) {
                IconButton(onClick = openDrawer, modifier = Modifier.semantics { contentDescription = "Open sidebar" }) {
                    WorkspaceGlyph(WorkspaceIcon.Menu)
                }
            }
            Text(
                "Ghost Terminal", style = MaterialTheme.typography.titleMedium,
                letterSpacing = 1.5.sp, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            IconButton(
                onClick = { actions.show(WorkspaceTab.Config) },
                modifier = Modifier.semantics { contentDescription = "Terminal settings" },
            ) { WorkspaceGlyph(WorkspaceIcon.Settings) }
        }
        Column(
            Modifier.widthIn(max = 560.dp).align(Alignment.CenterHorizontally)
                .edgeToEdgeScroll(sides = WindowInsetsSides.Bottom)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RemoteLaunch(OpenLibrary.current)
            Spacer(Modifier.height(2.dp))
            SectionLabel("On this phone")
            Column {
                WorkspaceAction(WorkspaceIcon.Shell, "Open Android shell") { actions.open(Environment.Android) }
                for (guest in listOf(Environment.Alpine, Environment.Ubuntu)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                    GuestLaunch(guest, state.distro(guest), actions)
                }
            }
            val ready = Environment.entries.filter { it != Environment.Android && state.distro(it).isReady }
            if (ready.isNotEmpty()) SectionLabel("SSH servers")
            for (guest in ready) {
                WorkspaceAction(WorkspaceIcon.Control, "Start ${guest.label} SSH server", "Port ${GuestPorts.ssh(guest)}") {
                    actions.openSsh(guest)
                }
            }
        }
    }
}

@Composable
private fun RemoteLaunch(open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.extraLarge
    Surface(
        modifier = Modifier.glass(role = GlassRole.Panel, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = colors.onSurface,
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("REMOTE ACCESS", style = MaterialTheme.typography.labelSmall,
                        letterSpacing = 1.4.sp, color = colors.primary)
                    Text("Ghost Link", style = MaterialTheme.typography.headlineMedium,
                        letterSpacing = (-0.7).sp)
                }
                Canvas(Modifier.size(84.dp)) {
                    val u = size.minDimension / 100
                    repeat(14) { i ->
                        drawCircle(
                            color = colors.primary.copy(alpha = 0.26f + i * 0.055f),
                            radius = (35f - i * 1.3f) * u,
                            center = Offset((37f + i * 3.1f) * u, (63f - i * 2.6f) * u),
                            style = Stroke(1.dp.toPx()),
                        )
                    }
                }
            }
            Button(onClick = open, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)) {
                Text("Open hosts & saved history")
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
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth()
            .glass(role = GlassRole.Raised, shape = MaterialTheme.shapes.medium)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("$name · $stage", style = MaterialTheme.typography.titleSmall)
        if (progress == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = colors.primary, trackColor = colors.surfaceVariant)
        } else {
            LinearProgressIndicator(
                progress = { progress }, modifier = Modifier.fillMaxWidth(),
                color = colors.primary, trackColor = colors.surfaceVariant,
            )
        }
        TextButton(onClick = cancel) { Text("Cancel setup") }
    }
}
