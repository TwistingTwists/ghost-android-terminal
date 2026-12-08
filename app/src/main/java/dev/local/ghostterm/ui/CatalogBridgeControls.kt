package dev.local.ghostterm.ui

import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.bridge.CatalogBridgeService
import dev.local.ghostterm.bridge.CatalogBridgeService.State
import dev.local.ghostterm.bridge.CatalogBridgeService.Target

private const val PIG_SETUP = "pig mcp add android --exposure direct -- /usr/local/bin/ghost-android-mcp"

@Composable
internal fun CatalogBridgeControls(onSettings: () -> Unit, onStartStore: (Target) -> Unit, onCopy: (String) -> Unit) {
    val status by CatalogBridgeService.status.collectAsStateWithLifecycle()
    Text("Android bridge", style = MaterialTheme.typography.headlineSmall)
    when (status) {
        State.Off -> Button(onClick = onSettings) { Text("Open Accessibility settings") }
        State.Ready -> {
            Button(onClick = { CatalogBridgeService.startSession() }) { Text("Start demo catalog session") }
            Target.entries.filter { it.strategy != null }.forEach { target ->
                OutlinedButton(onClick = { onStartStore(target) }) { Text("Start ${target.label} search session") }
            }
        }
        is State.Active -> {
            val active = status as State.Active
            val label = if (active.target.strategy == null) "Demo catalog session active" else
                "${active.target.label} search session active. Open ${active.target.label}."
            Text(label, color = MaterialTheme.colorScheme.primary)
            OutlinedButton(onClick = CatalogBridgeService::stopSession) { Text("Stop bridge") }
        }
    }
    Text("In a new Alpine shell, install Python 3 with apk add python3 and run the PiG setup command.",
        style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(onClick = { onCopy(PIG_SETUP) }) { Text("Copy PiG setup command") }
}
