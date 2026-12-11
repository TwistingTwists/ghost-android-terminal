package dev.local.ghostterm.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.local.ghostterm.core.SessionInfo

private val HeaderBackground = Color(0xff151819)
private val HeaderRim = Brush.verticalGradient(listOf(Color(0xff3d4442), Color(0xff252927)))
private val SessionShape = RoundedCornerShape(16.dp)

internal data class TerminalMenuAction(val label: String, val run: () -> Unit)

@Composable
internal fun TerminalSessionHeader(
    session: SessionInfo,
    onOpenDrawer: () -> Unit,
    onFullscreen: () -> Unit,
    onOpenMenu: () -> Unit,
    actions: List<TerminalMenuAction>,
) {
    var menuOpen by remember { mutableStateOf(false) }
    HeaderRow {
        val detail = when {
            session.exitCode != null -> "Exited (${session.exitCode})"
            session.disconnected -> "Reconnecting"
            session.title == session.environment.label -> "Running"
            else -> session.environment.label
        }
        Surface(
            onClick = onOpenDrawer,
            color = Color(0xff222725),
            shape = SessionShape,
            modifier = Modifier.weight(1f).heightIn(min = 52.dp)
                .border(1.dp, HeaderRim, SessionShape)
                .semantics { contentDescription = "Sessions, ${session.title}" },
        ) {
            Row(
                Modifier.padding(start = 8.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier.size(34.dp)
                        .background(Color(0xff142b24), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    HeaderGlyph(HeaderIcon.Terminal, MaterialTheme.colorScheme.primary)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        session.title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        val statusColor = if (session.connected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline
                        Box(Modifier.size(5.dp).background(statusColor, CircleShape))
                        Text(
                            detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                HeaderGlyph(HeaderIcon.Menu, MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HeaderButton("Fullscreen", HeaderIcon.Fullscreen, onFullscreen)
        Box {
            HeaderButton("Terminal options", HeaderIcon.More) {
                onOpenMenu()
                menuOpen = true
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                actions.forEach { action ->
                    DropdownMenuItem(text = { Text(action.label) }, onClick = {
                        menuOpen = false
                        action.run()
                    })
                }
            }
        }
    }
}

@Composable
internal fun TerminalSelectionHeader(onCopy: () -> Unit, onCancel: () -> Unit) {
    HeaderRow {
        TextButton(onClick = onCopy) { Text("Copy selection") }
        TextButton(onClick = onCancel) { Text("Cancel") }
    }
}

@Composable
private fun HeaderRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(HeaderBackground)
            .padding(start = 12.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
    HorizontalDivider(color = Color(0xff282e2c))
}

@Composable
private fun HeaderButton(label: String, icon: HeaderIcon, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label },
    ) {
        Box(
            Modifier.size(36.dp).background(Color(0xff212624), CircleShape)
                .border(1.dp, HeaderRim, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            HeaderGlyph(icon, MaterialTheme.colorScheme.onSurface)
        }
    }
}

private enum class HeaderIcon { Terminal, Menu, Fullscreen, More }

@Composable
private fun HeaderGlyph(icon: HeaderIcon, tint: Color) {
    Canvas(Modifier.size(20.dp)) {
        val unit = size.width / 20f
        val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (icon) {
            HeaderIcon.Terminal -> drawPath(Path().apply {
                moveTo(unit * 3, unit * 6)
                lineTo(unit * 7, unit * 10)
                lineTo(unit * 3, unit * 14)
                moveTo(unit * 10, unit * 14)
                lineTo(unit * 16, unit * 14)
            }, tint, style = stroke)
            // Three rules, the drawer's affordance everywhere else on the phone.
            HeaderIcon.Menu -> for (y in 6..14 step 4) {
                drawPath(Path().apply {
                    moveTo(unit * 4, unit * y)
                    lineTo(unit * 16, unit * y)
                }, tint, style = stroke)
            }
            HeaderIcon.Fullscreen -> drawPath(Path().apply {
                moveTo(unit * 3, unit * 7)
                lineTo(unit * 3, unit * 3)
                lineTo(unit * 7, unit * 3)
                moveTo(unit * 13, unit * 3)
                lineTo(unit * 17, unit * 3)
                lineTo(unit * 17, unit * 7)
                moveTo(unit * 17, unit * 13)
                lineTo(unit * 17, unit * 17)
                lineTo(unit * 13, unit * 17)
                moveTo(unit * 7, unit * 17)
                lineTo(unit * 3, unit * 17)
                lineTo(unit * 3, unit * 13)
            }, tint, style = stroke)
            HeaderIcon.More -> for (y in 5..15 step 5) {
                drawCircle(tint, radius = unit * 1.3f, center = Offset(unit * 10, unit * y))
            }
        }
    }
}
