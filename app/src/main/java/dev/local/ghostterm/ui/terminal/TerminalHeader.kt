package dev.local.ghostterm.ui.terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.WarmAccent
import dev.local.ghostterm.ui.theme.glass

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

internal data class TerminalSelectionActions(val onCopy: () -> Unit, val onCancel: () -> Unit)

/** Last non-null subtitle, kept for a selection overlay that measures the identity slot. */
private class HeaderSubtitleMemory { var value: String? = null }

/** Pill shape for the quiet glass header surface. Draw-only: header bounds stay unchanged. */
private val HeaderShape = RoundedCornerShape(25.dp)

/** The session state the header dot reports, with its TalkBack state label. */
internal enum class HeaderStatus(val label: String) {
    Connected("Connected"),
    Reconnecting("Reconnecting"),
    Exited("Exited"),
}

/** Resolves the header state from the local session fields; linked panes with no local session stay connected. */
internal fun headerStatus(local: SessionInfo?): HeaderStatus = when {
    local?.disconnected == true -> HeaderStatus.Reconnecting
    local?.exitCode != null -> HeaderStatus.Exited
    else -> HeaderStatus.Connected
}

/** Only the healthy state is a filled dot; the other states draw a hollow ring so color is never the only cue. */
internal fun HeaderStatus.isFilledDot(): Boolean = this == HeaderStatus.Connected

@Composable
internal fun TerminalSessionHeader(
    session: TerminalPane,
    navigation: SessionNavigation,
    onFullscreen: () -> Unit,
    onOpenMenu: () -> Unit,
    onDetach: () -> Unit,
    actions: List<TerminalMenuAction>,
    selection: TerminalSelectionActions? = null,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val (_, onAdd, onChoose, onStep, onRename) = navigation
    val step by rememberUpdatedState(onStep)
    val haptic = LocalHapticFeedback.current
    val selecting = selection != null
    LaunchedEffect(selecting) { if (selecting) menuOpen = false }
    val liveSubtitle = sessionHeaderSubtitle(session, navigation.context, showLocalStatus = false)
    val subtitleMemory = remember(session.id) { HeaderSubtitleMemory() }
    SideEffect { if (!selecting) subtitleMemory.value = liveSubtitle }
    val subtitle = liveSubtitle ?: if (selecting) subtitleMemory.value else null
    val swipe = if (selecting) Modifier else Modifier.pointerInput(session.id) {
        var distance = 0f
        detectHorizontalDragGestures(
            onDragStart = { distance = 0f },
            onDragEnd = {
                if (kotlin.math.abs(distance) >= 40.dp.toPx()) step(if (distance < 0) 1 else -1)
            },
        ) { change, dx -> change.consume(); distance += dx }
    }
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth()) {
            HeaderSurface(swipe.then(if (selecting) Modifier.clearAndSetSemantics {} else Modifier)) {
                SessionIdentity(session, navigation, onRename, subtitle, enabled = !selecting)
                HeaderButton("Fullscreen", HeaderIcon.Fullscreen, onFullscreen, enabled = !selecting)
                Box(Modifier.size(48.dp).combinedClickable(enabled = onAdd != null && !selecting, onClick = { onAdd?.invoke() }, onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onChoose()
                },
                    onLongClickLabel = "Choose environment").semantics { contentDescription = "New session" },
                    contentAlignment = Alignment.Center) {
                    HeaderGlyph(HeaderIcon.Add, if (onAdd != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
                }
                Box {
                    HeaderButton(
                        label = "Terminal options",
                        icon = HeaderIcon.More,
                        onClick = { onOpenMenu(); menuOpen = true },
                        enabled = !selecting,
                    )
                    DropdownMenu(expanded = menuOpen && !selecting, onDismissRequest = { menuOpen = false }) {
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
            if (selection != null) TerminalSelectionOverlay(selection, Modifier.matchParentSize())
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
        val strip = navigation.statusBar
        if (strip != null) {
            Box(Modifier.fillMaxWidth()) {
                strip()
                if (selecting) Box(Modifier.matchParentSize().consumeTouches())
            }
        }
    }
}

@Composable
private fun RowScope.SessionIdentity(
    session: TerminalPane,
    navigation: SessionNavigation,
    onRename: (() -> Unit)?,
    subtitle: String?,
    enabled: Boolean = true,
) {
    val count = navigation.count
    val status = headerStatus(session.local)
    IconButton(
        onClick = navigation.open,
        enabled = enabled,
        modifier = Modifier.semantics { contentDescription = "Sessions, $count" },
    ) {
        Box(Modifier.size(26.dp).border(1.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center) {
            Text("$count", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
    Column(Modifier.weight(1f).combinedClickable(
        enabled = enabled,
        onClick = navigation.open, onLongClick = onRename,
        onLongClickLabel = if (onRename != null) "Rename session" else null,
    )
        .semantics { stateDescription = status.label }
        .heightIn(min = 48.dp).padding(horizontal = 8.dp), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderStatusDot(status)
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text(
                    session.title, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Session state as a dot beside the title and subtitle; its state is also reported as semantics. */
@Composable
private fun HeaderStatusDot(status: HeaderStatus) {
    val tint = when (status) {
        HeaderStatus.Connected -> MaterialTheme.colorScheme.tertiary
        HeaderStatus.Reconnecting -> WarmAccent
        HeaderStatus.Exited -> MaterialTheme.colorScheme.outline
    }
    val dot = Modifier.size(7.dp)
    if (status.isFilledDot()) Box(dot.background(tint, CircleShape)) else Box(dot.border(1.5.dp, tint, CircleShape))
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
        SessionIdentity(session, navigation, null, sessionHeaderSubtitle(session, navigation.context, showLocalStatus = true))
        TextButton(onClick = copy) { Text("Copy") }
        TextButton(onClick = live) { Text("Live") }
    }
}

@Composable
private fun TerminalSelectionOverlay(selection: TerminalSelectionActions, modifier: Modifier = Modifier) {
    Box(modifier.clip(HeaderShape).background(MaterialTheme.colorScheme.surface)) {
        // Block touches over the hidden title and buttons without disturbing the action buttons above.
        Box(Modifier.matchParentSize().consumeTouches())
        Row(
            Modifier.matchParentSize().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) { SelectionButtons(selection) }
    }
}

@Composable
private fun RowScope.SelectionButtons(selection: TerminalSelectionActions) {
    // Yield space to Cancel at large fonts without stretching over the hidden header.
    TextButton(onClick = selection.onCopy, modifier = Modifier.weight(1f, fill = false)) {
        Text("Copy selection", maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    TextButton(onClick = selection.onCancel) { Text("Cancel", maxLines = 1) }
}

/** Consumes touches in the Main pass so they never reach controls behind the selection slot. */
private fun Modifier.consumeTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            event.changes.forEach { if (!it.isConsumed) it.consume() }
        }
    }
}

@Composable
private fun HeaderRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    HeaderSurface(modifier, content)
    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
}

@Composable
private fun HeaderSurface(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier.fillMaxWidth()
            .glass(role = GlassRole.Panel, shape = HeaderShape)
            .clip(HeaderShape)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun HeaderButton(label: String, icon: HeaderIcon, onClick: () -> Unit, enabled: Boolean = true) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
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
