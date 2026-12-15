package dev.local.ghostterm.link

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp

internal class FilePicker(private val selected: MutableState<String?>) {
    var peer by selected
    var source by mutableStateOf<Uri?>(null)
    var destination by mutableStateOf<Uri?>(null)
    lateinit var open: () -> Unit
    lateinit var save: (String) -> Unit
}

internal val CurrentPicker = staticCompositionLocalOf<FilePicker> { error("Missing file picker") }

@Composable
internal fun rememberFilePicker(): FilePicker {
    val peer = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val picker = remember { FilePicker(peer) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picker.source = it }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        picker.destination = it
    }
    SideEffect {
        picker.open = { open.launch(arrayOf("*/*")) }
        picker.save = { save.launch(it) }
    }
    return picker
}

@Composable
internal fun HostFiles(host: Host) {
    val picker = CurrentPicker.current
    TextButton(onClick = { picker.peer = host.id }) { Text("Files") }
    if (picker.peer != host.id) return
    val task = CurrentLinks.current.transfer(host)
    LaunchedEffect(task) {
        if (picker.source == null && picker.destination == null) task.refresh(null, null)
    }
    val resting = task.state !is TransferState.Working
    LaunchedEffect(task, resting, picker.source, picker.destination) {
        if ((picker.source != null || picker.destination != null) && resting &&
            task.refresh(picker.source, picker.destination)
        ) {
            picker.source = null
            picker.destination = null
        }
    }
    val state = task.state
    val offer = state.file
    val ready = state.available() is TransferState.Verified
    val close = { picker.peer = null }
    AlertDialog(onDismissRequest = close,
        title = { Text("Files · ${host.label}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.message)
                offer?.let {
                    Text("${it.name} · ${it.size} bytes")
                    if (it.sending) Text("Host inbox · files/<phone ID>/inbox")
                    if (state is TransferState.Copying) {
                        val bytes = state.bytes
                        LinearProgressIndicator(progress = { bytes.toFloat() / it.size.coerceAtLeast(1) })
                        Text("$bytes bytes")
                    }
                }
            }
        },
        confirmButton = {
            val file = offer
            when {
                state is TransferState.Copying -> TextButton(onClick = task::pause) { Text("Pause") }
                state is TransferState.Working -> CircularProgressIndicator()
                ready && file != null -> Button(onClick = { picker.save(file.name) }) { Text("Save as…") }
                file != null -> Button(onClick = task::transfer) { Text(if (file.sending) "Send" else "Receive") }
                state.available() is TransferState.Idle -> Button(onClick = { picker.open() }) { Text("Choose file") }
            }
        },
        dismissButton = {
            if (state is TransferState.Working) TextButton(onClick = close) { Text("Hide") } else Row {
                offer?.let { file ->
                    TextButton(onClick = task::discard) { Text(if (file.sending || ready) "Discard" else "Decline") }
                }
                TextButton(onClick = close) { Text("Close") }
            }
        })
}
