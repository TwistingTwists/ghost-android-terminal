package dev.local.ghostterm.link

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemoteSwitcher(
    hosts: List<Host>, remotes: List<Remote>, current: Remote,
    select: (Host, Remote) -> Unit, create: (Host) -> Unit, detach: () -> Unit, dismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Ghost Link", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = detach) { Text("Detach") }
            }
            hosts.sortedBy { it.id != current.host }.forEach { host ->
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(host.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { create(host) }) { Text("+ New") }
                }
                remotes.filter { it.host == host.id }.forEach { shell ->
                    ListItem(
                        headlineContent = { Text(shell.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingContent = {
                            if (shell.id == current.id) Text("Attached", color = MaterialTheme.colorScheme.primary)
                            else Text("Attach")
                        },
                        modifier = Modifier.clickable { select(host, shell) },
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
internal fun RenameRemote(remote: Remote, dismiss: () -> Unit, save: (Remote) -> Unit) {
    var name by remember { mutableStateOf(remote.label) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Rename session") },
        text = { OutlinedTextField(name, { name = it.take(48) }, singleLine = true, label = { Text("Name") }) },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { save(remote.copy(label = name.trim())) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}
