package dev.local.ghostterm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.bridge.CatalogBridgeService
import dev.local.ghostterm.bridge.CatalogBridgeService.State
import dev.local.ghostterm.bridge.CatalogBridgeService.Target

private const val PIG_SETUP = "pig mcp add android --exposure direct -- /usr/local/bin/ghost-android-mcp"

/**
 * The Android bridge as a section of the Control tab, not a page of its own. The three states are
 * the ones the service already has (Off / Ready / Active); what changes with them is the status
 * line and the one primary action: off teaches the Accessibility jump and nothing can start, ready
 * starts a session, active stops it.
 */
@Composable
internal fun CatalogBridgeControls(onSettings: () -> Unit, onStartStore: (Target) -> Unit, onCopy: (String) -> Unit) {
    val status by CatalogBridgeService.status.collectAsStateWithLifecycle()
    // One snapshot for the status line and the state branch, so the two cannot disagree.
    val state = status
    val shown = state.describe()
    Text("Android bridge", style = MaterialTheme.typography.headlineSmall)
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        StatusDot(shown.dot)
        Text(
            shown.line,
            style = MaterialTheme.typography.labelLarge,
            color = if (shown.dot == RowStatus.Active) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    when (state) {
        State.Off -> {
            Text(NOT_READING, style = MaterialTheme.typography.bodyMedium)
            BridgeAction("Open Accessibility settings", primary = true) { onSettings() }
            // Drawn, not offered: it is the next step once access is granted, and it stays
            // disabled so the settings jump is the only primary action while the bridge is off.
            BridgeAction("Start demo session", enabled = false) {}
        }
        State.Ready -> {
            Text("Accessibility is on. Start one session; it stays active until you stop it.",
                style = MaterialTheme.typography.bodyMedium)
            BridgeAction("Start demo catalog session", primary = true) { CatalogBridgeService.startSession() }
            Target.entries.filter { it.strategy != null }.forEach { target ->
                BridgeAction("Start ${target.label} search session") { onStartStore(target) }
            }
        }
        is State.Active -> {
            Text("The bridge is reading ${state.target.label}. Stop it when you are done.",
                style = MaterialTheme.typography.bodyMedium)
            BridgeAction("Stop bridge", primary = true, warm = true, onClick = CatalogBridgeService::stopSession)
        }
    }
    Text("In a new Alpine shell, install Python 3 with apk add python3 and run the PiG setup command.",
        style = MaterialTheme.typography.bodyMedium)
    BridgeAction("Copy PiG setup command") { onCopy(PIG_SETUP) }
}

private const val NOT_READING = "The bridge cannot read the screen until Accessibility access is on."

/** A bridge state as the section draws it: the dot, and the words next to it. */
private data class BridgeLine(val dot: RowStatus, val line: String)

/** One mapping from the service's three states to the app's one status vocabulary. */
private fun State.describe(): BridgeLine = when (this) {
    State.Off -> BridgeLine(RowStatus.Off, "Accessibility off")
    State.Ready -> BridgeLine(RowStatus.Ready, "Accessibility on")
    is State.Active -> BridgeLine(RowStatus.Active, "Session active · ${target.label}")
}

/**
 * A full-width bridge action: 48 dp, one line, ellipsized. [primary] is the filled mint button,
 * [warm] marks the one action that ends something, and [enabled] false leaves the button visible
 * but inert. One helper so every action in the section keeps the same geometry.
 */
@Composable
private fun BridgeAction(
    label: String,
    primary: Boolean = false,
    enabled: Boolean = true,
    warm: Boolean = false,
    onClick: () -> Unit,
) {
    val modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val content: @Composable () -> Unit = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    if (!primary) {
        OutlinedButton(onClick = onClick, modifier = modifier, enabled = enabled) { content() }
    } else {
        Button(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            colors = if (warm) quietPrimary() else ButtonDefaults.buttonColors(),
        ) { content() }
    }
}

/** The one button that ends something sits on the quieter primary container, not the mint fill. */
@Composable
private fun quietPrimary() = ButtonDefaults.buttonColors(
    containerColor = MaterialTheme.colorScheme.primaryContainer,
    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
)
