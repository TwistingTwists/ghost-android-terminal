package dev.local.ghostterm.link

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.*

internal class FilePicker {
    var peer by mutableStateOf<String?>(null)
    var source by mutableStateOf<Uri?>(null)
    var destination by mutableStateOf<Uri?>(null)
    lateinit var open: () -> Unit
    lateinit var save: (String) -> Unit
}

internal val CurrentPicker = staticCompositionLocalOf<FilePicker> { error("Missing file picker") }

@Composable
internal fun rememberFilePicker(): FilePicker {
    val picker = remember { FilePicker() }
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
    val context = LocalContext.current
    val access = CurrentAccess.current
    val files = remember(host, access) { LinkFiles(access, host, java.io.File(context.noBackupFilesDir, "ghost-link")) }
    val scope = rememberCoroutineScope()
    var offer by remember { mutableStateOf<FileOffer?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("Checking host…") }
    var ready by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(false) }
    var bytes by remember { mutableLongStateOf(0L) }
    var transferring by remember { mutableStateOf(false) }
    fun runTask(transfer: Boolean = false, task: suspend () -> Unit) {
        if (job != null) return
        transferring = transfer
        job = scope.launch {
            try {
                withContext(terminalIo) { task() }
            } catch (cancelled: CancellationException) {
                message = "Paused. Resume when ready."
                throw cancelled
            } catch (error: Exception) {
                val detail = error.message.orEmpty()
                message = when {
                    "unknown variant" in detail -> "Update ghostd to use Files."
                    "256 MiB" in detail -> "Choose a file up to 256 MiB."
                    "Partial file" in detail -> "File differs. Discard the partial copy and try again."
                    "Destination exists" in detail -> "That name is taken. Rename the source."
                    "full" in detail || "space" in detail -> "Free space on the receiving device."
                    else -> "Interrupted. Check the host and retry."
                }
            } finally {
                transferring = false
                job = null
            }
        }
    }

    LaunchedEffect(picker.source, picker.destination) {
        val source = picker.source
        val destination = picker.destination
        picker.source = null
        picker.destination = null
        runTask {
            val pending = files.pending()
            when {
                destination != null && pending?.sending == false -> {
                    files.export(context.contentResolver, destination)
                    offer = null
                    ready = false
                    message = "Saved on phone."
                }
                source != null && pending == null -> {
                    message = "Preparing file…"
                    offer = files.prepare(context.contentResolver, source)
                    message = "Send to the host inbox?"
                }
                pending != null -> {
                    offer = pending
                    ready = files.ready(pending)
                    message = if (ready) "Verified. Choose where to save." else "Resume this transfer?"
                }
                else -> {
                    offer = files.offered()
                    enabled = true
                    message = if (offer == null) "No incoming file. Send up to 256 MiB." else "Receive this file?"
                }
            }
        }
    }

    val close = { picker.peer = null }
    AlertDialog(onDismissRequest = { if (job == null) close() },
        title = { Text("Files · ${host.label}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message)
                offer?.let {
                    Text("${it.name} · ${it.size} bytes")
                    if (it.sending) Text("Host inbox · files/<phone ID>/inbox")
                    if (transferring) {
                        LinearProgressIndicator(progress = { bytes.toFloat() / it.size.coerceAtLeast(1) })
                        Text("$bytes bytes")
                    }
                }
            }
        },
        confirmButton = {
            val file = offer
            when {
                transferring -> TextButton(onClick = { job?.cancel() }) { Text("Pause") }
                job != null -> CircularProgressIndicator()
                ready && file != null -> Button(onClick = { picker.save(file.name) }) { Text("Save as…") }
                file != null -> Button(onClick = {
                    runTask(transfer = true) {
                        bytes = 0
                        message = if (file.sending) "Sending…" else "Receiving…"
                        files.transfer(file) { bytes = it }
                        ready = !file.sending
                        if (file.sending) offer = null
                        message = if (file.sending) "Saved in host inbox." else "Verified. Choose where to save."
                    }
                }) { Text(if (file.sending) "Send" else "Receive") }
                enabled -> Button(onClick = { picker.open() }) { Text("Choose file") }
            }
        },
        dismissButton = {
            if (job == null) Row {
                offer?.let { file ->
                    TextButton(onClick = {
                        runTask {
                            files.discard(file)
                            ready = false
                            offer = null
                            enabled = true
                            message = "Choose a file to send."
                        }
                    }) { Text(if (file.sending || ready) "Discard" else "Decline") }
                }
                TextButton(onClick = close) { Text("Close") }
            }
        })
}
