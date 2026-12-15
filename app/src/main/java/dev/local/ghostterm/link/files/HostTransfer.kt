package dev.local.ghostterm.link

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.*
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.*

/**
 * File transfer lifecycle for one paired host.
 *
 * ```
 *   Idle <--[discard / send done / export done]---------+
 *    |                                                  |
 *    +--[refresh(src)]--> Preparing --> Offered ----+   |
 *    +--[refresh()]-----> Checking ---> Offered     |   |
 *                             |            |        |   |
 *                             |       [transfer()]  |   |
 *                             v            v        |   |
 *                          Paused <----> Copying    |   |
 *                             ^   [pause / fail]    |   |
 *                             |            |        |   |
 *                             |     [receive ok]    |   |
 *                             |            v        |   |
 *                             |        Verified     |   |
 *                             |            |        |   |
 *                             |     [refresh(dest)] |   |
 *                             |            v        |   |
 *                             |        Exporting ---+---+
 *
 *   [any Working error] --> Failed(message, interrupted(prior))
 * ```
 */
internal sealed class TransferState(val message: String, val file: FileOffer? = null) {
    sealed class Working(message: String, file: FileOffer? = null) : TransferState(message, file) {
        open fun interrupted(prior: Resting): Resting = prior
    }
    data object Checking : Working("Checking host…")
    data object Preparing : Working("Preparing file…")
    data object Exporting : Working("Saving on phone…")
    data object Discarding : Working("Discarding…")
    data class Copying(val item: FileOffer, val bytes: Long = 0) :
        Working(if (item.sending) "Sending…" else "Receiving…", item) {
        override fun interrupted(prior: Resting): Resting = Paused(item)
    }

    sealed class Resting(message: String, file: FileOffer? = null) : TransferState(message, file)
    class Idle(message: String = "No incoming file. Send up to 256 MiB.") : Resting(message)
    class Offered(item: FileOffer) : Resting(if (item.sending) "Send to the host inbox?" else "Receive this file?", item)
    class Paused(item: FileOffer) : Resting("Paused. Resume when ready.", item)
    class Verified(item: FileOffer) : Resting("Verified. Choose where to save.", item) {
        init { require(!item.sending) }
    }
    class Failed(message: String, val retry: Resting) : TransferState(message, retry.file)

    fun available(): Resting? = when (this) {
        is Resting -> this
        is Failed -> retry
        is Working -> null
    }

    fun start(): Copying? = when (val current = available()) {
        is Offered, is Paused -> Copying(checkNotNull(current.file))
        else -> null
    }
}

/** Serialize changes to one host's partial file, independent of the picker and dialog. */
internal class HostTransfer(
    private val scope: CoroutineScope, app: Application, access: LinkAccess, host: Host,
) {
    private val files = LinkFiles(access, host, java.io.File(app.noBackupFilesDir, "ghost-link"))
    private val resolver = app.contentResolver
    private var job: Job? = null
    var state by mutableStateOf<TransferState>(TransferState.Idle())
        private set

    private fun runTask(next: TransferState.Working, task: suspend () -> TransferState.Resting): Boolean {
        val prior = state.available() ?: return false
        state = next
        job = scope.launch {
            try {
                state = withContext(terminalIo) { task() }
            } catch (cancelled: CancellationException) {
                state = next.interrupted(prior)
                throw cancelled
            } catch (error: Exception) {
                val detail = error.message.orEmpty()
                val message = when {
                    "unknown variant" in detail -> "Update ghostd to use Files."
                    "256 MiB" in detail -> "Choose a file up to 256 MiB."
                    "Partial file" in detail -> "File differs. Discard the partial copy and try again."
                    "Destination exists" in detail -> "That name is taken. Rename the source."
                    "full" in detail || "space" in detail -> "Free space on the receiving device."
                    else -> "Interrupted. Check the host and retry."
                }
                state = TransferState.Failed(message, next.interrupted(prior))
            } finally {
                job = null
            }
        }
        return true
    }

    fun refresh(source: Uri?, destination: Uri?): Boolean {
        val next = when {
            destination != null -> TransferState.Exporting
            source != null -> TransferState.Preparing
            else -> TransferState.Checking
        }
        return runTask(next) {
            val pending = files.pending()
            when {
                destination != null && pending != null && files.ready(pending) -> {
                    files.export(resolver, destination)
                    TransferState.Idle("Saved on phone.")
                }
                pending != null && files.ready(pending) -> TransferState.Verified(pending)
                pending != null -> TransferState.Paused(pending)
                source != null -> TransferState.Offered(files.prepare(resolver, source))
                else -> files.offered()?.let { TransferState.Offered(it) } ?: TransferState.Idle()
            }
        }
    }

    fun pause() { if (state is TransferState.Copying) job?.cancel() }
    fun cancel() { job?.cancel() }
    suspend fun stop() { job?.cancelAndJoin() }

    fun transfer() {
        val next = state.start() ?: return
        runTask(next) {
            val file = next.item
            files.transfer(file) { bytes ->
                scope.launch {
                    val current = state
                    if (current is TransferState.Copying && current.item == file) {
                        state = current.copy(bytes = bytes)
                    }
                }
            }
            if (file.sending) TransferState.Idle("Saved in host inbox.") else TransferState.Verified(file)
        }
    }

    fun discard() {
        val file = state.available()?.file ?: return
        runTask(TransferState.Discarding) {
            files.discard(file)
            TransferState.Idle("Choose a file to send.")
        }
    }
}
