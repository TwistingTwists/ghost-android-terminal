package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.GuestPorts
import dev.local.ghostterm.runtime.PhoneStorage
import dev.local.ghostterm.ui.components.DistroRow
import dev.local.ghostterm.ui.components.RowStatus
import dev.local.ghostterm.ui.components.SectionLabel
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.components.progressLabel
import dev.local.ghostterm.ui.components.stageDetail
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass

@Composable
internal fun DistrosScreen(state: WorkspaceState, actions: Workspace) {
    Column(
        Modifier.fillMaxSize()
            .edgeToEdgeScroll(sides = WindowInsetsSides.Bottom)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionLabel("Installed")
        Environment.entries.filter { it != Environment.Android }.forEach { environment ->
            DistroSection(environment, state.distro(environment), actions)
        }
        PhoneStorageControls(
            storage = state.storage,
            onToggle = actions::mountPhone,
            onGrant = actions::grantPhoneStorage,
        )
    }
}

/**
 * One guest: its row, then the actions that only make sense once it is ready. Both guests offer
 * the same three, with the SSH label naming the port so 2222 and 2223 cannot be confused.
 */
@Composable
private fun DistroSection(environment: Environment, state: DistroState, actions: Workspace) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DistroCard(environment, state, actions)
        when {
            state.isReady -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                WorkspaceGlassAction(
                    label = if (environment == Environment.Alpine) {
                        "Connect via SSH"
                    } else {
                        "SSH on ${GuestPorts.ssh(environment)}"
                    },
                    onClick = { actions.openSsh(environment) },
                    modifier = Modifier.fillMaxWidth(),
                )
                WorkspaceGlassAction(
                    label = "Run setup again",
                    onClick = { actions.setup(environment, rerun = true) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            state.hasUnconfiguredShell -> WorkspaceGlassAction(
                label = "Open existing ${environment.label} shell",
                onClick = { actions.open(environment) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun DistroCard(environment: Environment, state: DistroState, actions: Workspace? = null) {
    val name = environment.label
    val alpine = environment == Environment.Alpine
    val setup = actions?.let { { it.setup(environment) } }
    when {
        state.isReady -> DistroRow(
            name = name,
            status = RowStatus.Ready,
            detail = "",
            actionLabel = if (alpine) "New shell" else "Open shell",
            onAction = actions?.let { { it.open(environment) } },
        )
        state is DistroState.Installing -> DistroProgress(
            environment, state.stage, state.bytes, state.total, actions,
        )
        state is DistroState.SettingUp -> DistroProgress(
            environment, state.stage, 0L, null, actions,
        )
        state is DistroState.Failed -> DistroRow(
            name = name,
            status = RowStatus.Failed,
            detail = state.message,
            actionLabel = if (state.installed) "Retry setup" else "Retry",
            onAction = setup,
        )
        state == DistroState.NeedsSetup -> DistroRow(
            name = name,
            status = RowStatus.Off,
            detail = "Shell tools are not set up",
            actionLabel = "Set up $name",
            onAction = setup,
        )
        else -> DistroRow(
            name = name,
            status = RowStatus.Off,
            detail = if (alpine) "Set up to use Alpine" else "",
            actionLabel = if (alpine) "Set up Alpine" else "Install",
            onAction = setup,
        )
    }
}

@Composable
private fun DistroProgress(environment: Environment, stage: String, bytes: Long, total: Long?, actions: Workspace?) {
    val bar = downloadBar(bytes, total)
    DistroRow(
        name = environment.label,
        status = RowStatus.Installing,
        detail = stageDetail(RowStatus.Installing, stage),
        progress = bar.progress,
        indeterminate = bar.indeterminate,
        footerLabel = bar.footerLabel,
        onCancel = actions?.let { { it.cancelSetup(environment) } },
    )
}

/**
 * The storage row: a switch, not a second screen. The whole 48 dp row toggles, the path says where
 * the files appear, and the permission prompt is a text action under the row while it is on and
 * still ungranted.
 */
@Composable
private fun PhoneStorageControls(storage: StorageAccess, onToggle: (Boolean) -> Unit, onGrant: () -> Unit) {
    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
    SectionLabel("Storage")
    val shape = MaterialTheme.shapes.large
    val role = if (storage == StorageAccess.Requesting) GlassRole.Raised else GlassRole.Panel
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = role, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().toggleable(value = storage.enabled, role = Role.Switch, onValueChange = onToggle)
                    .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "Mount phone storage",
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (storage == StorageAccess.Requesting) {
                            "Waiting for Android storage access…"
                        } else {
                            "${PhoneStorage.ALPINE_PATH} · new Alpine shells"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(checked = storage.enabled, onCheckedChange = null)
            }
            if (storage.needsGrant) {
                WorkspaceGlassAction(
                    label = "Grant storage access",
                    onClick = onGrant,
                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 4.dp),
                )
            }
        }
    }
}

/**
 * How a running download draws: the fraction and the footer label when the total is known, the
 * indeterminate bar when it is not. Keeping the three arguments in one place means an installing
 * row is one [DistroRow] call instead of an if/else that repeats every other argument.
 */
internal data class DownloadBar(val progress: Float?, val indeterminate: Boolean, val footerLabel: String?)

/**
 * [bytes] of [total]: a known total gives a fraction and a `progressLabel` footer (the stage then
 * stays alone on the detail line, so the amount and the percentage appear once); a null or zero
 * total gives the indeterminate bar, with Cancel still reachable in the footer.
 */
internal fun downloadBar(bytes: Long, total: Long?): DownloadBar {
    val known = total?.takeIf { it > 0L }
        ?: return DownloadBar(progress = null, indeterminate = true, footerLabel = null)
    return DownloadBar(
        progress = (bytes.toFloat() / known).coerceIn(0f, 1f),
        indeterminate = false,
        footerLabel = progressLabel(bytes, known),
    )
}

