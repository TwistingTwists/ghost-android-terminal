package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.ui.RowStatus
import dev.local.ghostterm.ui.SessionRow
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

private val DrawerWidth = 280.dp
private const val MIN_TARGET_DP = 48

/**
 * The drawer's content: the one place sessions are listed, shells are opened, and Distros and
 * Control are reached.
 *
 * It is content, not a sheet, so the same column serves as a modal sheet on a phone, a permanent
 * sidebar on a tablet, and the surface that carries `Exit fullscreen`. A group with no sessions is
 * dropped with its heading: an empty "Exited" heading over nothing reads as a list that failed to
 * load rather than as an absent one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SessionDrawer(
    running: List<DrawerSession>,
    exited: List<DrawerSession>,
    current: SessionId?,
    environments: List<DrawerAction>,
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
            .fillMaxHeight()
            .width(DrawerWidth)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Ghost Terminal",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (dismissible) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(MIN_TARGET_DP.dp).semantics {
                    contentDescription = "Close sessions"
                }) {
                    Text("✕", style = MaterialTheme.typography.titleMedium)
                }
            }
        }

        notice?.let { Notice(it) }

        Group("Running", running, current, onSelect)
        Group("Exited", exited, current, onSelect)

        if (environments.isNotEmpty()) {
            DrawerHeading("New shell", Modifier.padding(top = 10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                environments.forEach { action ->
                    OutlinedButton(
                        onClick = action.onClick,
                        modifier = Modifier.heightIn(min = MIN_TARGET_DP.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                    ) {
                        Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.surfaceVariant)
        ActionRow(modes)
        exit?.let { ActionRow(listOf(it)) }
    }
}

@Composable
private fun Group(
    heading: String,
    sessions: List<DrawerSession>,
    current: SessionId?,
    onSelect: (SessionId) -> Unit,
) {
    if (sessions.isEmpty()) return
    DrawerHeading(heading, Modifier.padding(top = 10.dp, bottom = 2.dp))
    sessions.forEach { session ->
        SessionRow(
            name = session.name,
            detail = session.detail,
            status = session.status,
            selected = session.id == current,
            onClick = { onSelect(session.id) },
            statusText = session.statusText,
        )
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
