package dev.local.ghostterm.ui.link

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import java.util.UUID

@Composable
internal fun NewShellDialog(host: Host, count: Int, dismiss: () -> Unit, start: (Remote) -> Unit) {
    var name by remember(host.id) { mutableStateOf("Shell ${count + 1}") }
    var privateHistory by remember(host.id) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text("New remote shell") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(host.label, style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(name, { name = it.take(48) }, singleLine = true, label = { Text("Session name") })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(privateHistory, onCheckedChange = { privateHistory = it })
                    Text("Private · don’t save history")
                }
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = {
            start(Remote(UUID.randomUUID().toString(), name.trim(), host.id, privateHistory))
        }) { Text("Start shell") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}
