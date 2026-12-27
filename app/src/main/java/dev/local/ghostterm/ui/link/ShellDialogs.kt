package dev.local.ghostterm.ui.link

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.SelectedInk
import dev.local.ghostterm.ui.theme.glass
import java.util.UUID

@Composable
internal fun NewShellDialog(host: Host, count: Int, dismiss: () -> Unit, start: (Remote) -> Unit) {
    var name by remember(host.id) { mutableStateOf("Shell ${count + 1}") }
    var privateHistory by remember(host.id) { mutableStateOf(false) }
    val dialogShape = MaterialTheme.shapes.extraLarge
    val cardShape = MaterialTheme.shapes.medium
    AlertDialog(onDismissRequest = dismiss,
        modifier = Modifier.glass(role = GlassRole.Panel, shape = dialogShape),
        shape = dialogShape,
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
        title = { Text("New remote shell") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Raised, shape = cardShape),
                    shape = cardShape,
                    color = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Text(
                        text = host.label,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
                OutlinedTextField(name, { name = it.take(48) }, singleLine = true, label = { Text("Session name") })
                val historyRole = if (privateHistory) GlassRole.Selected else GlassRole.Raised
                val historyContent = if (privateHistory) SelectedInk else MaterialTheme.colorScheme.onSurface
                Surface(
                    modifier = Modifier.fillMaxWidth().glass(role = historyRole, shape = cardShape),
                    shape = cardShape,
                    color = Color.Transparent,
                    contentColor = historyContent,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 2.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(privateHistory, onCheckedChange = { privateHistory = it })
                        Text("Private · don’t save history", color = historyContent)
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = {
            start(Remote(UUID.randomUUID().toString(), name.trim(), host.id, privateHistory))
        }) { Text("Start shell") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}
