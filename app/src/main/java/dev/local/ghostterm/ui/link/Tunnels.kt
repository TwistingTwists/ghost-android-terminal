package dev.local.ghostterm.ui.link

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.local.ghostterm.link.PreviewController
import dev.local.ghostterm.link.PreviewMachine
import dev.local.ghostterm.link.PreviewRequest
import dev.local.ghostterm.link.browserUrl
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import kotlinx.coroutines.CancellationException

@Composable
internal fun PreviewDialog(
    controller: PreviewController, access: LinkAccess, window: WorkspaceWindow,
    start: (String) -> Unit,
    retry: (PreviewMachine<Uri>) -> Unit,
) {
    val draft = controller.current ?: return
    val entries = controller.tunnels
    var expanded by rememberSaveable(draft.host.id, draft.port, draft.path) { mutableStateOf(draft.port.isNotEmpty()) }
    val scroll = rememberScrollState()
    Dialog(
        onDismissRequest = controller::hide,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        Surface(
            modifier = Modifier.padding(12.dp).widthIn(max = 520.dp).fillMaxWidth().imePadding(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Tunnels", style = MaterialTheme.typography.headlineSmall)
                        if (entries.isNotEmpty()) {
                            Text("${entries.count { it.url != null }} active", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary)
                        }
                    }
                    TextButton(onClick = controller::hide) { Text("Done") }
                }
                Column(
                    Modifier.verticalScroll(scroll).padding(vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (expanded || entries.isEmpty()) {
                        NewTunnel(draft, access.biometric) { port ->
                            start(port)
                            expanded = false
                        }
                    } else {
                        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("+  Add on ${draft.host.label}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    entries.forEach { entry ->
                        key(entry) {
                            TunnelCard(entry, window, access.biometric, stop = { controller.stop(entry) }, retry = { retry(entry) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NewTunnel(request: PreviewRequest, biometric: Boolean, start: (String) -> Unit) {
    var port by rememberSaveable(request.host.id, request.port) { mutableStateOf(request.port) }
    val valid = port.toIntOrNull() in 1..65535
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(request.host.label, style = MaterialTheme.typography.titleMedium)
        Text("Run this on the host and keep it running.", color = muted, style = MaterialTheme.typography.bodyMedium)
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = MaterialTheme.shapes.small) {
            SelectionContainer {
                Text("ghost tunnel ${if (valid) port else "PORT"}", Modifier.fillMaxWidth().padding(12.dp),
                    fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
            }
        }
        OutlinedTextField(
            value = port, onValueChange = { port = it.filter { c -> c in '0'..'9' }.take(5) },
            modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Host port") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (valid) start(port) }),
        )
        Text("Only open trusted HTTP services. Ghost picks a free phone port unless you set --local on the host.",
            color = muted, style = MaterialTheme.typography.bodySmall)
        if (biometric) Text("Use split screen. Biometric lock stops all tunnels when Ghost leaves the screen.",
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
        Button(enabled = valid, onClick = { start(port) }, modifier = Modifier.fillMaxWidth()) { Text("Start tunnel") }
    }
}

@Composable
private fun TunnelCard(entry: PreviewMachine<Uri>, window: WorkspaceWindow, biometric: Boolean, stop: () -> Unit, retry: () -> Unit) {
    val request = entry.request
    val url = entry.browserUrl()
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerHigh)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(request.host.label, Modifier.weight(1f), style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                when {
                    url != null -> Text("● Active", style = type.labelMedium, color = colors.tertiary)
                    entry.running -> Text("Connecting…", style = type.labelMedium, color = colors.primary)
                    else -> Text("Stopped", style = type.labelMedium, color = colors.error)
                }
            }
            Text(request.host.id.take(12), style = type.labelSmall, fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Port("Host port", request.port, Modifier.weight(1f))
                Text("→", color = colors.primary, style = type.titleLarge)
                Port("Phone port", url?.port?.toString() ?: "—", Modifier.weight(1f))
            }
            entry.until?.let { Text("Expires at $it", style = type.bodySmall, color = colors.onSurfaceVariant) }
            entry.failure?.let { Text(it, style = type.bodyMedium, color = colors.error) }
            if (url != null) BrowserActions(entry, window, url, biometric, stop)
            else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!entry.running) FilledTonalButton(onClick = retry) { Text("Retry") }
                TextButton(onClick = stop) { Text(if (entry.running) "Cancel" else "Remove") }
            }
        }
    }
}

@Composable
private fun Port(label: String, port: String, modifier: Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(port, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun BrowserActions(entry: PreviewMachine<Uri>, window: WorkspaceWindow, url: Uri, biometric: Boolean, stop: () -> Unit) {
    var reveal by remember(entry) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    HorizontalDivider(color = colors.outlineVariant)
    TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "Hide login" else "Show browser login") }
    if (reveal) {
        Text("Username   ghost\nPassword   ${entry.code}", fontFamily = FontFamily.Monospace)
        TextButton(onClick = { entry.code?.let { window.copy("Tunnel password", it, true) } }) {
            Text("Copy password")
        }
        Text("Don’t save this password.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
    if (biometric) Text("Keep Ghost visible in split screen and paste the URL into your browser. Biometric lock stops tunnels when Ghost leaves the screen.",
        color = colors.primary, style = MaterialTheme.typography.bodySmall)
    entry.browserError?.let { Text(it, color = colors.error) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!biometric) Button(onClick = {
            try {
                window.openInBrowser(url)
                entry.clearBrowserError()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                entry.reportBrowserError("No browser available")
            }
        }) { Text("Open") }
        TextButton(onClick = { window.copy("Tunnel address", url.toString(), true) }) { Text("Copy URL") }
        TextButton(onClick = stop) { Text("Stop", color = colors.error) }
    }
}
