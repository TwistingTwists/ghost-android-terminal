package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.local.ghostterm.ui.components.RowStatus
import dev.local.ghostterm.ui.components.SectionLabel
import dev.local.ghostterm.ui.components.StatusDot
import dev.local.ghostterm.ui.components.edgeToEdgeScroll

@Composable
internal fun AboutScreen(state: WorkspaceState, actions: Workspace, version: String) {
    Column(
        Modifier.fillMaxSize()
            .edgeToEdgeScroll(sides = WindowInsetsSides.Bottom)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppSummaryCard(
            version = version,
            developerMode = state.developerMode,
            onTap = actions::tapDeveloperUnlock,
        )
        if (state.developerMode.enabled) {
            SectionLabel("Developer mode")
            DeveloperModeCard(onDisable = actions::disableDeveloperMode)
        }
        SectionLabel("Licenses")
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Text(
                "Licensed under Apache-2.0. Includes JetBrains Mono, Noto Sans Symbols 2, Ghostty, and PRoot.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun AppSummaryCard(version: String, developerMode: DeveloperMode, onTap: () -> Unit) {
    Surface(
        onClick = onTap,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "Ghost Terminal",
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 18.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "Version ${version.ifBlank { "dev" }}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "Native Android terminal with Ghostty VT, Alpine, Ubuntu, and Ghost Link.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (developerMode) {
                is DeveloperMode.Locked -> if (developerMode.showProgress) {
                    Text(
                        developerModePrompt(developerMode.remaining),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                DeveloperMode.Enabled -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    StatusDot(RowStatus.Ready)
                    Text(
                        "Developer mode enabled",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun DeveloperModeCard(onDisable: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(
            Modifier.fillMaxWidth()
                .toggleable(value = true, role = Role.Switch, onValueChange = { if (!it) onDisable() })
                .heightIn(min = 48.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Developer mode",
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "Shows Control in the drawer for the loopback API",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = true, onCheckedChange = null)
        }
    }
}

internal fun developerModePrompt(remaining: Int): String =
    if (remaining == 1) "1 more tap to enable developer mode" else "$remaining more taps to enable developer mode"
