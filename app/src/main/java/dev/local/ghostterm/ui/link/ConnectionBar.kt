package dev.local.ghostterm.ui.link

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.link.PathWarning
import dev.local.ghostterm.link.RemoteTerminal
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.SelectedPath

@Composable
internal fun ConnectionBar(session: RemoteTerminal, debug: Boolean, attempts: Int, recovery: Long) {
    if (!debug) return
    val status by key(session) { session.observe().collectAsStateWithLifecycle() }
    val slow by key(session) { session.observeSlow().collectAsStateWithLifecycle() }
    val pathWarning by key(session) { session.observePathWarning().collectAsStateWithLifecycle() }
    val label = when {
        status != LinkStatus.Live -> status.message
        slow -> "Delayed reply"
        pathWarning == PathWarning.Stalled -> "Recovering path"
        pathWarning == PathWarning.SlowReply -> "Slow reply"
        else -> "Live"
    }
    val stats by key(session) { session.observeMetrics().collectAsStateWithLifecycle() }
    var expanded by remember { mutableStateOf(false) }
    val latency = stats.ms?.let { "$it ms" } ?: "…"
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 12.dp, vertical = 7.dp)) {
            Text("● $label   ·   ${stats.route.label}   ·   $latency    ↑ ${size(stats.sent)}    ↓ ${size(stats.received)}",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            if (expanded) {
                Text("Paths   ·   ${stats.direct} direct   ·   ${stats.relays} relay   ·   ${stats.switches} switches",
                    style = MaterialTheme.typography.bodySmall)
                if (stats.route == SelectedPath.Relay) Text(
                    if (stats.direct == 0) "No direct path open. Iroh is using a relay."
                    else "Iroh selected the relay while a direct path is also open.",
                    style = MaterialTheme.typography.bodySmall)
                Text(stats.sync + if (stats.gap) " · History gap" else "", style = MaterialTheme.typography.bodySmall)
                Text("Local ${stats.local ?: "—"}   ·   Host sample ${stats.server ?: "—"}", style = MaterialTheme.typography.bodySmall)
                Text("Retries $attempts   ·   Recovery ${if (recovery > 0) "$recovery ms" else "—"}",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun size(bytes: Long) = if (bytes < 1024) "$bytes B" else "${bytes / 1024} KiB"
