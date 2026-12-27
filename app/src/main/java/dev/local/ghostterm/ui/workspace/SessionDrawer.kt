package dev.local.ghostterm.ui.workspace

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.ui.components.RowStatus
import dev.local.ghostterm.ui.components.StatusDot
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.components.label
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.SelectedInk
import dev.local.ghostterm.ui.theme.glass

/** One session row the drawer renders. Status is decided by the caller, never here. */
internal data class DrawerSession(
    val id: SessionId,
    val name: String,
    val detail: String,
    val status: RowStatus,
)

/** A drawer action: a new shell for one environment, or a mode switch. */
internal data class DrawerAction(val label: String, val onClick: () -> Unit)

/** Shown when Alpine cannot start a shell yet, with the single action that helps. */
internal data class DrawerNotice(val text: String, val actionLabel: String, val onAction: () -> Unit)

internal val OpenLibrary = staticCompositionLocalOf<() -> Unit> { {} }

private const val MIN_TARGET_DP = 48

/** The overlay drawer is a rounded graphite panel anchored to the start edge. */
internal val SessionDrawerShape = RoundedCornerShape(topEnd = 26.dp, bottomEnd = 26.dp)

/** The scrim behind the overlay drawer, dark enough to separate the panel from the terminal. */
internal val SessionDrawerScrim = Color(0x88000000)

private val SelectedSessionShape = RoundedCornerShape(15.dp)

@Composable
internal fun LocalSessionRows(state: WorkspaceState, actions: Workspace, onDismiss: () -> Unit) {
    val running = state.running
    val library = OpenLibrary.current
    running.sortedBy { it.id !in state.pinned }.forEach { row ->
        key(row.id) {
            SessionItem(row, state, actions, onDismiss)
        }
    }
    WorkspaceAction(WorkspaceIcon.Link, "Ghost Link & saved history") {
        onDismiss()
        library()
    }
    if (running.isNotEmpty() && state.distro(Environment.Alpine) != DistroState.Ready) {
        state.drawerNotice(actions)?.let { Notice(it) }
    }
}

@Composable
internal fun SessionDrawer(
    title: String,
    create: (() -> Unit)?,
    rows: @Composable (dismiss: () -> Unit) -> Unit,
    exitFullscreen: (() -> Unit)?,
    show: (WorkspaceTab) -> Unit,
    dismissible: Boolean,
    onDismiss: () -> Unit,
    developerMode: Boolean = false,
) {
    Column(
        Modifier.fillMaxWidth()
            .let {
                if (dismissible) it.verticalScroll(rememberScrollState())
                else it.edgeToEdgeScroll(sides = WindowInsetsSides.Vertical + WindowInsetsSides.Start)
            }
            .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 6.dp),
            )
            TextButton(enabled = create != null, onClick = { onDismiss(); create?.invoke() }) { Text("+ New") }
            if (dismissible) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(MIN_TARGET_DP.dp).semantics {
                    contentDescription = "Dismiss switcher"
                }) {
                    Text("✕", style = MaterialTheme.typography.titleMedium)
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        rows(onDismiss)
        if (exitFullscreen != null) {
            val exitShape = MaterialTheme.shapes.medium
            OutlinedButton(
                onClick = { onDismiss(); exitFullscreen() },
                modifier = Modifier.fillMaxWidth().heightIn(min = MIN_TARGET_DP.dp)
                    .glass(role = GlassRole.Raised, shape = exitShape),
                shape = exitShape,
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                border = null,
            ) { Text("Exit fullscreen") }
        }
        DrawerGroup("Settings")
        WorkspaceAction(WorkspaceIcon.Settings, "Terminal config", "Shortcuts, layout and TOML") {
            onDismiss()
            show(WorkspaceTab.Config)
        }
        WorkspaceAction(WorkspaceIcon.Mic, "Dictation settings", "Voice models and aliases") {
            onDismiss()
            show(WorkspaceTab.Dictation)
        }
        DrawerGroup("Manage")
        WorkspaceAction(WorkspaceIcon.Distros, "Distros", "Linux, SSH and phone storage") {
            onDismiss()
            show(WorkspaceTab.Distros)
        }
        if (developerMode) {
            WorkspaceAction(WorkspaceIcon.Control, "Control", "Local API") {
                onDismiss()
                show(WorkspaceTab.Control)
            }
        }
        WorkspaceAction(WorkspaceIcon.About, "About", "Version and licenses") {
            onDismiss()
            show(WorkspaceTab.About)
        }
    }
}

