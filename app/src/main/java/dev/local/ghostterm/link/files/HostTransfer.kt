package dev.local.ghostterm.link

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.local.ghostterm.async.NoticeId
import dev.local.ghostterm.async.NoticeQueue
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.async.coroutineNoticeScheduler
import dev.local.ghostterm.async.monotonicMillis
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.linkError
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Opaque document reference so [HostTransferIo] avoids Android [Uri] stubs in JVM tests. */
internal interface TransferTarget

private class AndroidTransferTarget(val uri: Uri) : TransferTarget

/** Narrow I/O port for one host's partial files and remote file operations. */
internal interface HostTransferIo {
    fun pending(): FileOffer?
    fun ready(offer: FileOffer): Boolean
    fun offered(): FileOffer?
    suspend fun prepare(source: TransferTarget): FileOffer
    suspend fun transfer(offer: FileOffer, onProgress: (Long) -> Unit)
    fun export(destination: TransferTarget)
    fun discard(offer: FileOffer)
    fun notifyDiscard(offer: FileOffer)
}

private class LinkHostTransferIo(
    private val files: LinkFiles,
    private val resolver: ContentResolver,
) : HostTransferIo {
    override fun pending(): FileOffer? = files.pending()
    override fun ready(offer: FileOffer): Boolean = files.ready(offer)
    override fun offered(): FileOffer? = files.offered()
    override suspend fun prepare(source: TransferTarget): FileOffer {
        require(source is AndroidTransferTarget) { "Expected AndroidTransferTarget" }
        return files.prepare(resolver, source.uri)
    }

    override suspend fun transfer(offer: FileOffer, onProgress: (Long) -> Unit) =
        files.transfer(offer, onProgress)

    override fun export(destination: TransferTarget) {
        require(destination is AndroidTransferTarget) { "Expected AndroidTransferTarget" }
        files.export(resolver, destination.uri)
    }

    override fun notifyDiscard(offer: FileOffer) = files.notifyDiscard(offer)
    override fun discard(offer: FileOffer) = files.discard(offer)
}

/**
 * Typed transient receipts owned by one [HostTransfer]'s private [NoticeQueue].
 *
 * - Check completions and check failures never emit a receipt.
 * - Receive success keeps [TransferState.Verified] with no duplicate transient receipt.
 * - Discard, pause, and cancellation never emit a success receipt.
 */
internal sealed interface TransferNotice {
    val fileName: String?

    data class Sent(override val fileName: String) : TransferNotice
    data class Exported(override val fileName: String) : TransferNotice
    data class Offered(val offer: FileOffer) : TransferNotice {
        override val fileName: String get() = offer.name
    }
    data class Failed(val message: String, val retry: TransferState.Resting) : TransferNotice {
        override val fileName: String? get() = retry.file?.name
    }
}

/**
 * File transfer lifecycle for one paired host.
 *
 * ```
 *   Idle <--[discard / send done / export done]---------+
 *    |                                                  |
 *    +--[refresh(src)]--> Preparing --> Offered ----+   |  (emits Offered notice)
 *    +--[checkOnOpen()]--> Checking --> Offered     |   |  (no notice)
 *                             |            |        |   |
 *                             |       [transfer()]  |   |
 *                             v            v        |   |
 *                          Paused <----> Copying    |   |  (send ok emits Sent once)
 *                             ^   [pause / fail]    |   |
 *                             |            |        |   |
 *                             |     [receive ok]    |   |
 *                             |            v        |   |
 *                             |        Verified     |   |  (no transient success notice)
 *                             |            |        |   |
 *                             |     [refresh(dest)] |   |
 *                             |            v        |   |
 *                             |        Exporting ---+---+  (export ok emits Exported)
 *
 *   [Checking error]        --> Failed(message, prior, fromCheck = true)   (no notice)
 *   [other Working error]   --> Failed(message, interrupted(prior), false) (emits Failed)
 *   [cancel / pause]        --> interrupted(prior)                         (no notice)
 *   [close / closeAndJoin]  --> notices.close(), then runner.close[AndJoin]() (terminal)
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
    data class Copying(
        val item: FileOffer,
        val bytes: Long = 0,
        val attemptId: Long = 0,
    ) : Working(if (item.sending) "Sending…" else "Receiving…", item) {
        /** Bounded progress in `0f..1f`, or `null` when [FileOffer.size] is zero. */
        val progress: Float?
            get() = if (item.size > 0L) {
                bytes.coerceIn(0L, item.size).toFloat() / item.size.toFloat()
            } else {
                null
            }

        override fun interrupted(prior: Resting): Resting = Paused(item)
    }

    sealed class Resting(message: String, file: FileOffer? = null) : TransferState(message, file)
    class Idle(message: String = "No incoming file. Send up to 256 MiB.") : Resting(message)
    class Offered(item: FileOffer) : Resting(if (item.sending) "Send to the host inbox?" else "Receive this file?", item)
    class Paused(item: FileOffer) : Resting("Paused. Resume when ready.", item)
    class Verified(item: FileOffer) : Resting("Verified. Choose where to save.", item) {
        init { require(!item.sending) }
    }
    class Failed(
        message: String,
        val retry: Resting,
        val fromCheck: Boolean = false,
    ) : TransferState(message, retry.file)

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

