package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import dev.local.ghostterm.ui.terminal.scroll.ReadingPosition
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.SelectedInk
import dev.local.ghostterm.ui.theme.glass

internal enum class WorkspaceIcon { Menu, Settings, Shell, Link, Mic, Distros, Control, About, Down }

/** The label supplies the accessible name. Icons use the terminal header's rounded line style. */
@Composable
internal fun WorkspaceGlyph(
    icon: WorkspaceIcon,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.primary,
) {
    Canvas(modifier.size(22.dp)) {
        val u = size.width / 24f
        val stroke = Stroke(1.8f * u, cap = StrokeCap.Round)
        fun point(x: Int, y: Int) = Offset(x * u, y * u)
        fun line(x: Int, y: Int, endX: Int, endY: Int) =
            drawLine(tint, point(x, y), point(endX, endY), stroke.width, stroke.cap)
        fun box(x: Int, y: Int, w: Int, h: Int, radius: Int) = drawRoundRect(
            tint, point(x, y), Size(w * u, h * u), androidx.compose.ui.geometry.CornerRadius(radius * u), style = stroke,
        )
        when (icon) {
            WorkspaceIcon.Down -> {
                line(12, 4, 12, 20)
                line(5, 13, 12, 20)
                line(19, 13, 12, 20)
            }
            WorkspaceIcon.Menu -> for (y in listOf(5, 12, 19)) line(3, y, 21, y)
            WorkspaceIcon.Settings -> {
                for ((x, y) in listOf(8 to 5, 16 to 12, 10 to 19)) {
                    line(2, y, x - 2, y)
                    drawCircle(tint, 2.3f * u, point(x, y), style = stroke)
                    line(x + 2, y, 22, y)
                }
            }
            WorkspaceIcon.Shell -> {
                line(4, 5, 11, 12)
                line(11, 12, 4, 19)
                line(13, 19, 21, 19)
            }
            WorkspaceIcon.Link -> {
                drawArc(tint, 90f, 180f, false, point(2, 7), Size(10 * u, 10 * u), style = stroke)
                drawArc(tint, -90f, 180f, false, point(12, 7), Size(10 * u, 10 * u), style = stroke)
                for (y in listOf(7, 17)) {
                    line(7, y, 10, y)
                    line(14, y, 17, y)
                }
                line(8, 12, 16, 12)
            }
            WorkspaceIcon.Mic -> {
                box(9, 2, 6, 12, 3)
                drawArc(tint, 0f, 180f, false, point(5, 4), Size(14 * u, 14 * u), style = stroke)
                line(12, 18, 12, 22)
            }
            WorkspaceIcon.Distros -> {
                line(2, 8, 12, 3)
                line(12, 3, 22, 8)
                for (y in listOf(8, 12, 16)) {
                    line(2, y, 12, y + 5)
                    line(12, y + 5, 22, y)
                }
            }
            WorkspaceIcon.Control -> {
                for (y in listOf(3, 14)) {
                    box(2, y, 20, 7, 2)
                    drawCircle(tint, 1.2f * u, Offset(6 * u, (y + 3.5f) * u))
                }
            }
            WorkspaceIcon.About -> {
                drawCircle(tint, 9.5f * u, point(12, 12), style = stroke)
                drawCircle(tint, 1.2f * u, Offset(12 * u, 7.5f * u))
                line(12, 11, 12, 17)
            }
        }
    }
}

@Composable
internal fun WorkspaceAction(
    icon: WorkspaceIcon,
    label: String,
    detail: String? = null,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    val role = if (highlighted) GlassRole.Selected else GlassRole.Panel
    Surface(
        onClick = onClick,
        modifier = Modifier.glass(role = role, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = if (highlighted) SelectedInk else MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            WorkspaceGlyph(icon, tint = if (highlighted) SelectedInk else MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                if (detail != null) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (highlighted) SelectedInk.copy(alpha = 0.82f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** A stream of new frames and the switch to a snapshot share one visible interval. */
@Composable
internal fun LiveOutputOverlay(position: ReadingPosition, snapshot: Boolean, modifier: Modifier = Modifier) {
    var expanded by remember(position) { mutableStateOf(true) }
    LaunchedEffect(position) {
        delay(3_000)
        expanded = false
    }
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.focusProperties { canFocus = false }
            .semantics { if (!expanded) contentDescription = "Live output" }
            .clickable(role = Role.Button, onClick = position::live)
            .padding(8.dp)
            .glass(role = GlassRole.Panel, shape = CircleShape)
            .heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (expanded) {
            Text(
                if (snapshot) "Snapshot · input is live" else "Input goes to live",
                Modifier.weight(1f, fill = false).padding(horizontal = 12.dp),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("Live output", style = MaterialTheme.typography.labelMedium, color = colors.primary, maxLines = 1)
        }
        WorkspaceGlyph(WorkspaceIcon.Down, Modifier.padding(8.dp).size(16.dp))
    }
}
