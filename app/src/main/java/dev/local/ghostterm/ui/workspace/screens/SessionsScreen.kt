package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.GuestPorts
import dev.local.ghostterm.ui.components.SectionLabel
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass
import kotlin.math.abs

@Composable
internal fun SessionsScreen(
    state: WorkspaceState,
    actions: Workspace,
    openDrawer: (() -> Unit)?,
    sidebarVisible: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().drawWithCache {
        val glow = Brush.radialGradient(
            colors = listOf(Color(0xff202b2f), Color.Transparent),
            center = Offset(size.width / 2, 172.dp.toPx()),
            radius = 230.dp.toPx(),
        )
        onDrawBehind { drawRect(glow) }
    }) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (openDrawer != null) {
                IconButton(
                    onClick = openDrawer,
                    modifier = Modifier.semantics {
                        contentDescription = if (sidebarVisible) "Hide sidebar" else "Open sidebar"
                    },
                ) {
                    WorkspaceGlyph(WorkspaceIcon.Menu, tint = colors.onSurfaceVariant)
                }
            }
            Text(
                "Ghost Terminal", style = MaterialTheme.typography.titleMedium,
                letterSpacing = (-0.25).sp, color = colors.onSurface,
                modifier = Modifier.weight(1f).padding(start = 4.dp),
            )
            IconButton(
                onClick = { actions.show(WorkspaceTab.Config) },
                modifier = Modifier.semantics { contentDescription = "Terminal settings" },
            ) { WorkspaceGlyph(WorkspaceIcon.Settings, tint = colors.onSurfaceVariant) }
        }
        Column(
            Modifier.widthIn(max = 560.dp).align(Alignment.CenterHorizontally)
                .edgeToEdgeScroll(sides = WindowInsetsSides.Bottom)
                .padding(horizontal = 15.dp, vertical = 8.dp),
        ) {
            RemoteLaunch(OpenLibrary.current)
            Spacer(Modifier.height(22.dp))
            Box(Modifier.padding(horizontal = 6.dp, vertical = 6.dp)) { SectionLabel("On this phone") }
            WorkspaceAction(WorkspaceIcon.Shell, "Open Android shell", trailing = { LaunchMark() }) {
                actions.open(Environment.Android)
            }
            for (guest in listOf(Environment.Alpine, Environment.Ubuntu)) {
                HorizontalDivider(Modifier.padding(horizontal = 6.dp), color = colors.onSurface.copy(alpha = 0.07f))
                GuestLaunch(guest, state.distro(guest), actions)
            }
            val ready = Environment.entries.filter { it != Environment.Android && state.distro(it).isReady }
            if (ready.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Box(Modifier.padding(horizontal = 6.dp, vertical = 6.dp)) { SectionLabel("SSH servers") }
            }
            for (guest in ready) {
                WorkspaceAction(WorkspaceIcon.Control, "Start ${guest.label} SSH server", "Port ${GuestPorts.ssh(guest)}",
                    trailing = { LaunchMark() }) {
                    actions.openSsh(guest)
                }
            }
        }
    }
}

@Composable
private fun RemoteLaunch(open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        LinkSculpture()
        Text(
            "Ghost Link",
            modifier = Modifier.semantics {
                heading()
                contentDescription = "Ghost Link, REMOTE ACCESS"
            },
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Medium,
            letterSpacing = (-1.2).sp,
            textAlign = TextAlign.Center,
        )
        TextButton(onClick = open, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Open hosts & saved history", Modifier.weight(1f, fill = false), textAlign = TextAlign.Center)
            Spacer(Modifier.width(10.dp))
            LaunchMark(LaunchIcon.Remote, colors.primary)
        }
    }
}

@Composable
private fun LinkSculpture() {
    // The gradient rotates with each ellipse, so both ends catch the same light.
    val wire = remember {
        Brush.linearGradient(
            0f to Color.White, 0.33f to Color(0xff96bdcb),
            0.65f to Color(0xff404d54), 1f to Color(0xfff7ce95),
            start = Offset.Zero, end = Offset(89.6f, 90f),
        )
    }
    Canvas(Modifier.widthIn(max = 370.dp).fillMaxWidth().aspectRatio(350f / 192f)) {
        val stroke = Stroke(1.1f)
        scale(size.width / 350f, pivot = Offset.Zero) {
            repeat(32) { i ->
                translate(69f + 2.7f * i, 62f - 0.7f * i) {
                    rotate(i * 4.1f - 50f, pivot = Offset(64f, 45f)) {
                        drawOval(
                            wire, size = Size(128f, 90f), style = stroke,
                            alpha = 0.4f + 0.5f * abs(i - 15) / 16f,
                        )
                    }
                }
            }
        }
    }
}

private enum class LaunchIcon { Open, Setup, Remote }

@Composable
private fun LaunchMark(
    icon: LaunchIcon = LaunchIcon.Open,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Canvas(Modifier.size(20.dp)) {
        val u = size.width / 24f
        fun line(x: Int, y: Int, endX: Int, endY: Int) =
            drawLine(tint, Offset(x * u, y * u), Offset(endX * u, endY * u), 1.65f * u, StrokeCap.Round)
        val direction = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
        scale(scaleX = direction, scaleY = 1f) {
            when (icon) {
                LaunchIcon.Setup -> {
                    line(12, 4, 12, 20)
                    line(4, 12, 20, 12)
                }
                LaunchIcon.Remote -> {
                    line(5, 12, 19, 12)
                    line(13, 6, 19, 12)
                    line(13, 18, 19, 12)
                }
                LaunchIcon.Open -> {
                    line(5, 19, 18, 6)
                    line(7, 6, 18, 6)
                    line(18, 6, 18, 17)
                }
            }
        }
    }
}

@Composable
private fun GuestLaunch(guest: Environment, distro: DistroState, actions: Workspace) {
    val name = guest.label
    when {
        distro.isReady -> WorkspaceAction(WorkspaceIcon.Shell, "Open $name", trailing = { LaunchMark() }) { actions.open(guest) }
        distro is DistroState.Installing -> GuestProgress(name, distro.stage, downloadBar(distro.bytes, distro.total).progress) {
            actions.cancelSetup(guest)
        }
        distro is DistroState.SettingUp -> GuestProgress(name, distro.stage, null) { actions.cancelSetup(guest) }
        else -> {
            val failure = distro as? DistroState.Failed
            WorkspaceAction(WorkspaceIcon.Distros, if (failure == null) "Set up $name" else "Retry $name setup",
                failure?.message, trailing = { LaunchMark(LaunchIcon.Setup) }) { actions.setup(guest) }
            if (distro.hasUnconfiguredShell) {
                WorkspaceAction(WorkspaceIcon.Shell, "Open existing $name shell", trailing = { LaunchMark() }) { actions.open(guest) }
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