private sealed interface TransferOutcome {
    val nextState: TransferState.Resting

    data class Checked(override val nextState: TransferState.Resting) : TransferOutcome
    data class Prepared(val offer: FileOffer) : TransferOutcome {
        override val nextState: TransferState.Resting = TransferState.Offered(offer)
    }
    data class Sent(val offer: FileOffer) : TransferOutcome {
        override val nextState: TransferState.Resting = TransferState.Idle("Saved in host inbox.")
    }
    data class Received(val offer: FileOffer) : TransferOutcome {
        override val nextState: TransferState.Resting = TransferState.Verified(offer)
    }
    data class Exported(val offer: FileOffer) : TransferOutcome {
        override val nextState: TransferState.Resting = TransferState.Idle("Saved on phone.")
    }
    data class Discarded(val notified: Boolean) : TransferOutcome {
        override val nextState: TransferState.Resting = TransferState.Idle(
            if (notified) "Choose a file to send." else "Removed on phone. Couldn’t notify the host.",
        )
    }
}

/** Serialize changes to one host's partial file and own its private outcome receipt queue. */
internal class HostTransfer(
    scope: CoroutineScope,
    private val io: HostTransferIo,
    ioDispatcher: CoroutineDispatcher? = null,
    private val clock: () -> Long = ::monotonicMillis,
    scheduler: NoticeScheduler = coroutineNoticeScheduler(scope),
) : AutoCloseable {
    constructor(
        scope: CoroutineScope,
        app: Application,
        access: LinkAccess,
        host: Host,
    ) : this(
        scope = scope,
        io = LinkHostTransferIo(
            files = LinkFiles(access, host, File(app.noBackupFilesDir, "ghost-link")),
            resolver = app.contentResolver,
        ),
        ioDispatcher = access.io,
    )

    // Only the serialized worker touches this. A legacy host may keep listing the same offer.
    private var declined: FileOffer? = null
    private val stateLock = Any()
    private val nextAttemptId = AtomicLong(0L)
    private var activeAttemptId = 0L
    private var closed = false
    private val runner = SingleFlight(scope, ioDispatcher)
    private val notices = NoticeQueue<TransferNotice>(
        clock = clock,
        parentScope = scope,
        scheduler = scheduler,
    )

    var state by mutableStateOf<TransferState>(TransferState.Idle())
        private set

    val isClosed: Boolean get() = synchronized(stateLock) { closed }

    fun observeNotice(): StateFlow<NoticeReceipt<TransferNotice>?> = notices.observe()
    fun presentNotice(id: NoticeId, token: PresentationToken): Boolean = notices.present(id, token)
    fun hideNotice(token: PresentationToken) = notices.hide(token)
    fun dismissNotice(id: NoticeId) = notices.dismiss(id)

    private fun runTask(
        next: TransferState.Working,
        interrupted: (TransferState.Working, TransferState.Resting) -> TransferState.Resting = { work, prev ->
            work.interrupted(prev)
        },
        task: suspend SingleFlight.Attempt.(attemptId: Long) -> TransferOutcome,
    ): Boolean {
        val attemptId: Long
        val workingState: TransferState.Working
        val prior: TransferState.Resting
        synchronized(stateLock) {
            if (closed) return false
            prior = state.available() ?: return false
            attemptId = nextAttemptId.incrementAndGet()
            workingState = if (next is TransferState.Copying) {
                next.copy(attemptId = attemptId)
            } else {
                next
            }
        }
        return runner.launch(
            onStart = {
                synchronized(stateLock) {
                    if (!closed) {
                        activeAttemptId = attemptId
                        state = workingState
                    }
                }
                // Starting real work invalidates any receipt from the previous outcome.
                // An automatic check must keep an unrelated pending receipt (for example
                // a Sent confirmation handed off when Files opens).
                if (workingState !is TransferState.Checking) notices.clear()
            },
            onSuccess = { outcome ->
                val shouldPublish = synchronized(stateLock) {
                    if (closed || activeAttemptId != attemptId) {
                        false
                    } else {
                        activeAttemptId = 0L
                        state = outcome.nextState
                        true
                    }
                }
                if (shouldPublish) publishOutcome(outcome)
            },
            onCancel = {
                synchronized(stateLock) {
                    if (!closed && activeAttemptId == attemptId) {
                        activeAttemptId = 0L
                        state = interrupted(workingState, prior)
                    }
                }
            },
            onError = { error ->
                val isCheck = workingState === TransferState.Checking
                val retry = interrupted(workingState, prior)
                val message = formatTransferError(error)
                val shouldPublish = synchronized(stateLock) {
                    if (closed || activeAttemptId != attemptId) {
                        false
                    } else {
                        activeAttemptId = 0L
                        state = TransferState.Failed(message, retry, fromCheck = isCheck)
                        true
                    }
                }
                if (shouldPublish && !isCheck) {
                    replaceNotice(TransferNotice.Failed(message, retry))
                }
            },
            onFinish = {
                synchronized(stateLock) {
                    if (activeAttemptId == attemptId) activeAttemptId = 0L
                }
            },
        ) {
            io { task(attemptId) }
        }
    }

    private fun publishOutcome(outcome: TransferOutcome) {
        when (outcome) {
            is TransferOutcome.Checked -> Unit
            is TransferOutcome.Prepared -> replaceNotice(TransferNotice.Offered(outcome.offer))
            is TransferOutcome.Sent -> replaceNotice(TransferNotice.Sent(outcome.offer.name))
            is TransferOutcome.Received -> Unit
            is TransferOutcome.Exported -> replaceNotice(TransferNotice.Exported(outcome.offer.name))
            is TransferOutcome.Discarded -> notices.clear()
        }
    }

    /** Replace any stale or duplicate head so the latest state transition shows immediately. */
    private fun replaceNotice(notice: TransferNotice) {
        notices.clear()
        notices.post(notice, NOTICE_DURATION_MS)
    }

    /** Run an automatic check only when idle and open; never overwrites active or retryable state. */
    fun checkOnOpen(): Boolean {
        val canCheck = synchronized(stateLock) {
            !closed && state is TransferState.Idle && !runner.active
        }
        if (!canCheck) return false
        return refreshTarget(source = null, destination = null)
    }

    fun refresh(source: Uri?, destination: Uri?): Boolean = refreshTarget(
        source = source?.let(::AndroidTransferTarget),
        destination = destination?.let(::AndroidTransferTarget),
    )

    internal fun refreshTarget(source: TransferTarget?, destination: TransferTarget?): Boolean {
        val next = when {
            destination != null -> TransferState.Exporting
            source != null -> TransferState.Preparing
            else -> TransferState.Checking
        }
        return runTask(next) {
            val pending = io.pending()
            when {
                destination != null && pending != null && io.ready(pending) -> {
                    io.export(destination)
                    TransferOutcome.Exported(pending)
                }
                pending != null && io.ready(pending) -> TransferOutcome.Checked(TransferState.Verified(pending))
                pending != null -> TransferOutcome.Checked(TransferState.Paused(pending))
                source != null -> TransferOutcome.Prepared(io.prepare(source))
                else -> {
                    val incoming = io.offered()
                    if (incoming != declined) declined = null
                    val visible = incoming?.takeUnless { it == declined }
                    TransferOutcome.Checked(visible?.let { TransferState.Offered(it) } ?: TransferState.Idle())
                }
            }
        }
    }

    fun pause() {
        val attemptId = synchronized(stateLock) {
            if (closed) return
            val current = state as? TransferState.Copying ?: return
            current.attemptId
        }
        pauseAttempt(attemptId)
    }

    /** Cancel only if [expectedAttemptId] still identifies the active copy attempt. */
    fun pauseAttempt(expectedAttemptId: Long): Boolean {
        val match = synchronized(stateLock) {
            if (closed) return false
            val current = state as? TransferState.Copying ?: return false
            current.attemptId == expectedAttemptId && activeAttemptId == expectedAttemptId
        }
        if (!match) return false
        runner.cancel()
        return true
    }

    fun cancel() {
        if (isClosed) return
        runner.cancel()
    }

    suspend fun stop() { runner.stop() }

    /** Terminally close notice delivery first, then cancel in-flight work. Safe to repeat. */
    override fun close() {
        synchronized(stateLock) {
            closed = true
            activeAttemptId = 0L
        }
        notices.close()
        runner.close()
    }

    /** Terminally close notice delivery first, then cancel and join in-flight work. */
    suspend fun closeAndJoin() {
        synchronized(stateLock) {
            closed = true
            activeAttemptId = 0L
        }
        notices.close()
        runner.closeAndJoin()
    }

    fun transfer() {
        val next = synchronized(stateLock) {
            if (closed) return
            state.start() ?: return
        }
        runTask(next) { attemptId ->
            val file = next.item
            val progressLock = Any()
            val byteThreshold = maxOf(PROGRESS_MIN_BYTES, file.size / 100L)
            var lastCommittedBytes = -1L
            var lastCommittedAtMs = 0L
            io.transfer(file) { reported ->
                val safeBytes = reported.coerceAtLeast(0L)
                val shouldCommit = synchronized(progressLock) {
                    val now = clock()
                    val emit = shouldCommitProgress(
                        safeBytes = safeBytes,
                        totalBytes = file.size,
                        lastCommittedBytes = lastCommittedBytes,
                        lastCommittedAtMs = lastCommittedAtMs,
                        nowMs = now,
                        byteThreshold = byteThreshold,
                    )
                    if (emit) {
                        lastCommittedBytes = safeBytes
                        lastCommittedAtMs = now
                    }
                    emit
                }
                if (!shouldCommit) return@transfer
                commit {
                    synchronized(stateLock) {
                        if (!closed && activeAttemptId == attemptId) {
                            val current = state
                            if (current is TransferState.Copying && current.item == file) {
                                state = current.copy(bytes = safeBytes)
                            }
                        }
                    }
                }
            }
            if (file.sending) TransferOutcome.Sent(file) else TransferOutcome.Received(file)
        }
    }

    fun discard() {
        val file = synchronized(stateLock) {
            if (closed) return
            state.available()?.file ?: return
        }
        val localDiscarded = AtomicBoolean(false)
        runTask(
            TransferState.Discarding,
            interrupted = { work, prev ->
                if (localDiscarded.get()) TransferState.Idle("Removed on phone.") else work.interrupted(prev)
            },
        ) {
            io.discard(file)
            localDiscarded.set(true)
            if (!file.sending) declined = file
            val notified = try {
                io.notifyDiscard(file)
                if (declined == file) declined = null
                true
            } catch (_: java.io.IOException) {
                false
            }
            TransferOutcome.Discarded(notified)
        }
    }

    private fun formatTransferError(error: Exception): String {
        return when (error.linkError()) {
            LinkError.Unsupported -> "Update ghostd to use Files."
            LinkError.TooLarge -> "Choose a file up to 256 MiB."
            LinkError.PartialMismatch -> "File differs. Discard the partial copy and try again."
            LinkError.DestinationExists -> "That name is taken. Rename the source."
            LinkError.Full -> "Free space on the receiving device."
            else -> "Interrupted. Check the host and retry."
        }
    }

    private fun shouldCommitProgress(
        safeBytes: Long,
        totalBytes: Long,
        lastCommittedBytes: Long,
        lastCommittedAtMs: Long,
        nowMs: Long,
        byteThreshold: Long,
    ): Boolean {
        if (lastCommittedBytes < 0L) return true
        if (safeBytes <= lastCommittedBytes) return false
        if (totalBytes > 0L && safeBytes >= totalBytes) return true
        return (nowMs - lastCommittedAtMs) >= PROGRESS_INTERVAL_MS ||
            (safeBytes - lastCommittedBytes) >= byteThreshold
    }

    companion object {
        const val NOTICE_DURATION_MS = 6_000L
        internal const val PROGRESS_INTERVAL_MS = 50L
        internal const val PROGRESS_MIN_BYTES = 1024L * 1024L
    }
}
