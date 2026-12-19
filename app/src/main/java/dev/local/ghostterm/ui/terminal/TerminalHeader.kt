package dev.local.ghostterm.ui.terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo

private val HeaderBackground = Color(0xff121518)

/** Attached shells have a display identity but no local environment or child process. */
internal data class TerminalPane(val id: SessionId, val title: String, val local: SessionInfo? = null, val destination: String = title) {
    constructor(session: SessionInfo) : this(session.id, session.title, session)
}

internal data class SessionNavigation(
    val count: Int,
    val add: (() -> Unit)?,
    val choose: () -> Unit,
    val step: (Int) -> Unit,
    val rename: () -> Unit,
    val open: () -> Unit,
    val context: String?,
    val readHistory: (Boolean) -> Unit,
    val linkActions: List<TerminalMenuAction> = emptyList(),
    val inputPaused: Boolean = false,
    val displayFrame: ((dev.local.ghostterm.core.Frame) -> dev.local.ghostterm.core.Frame)? = null,
    val debugAction: TerminalMenuAction? = null,
    val statusBar: (@Composable () -> Unit)? = null,
    val modalCovered: Boolean = false,
)

internal data class TerminalMenuAction(val label: String, val run: () -> Unit)

@Composable
internal fun TerminalSessionHeader(
    session: TerminalPane,
    navigation: SessionNavigation,
    onFullscreen: () -> Unit,
    onOpenMenu: () -> Unit,
    onDetach: () -> Unit,
    actions: List<TerminalMenuAction>,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val (_, onAdd, onChoose, onStep, onRename) = navigation
    val step by rememberUpdatedState(onStep)
    val haptic = LocalHapticFeedback.current
    HeaderRow(Modifier.pointerInput(session.id) {
        var distance = 0f
        detectHorizontalDragGestures(
            onDragStart = { distance = 0f },
            onDragEnd = {
                if (kotlin.math.abs(distance) >= 40.dp.toPx()) step(if (distance < 0) 1 else -1)
            },
        ) { change, dx -> change.consume(); distance += dx }
    }) {
        SessionIdentity(session, navigation, onRename, showLocalStatus = false)
        HeaderButton("Fullscreen", HeaderIcon.Fullscreen, onFullscreen)
        Box(Modifier.size(48.dp).combinedClickable(enabled = onAdd != null, onClick = { onAdd?.invoke() }, onLongClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onChoose()
        },
            onLongClickLabel = "Choose environment").semantics { contentDescription = "New session" },
            contentAlignment = Alignment.Center) {
            HeaderGlyph(HeaderIcon.Add, if (onAdd != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
        }
        Box {
            HeaderButton("Terminal options", HeaderIcon.More) {
                onOpenMenu()
                menuOpen = true
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (session.local == null) {
                    DropdownMenuItem(text = { Text("Detach") }, onClick = { menuOpen = false; onDetach() })
                }
                DropdownMenuItem(enabled = onAdd != null, text = { Text("New session in…") }, onClick = { menuOpen = false; onChoose() })
                DropdownMenuItem(text = { Text("Local history") }, onClick = {
                    menuOpen = false
                    navigation.readHistory(false)
                })
                DropdownMenuItem(text = { Text("Private history") }, onClick = {
                    menuOpen = false
                    navigation.readHistory(true)
                })
                (navigation.linkActions + listOfNotNull(navigation.debugAction) + actions).forEach { action ->
                    DropdownMenuItem(text = { Text(action.label) }, onClick = {
                        menuOpen = false
                        action.run()
                    })
                }
            }
        }
    }
    navigation.statusBar?.invoke()
}

@Composable
private fun RowScope.SessionIdentity(
    session: TerminalPane,
    navigation: SessionNavigation,
    onRename: (() -> Unit)?,
    showLocalStatus: Boolean,
) {
    val count = navigation.count
    IconButton(onClick = navigation.open, modifier = Modifier.semantics { contentDescription = "Sessions, $count" }) {
        Box(Modifier.size(26.dp).border(1.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center) {
            Text("$count", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
    Column(Modifier.weight(1f).combinedClickable(
        onClick = navigation.open, onLongClick = onRename,
        onLongClickLabel = if (onRename != null) "Rename session" else null,
    )
        .heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalArrangement = Arrangement.Center) {
        Text(session.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val status = sessionHeaderSubtitle(session, navigation.context, showLocalStatus = showLocalStatus)
        if (status != null) Text(status, style = MaterialTheme.typography.labelSmall, maxLines = 1,
            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Resolves the header subtitle without duplicating live chip status.
 *
 * In the live header (`showLocalStatus = false`), local `"Exited (N)"` and `"Reconnecting"`
 * labels are suppressed because `SessionOverlay.toLiveChip` renders them. In Reader mode
 * (`showLocalStatus = true`), the header retains them.
 */
internal fun sessionHeaderSubtitle(
    session: TerminalPane,
    context: String?,
    showLocalStatus: Boolean,
): String? = when {
    showLocalStatus && session.local?.exitCode != null -> "Exited (${session.local.exitCode})"
    showLocalStatus && session.local?.disconnected == true -> "Reconnecting"
    else -> context
}

/** Keep the session title and sidebar in the existing header slot. */
@Composable
internal fun TerminalReaderHeader(
    session: TerminalPane, navigation: SessionNavigation, copy: () -> Unit, live: () -> Unit,
) {
    HeaderRow {
        SessionIdentity(session, navigation, null, showLocalStatus = true)
        TextButton(onClick = copy) { Text("Copy") }
        TextButton(onClick = live) { Text("Live") }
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
private fun HeaderRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier.fillMaxWidth().background(HeaderBackground).padding(horizontal = 4.dp),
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
        HeaderGlyph(icon, MaterialTheme.colorScheme.onSurface)
    }
}

private enum class HeaderIcon { Fullscreen, Add, More }

@Composable
private fun HeaderGlyph(icon: HeaderIcon, tint: Color) {
    Canvas(Modifier.size(20.dp)) {
        val unit = size.width / 20f
        val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (icon) {
            HeaderIcon.Fullscreen -> drawPath(Path().apply {
                for (x in listOf(3, 17)) for (y in listOf(3, 17)) {
                    moveTo(unit * (if (x == 3) 8 else 12), unit * y)
                    lineTo(unit * x, unit * y)
                    lineTo(unit * x, unit * (if (y == 3) 8 else 12))
                }
            }, tint, style = stroke)
            HeaderIcon.Add -> drawPath(Path().apply {
                moveTo(unit * 3, unit * 10)
                lineTo(unit * 17, unit * 10)
                moveTo(unit * 10, unit * 3)
                lineTo(unit * 10, unit * 17)
            }, tint, style = stroke)
            HeaderIcon.More -> for (y in 5..15 step 5) {
                drawCircle(tint, radius = unit * 1.3f, center = Offset(unit * 10, unit * y))
            }
        }
    }
}