@Composable
private fun DrawerGroup(title: String) {
    Column(Modifier.padding(horizontal = 6.dp, vertical = 6.dp)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
        Text(
            title,
            modifier = Modifier.padding(top = 16.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SessionItem(
    row: DrawerSession,
    state: WorkspaceState,
    actions: Workspace,
    onDismiss: () -> Unit,
) {
    val info = state.session(row.id) ?: return
    val pinned = row.id in state.pinned
    val selected = state.current?.id == row.id
    var menu by remember { mutableStateOf(false) }
    var reveal by remember { mutableStateOf(false) }
    val context by produceState<dev.local.ghostterm.core.Foreground?>(null, info.connected) {
        value = null
        if (info.connected) value = actions.sessionActions().foreground(row.id)
    }
    val detail = listOfNotNull(row.status.label(), context?.program, context?.directory,
        info.environment.label.takeIf { !row.name.startsWith(it) }).joinToString(" · ")
    val rowBase = Modifier.fillMaxWidth().animateContentSize().heightIn(min = 64.dp)
    val rowSurface = if (selected) rowBase.glass(role = GlassRole.Selected, shape = SelectedSessionShape, elevation = 0.dp) else rowBase
    Box {
        Row(rowSurface
            .pointerInput(row.id) {
                var distance = 0f
                detectHorizontalDragGestures(
                    onDragStart = { distance = 0f },
                    onDragEnd = { if (kotlin.math.abs(distance) > 32.dp.toPx()) reveal = distance < 0 },
                ) { change, dx -> change.consume(); distance += dx }
            }, verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).combinedClickable(
                onClick = { if (reveal) reveal = false else { actions.select(row.id); onDismiss() } },
                onLongClickLabel = "Session options", onLongClick = { menu = true },
            ).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusDot(row.status)
                Column(Modifier.padding(start = 12.dp)) {
                    Text(if (pinned) "★ " + row.name else row.name, style = MaterialTheme.typography.titleMedium,
                        color = if (selected) SelectedInk else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(detail, style = MaterialTheme.typography.bodySmall,
                        color = if (selected) SelectedInk.copy(alpha = 0.82f) else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            TextButton(onClick = { actions.sessionActions().requestClose(row.id) },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics { contentDescription = "Close " + row.name }) {
                Text(if (reveal) "Close" else "×", color = when {
                    reveal -> MaterialTheme.colorScheme.error
                    selected -> SelectedInk
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                    style = if (reveal) MaterialTheme.typography.labelLarge else MaterialTheme.typography.headlineSmall)
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; actions.rename(info) })
            DropdownMenuItem(text = { Text("Duplicate") }, onClick = {
                menu = false
                onDismiss()
                actions.reopen(info, duplicate = true)
            })
            DropdownMenuItem(text = { Text(if (pinned) "Unpin" else "Pin") }, onClick = { menu = false; actions.sessionActions().pin(row.id) })
            DropdownMenuItem(text = { Text("Close") }, onClick = { menu = false; actions.sessionActions().requestClose(row.id) })
        }
    }
}

/** Keep setup available beneath the live sessions, with a separate action target. */
@Composable
private fun Notice(notice: DrawerNotice) {
    Row(
        Modifier.fillMaxWidth().padding(start = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            notice.text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = notice.onAction, modifier = Modifier.heightIn(min = MIN_TARGET_DP.dp)) {
            Text(notice.actionLabel)
        }
    }
}
