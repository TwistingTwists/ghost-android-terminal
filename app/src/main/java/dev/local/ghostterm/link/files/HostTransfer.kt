package dev.local.ghostterm.link

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.*
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.*

/** Serialize changes to one host's partial file, independent of the picker and dialog. */
internal class HostTransfer(
    private val scope: CoroutineScope, app: Application, access: LinkAccess, host: Host,
) {
    private val files = LinkFiles(access, host, java.io.File(app.noBackupFilesDir, "ghost-link"))
    private val resolver = app.contentResolver
    var offer by mutableStateOf<FileOffer?>(null)
        private set
    private var job by mutableStateOf<Job?>(null)
        private set
    var message by mutableStateOf("Checking host…")
        private set
    var ready by mutableStateOf(false)
        private set
    var enabled by mutableStateOf(false)
        private set
    var bytes by mutableLongStateOf(0L)
        private set
    var transferring by mutableStateOf(false)
        private set
    val busy get() = job != null

    private fun runTask(transfer: Boolean = false, task: suspend () -> Unit) {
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

    fun refresh(source: Uri?, destination: Uri?) {
        runTask {
            val pending = files.pending()
            when {
                destination != null && pending?.sending == false -> {
                    files.export(resolver, destination)
                    offer = null
                    ready = false
                    message = "Saved on phone."
                }
                source != null && pending == null -> {
                    message = "Preparing file…"
                    offer = files.prepare(resolver, source)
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


    fun pause() { job?.cancel() }
    suspend fun stop() { job?.cancelAndJoin() }

    fun transfer() {
        val file = offer ?: return
        runTask(transfer = true) {
            bytes = 0
            message = if (file.sending) "Sending…" else "Receiving…"
            files.transfer(file) { bytes = it }
            ready = !file.sending
            if (file.sending) offer = null
            message = if (file.sending) "Saved in host inbox." else "Verified. Choose where to save."
        }
    }

    fun discard() {
        val file = offer ?: return
        runTask {
            files.discard(file)
            ready = false
            offer = null
            enabled = true
            message = "Choose a file to send."
        }
    }
}
