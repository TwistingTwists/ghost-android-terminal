package dev.local.ghostterm.ui.link

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.link.RemoteTerminal
import dev.local.ghostterm.link.transport.LinkEvent
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.ui.workspace.WorkspaceWindow

@Composable
internal fun RecordingDialog(window: WorkspaceWindow, session: RemoteTerminal?, dismiss: () -> Unit) {
    val recorder = CurrentAccess.current.recorder
    val battery = androidx.compose.ui.platform.LocalContext.current.getSystemService(android.os.BatteryManager::class.java)
    fun sampleCharge() {
        recorder.battery(battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER), battery.isCharging)
    }
    // Read a snapshot only on open or a user action. A packet must never recompose the terminal.
    fun snapshot() = recorder.recording to recorder.report()
    var state by remember(recorder) { mutableStateOf(snapshot()) }
    val (recording, report) = state
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (recording) "Recording connection" else "Connection recorder") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Saves the latest 256 events in memory across shells until you leave or lock Ghost Link.")
                Text("Includes network type, path, packet counts, delays, transfers, device charge and retries. Excludes keys, terminal text, names and addresses.")
                if (report.isNotEmpty()) {
                    Row {
                        TextButton(onClick = {
                            state = snapshot()
                            window.copy("Ghost Link diagnostics", state.second, true)
                        }) { Text("Copy report") }
                        TextButton(onClick = {
                            recorder.clear()
                            state = snapshot()
                        }) { Text(if (recording) "Stop & clear" else "Clear") }
                    }
                    Text(report, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            when {
                recording -> TextButton(onClick = {
                    sampleCharge()
                    recorder.stop()
                    state = snapshot()
                }) { Text("Stop recording") }
                report.isEmpty() -> TextButton(onClick = {
                    recorder.start()
                    sampleCharge()
                    session?.let {
                        if (it.observe().value == LinkStatus.Live) recorder.event(LinkEvent.Live)
                        recorder.path(it.observeMetrics().value)
                        if (it.observeSlow().value) recorder.event(LinkEvent.HeartbeatLate)
                    }
                    dismiss()
                }) { Text("Start recording") }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Close") } },
    )
}
