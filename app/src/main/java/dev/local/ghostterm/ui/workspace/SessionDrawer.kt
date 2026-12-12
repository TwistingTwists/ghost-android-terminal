package dev.local.ghostterm.ui.workspace

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.ui.RowStatus
import dev.local.ghostterm.ui.label
import dev.local.ghostterm.ui.StatusDot

/** One session row the drawer renders. Status is decided by the caller, never here. */
internal data class DrawerSession(
    val id: SessionId,
    val name: String,
    val detail: String,
    val status: RowStatus,
    val statusText: String?,
)

/** A drawer action: a new shell for one environment, or a mode switch. */
internal data class DrawerAction(val label: String, val onClick: () -> Unit)

/** Shown when Alpine cannot start a shell yet, with the single action that helps. */
internal data class DrawerNotice(val text: String, val actionLabel: String, val onAction: () -> Unit)

private const val MIN_TARGET_DP = 48

@Composable
internal fun SessionDrawer(
    running: List<DrawerSession>,
    exited: List<DrawerSession>,
    actions: Workspace,
    state: WorkspaceState,
    modes: List<DrawerAction>,
    exit: DrawerAction?,
    notice: DrawerNotice?,
    dismissible: Boolean,
    onDismiss: () -> Unit,
    onSelect: (SessionId) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .then(if (dismissible) Modifier else Modifier.systemBarsPadding())
            .verticalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Sessions · ${running.size + exited.size}",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { onDismiss(); actions.sessionActions().choose(true) }) { Text("+ New") }
            if (dismissible) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(MIN_TARGET_DP.dp).semantics {
                    contentDescription = "Dismiss switcher"
                }) {
                    Text("✕", style = MaterialTheme.typography.titleMedium)
                }
            }
        }

        notice?.let { Notice(it) }

        val groups = listOf(running, exited)
        groups.forEachIndexed { index, rows ->
            if (rows.isNotEmpty()) {
                if (index == 1) DrawerHeading("Exited")
                rows.sortedBy { it.id !in state.pinned }.forEach { row ->
                    key(row.id) {
                        SessionItem(row, state, actions, onSelect, onDismiss)
                    }
                }
            }
        }
        if (exited.any { it.id !in state.pinned }) {
            TextButton(onClick = actions.sessionActions()::closeExited) {
                Text(if (exited.any { it.id in state.pinned }) "Close unpinned exited sessions" else "Close exited sessions")
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.surfaceVariant)
        val open = dev.local.ghostterm.link.OpenLibrary.current
        TextButton(onClick = { onDismiss(); open() }, modifier = Modifier.fillMaxWidth()) { Text("Ghost Link & saved history") }
        ActionRow(modes)
        exit?.let { ActionRow(listOf(it)) }
    }
}

@Composable
private fun SessionItem(
    row: DrawerSession,
    state: WorkspaceState,
    actions: Workspace,
    onSelect: (SessionId) -> Unit,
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
    val detail = listOfNotNull(row.statusText ?: row.status.label(), context?.program, context?.directory,
        info.environment.label.takeIf { !row.name.startsWith(it) }).joinToString(" · ")
    Box {
        Row(Modifier.fillMaxWidth().animateContentSize().heightIn(min = 64.dp)
            .background(if (selected) Color(0xff20332e) else Color.Transparent, RoundedCornerShape(14.dp))
            .pointerInput(row.id) {
                var distance = 0f
                detectHorizontalDragGestures(
                    onDragStart = { distance = 0f },
                    onDragEnd = { if (kotlin.math.abs(distance) > 32.dp.toPx()) reveal = distance < 0 },
                ) { change, dx -> change.consume(); distance += dx }
            }, verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).combinedClickable(
                onClick = { if (reveal) reveal = false else onSelect(row.id) },
                onLongClickLabel = "Session options", onLongClick = { menu = true },
            ).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusDot(row.status)
                Column(Modifier.padding(start = 12.dp)) {
                    Text(if (pinned) "★ " + row.name else row.name, style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            TextButton(onClick = { actions.sessionActions().requestClose(row.id) },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics { contentDescription = "Close " + row.name }) {
                Text(if (reveal) "Close" else "×", color = if (reveal) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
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

@Composable
private fun ActionRow(actions: List<DrawerAction>) {
    if (actions.isEmpty()) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        actions.forEach { action ->
            OutlinedButton(
                onClick = action.onClick,
                modifier = Modifier.weight(1f).heightIn(min = MIN_TARGET_DP.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
            ) {
                Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * The Alpine state as one row with one action. It sits above the sessions because an unfinished
 * install is why the list is short, and leaving the drawer must not be the only way to see it.
 */
@Composable
private fun Notice(notice: DrawerNotice) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
    ) {
        Column(Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusDot(RowStatus.Installing)
                Text(
                    notice.text,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = notice.onAction, modifier = Modifier.heightIn(min = MIN_TARGET_DP.dp)) {
                Text(notice.actionLabel)
            }
        }
    }
}

@Composable
private fun DrawerHeading(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.fillMaxWidth(),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
