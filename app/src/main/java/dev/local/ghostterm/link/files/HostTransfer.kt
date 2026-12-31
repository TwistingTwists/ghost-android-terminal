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
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Opaque document reference so [HostTransferIo] avoids Android [Uri] stubs in JVM tests. */
internal interface TransferTarget

private class AndroidTransferTarget(val uri: Uri) : TransferTarget

/** Narrow I/O port for one host's partial files and remote file operations. */
internal interface HostTransferIo {
    fun pending(): FileOffer?
    fun ready(offer: FileOffer): Boolean
    fun offered(): FileOffer?
    fun offeredAll(): List<FileOffer> = listOfNotNull(offered())
    suspend fun prepare(source: TransferTarget): FileOffer
    suspend fun transfer(offer: FileOffer, onProgress: (Long) -> Unit)
    fun export(destination: TransferTarget)
    fun exportToDownloads(offer: FileOffer): AutoSaveResult = AutoSaveResult.ManualSaveRequired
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
    override fun offeredAll(): List<FileOffer> = files.offeredAll()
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

    override fun exportToDownloads(offer: FileOffer): AutoSaveResult =
        files.exportToDownloads(resolver, offer)

    override fun notifyDiscard(offer: FileOffer) = files.notifyDiscard(offer)
    override fun discard(offer: FileOffer) = files.discard(offer)
}

/** 1-based position inside a sequential multi-file accept batch. */
internal data class BatchProgress(val index: Int, val total: Int) {
    init {
        require(total >= 1 && index in 1..total)
    }
}

/** One incoming file saved to device storage during this session. */
internal data class SavedTransfer(
    val name: String,
    val size: Long,
    val inDownloads: Boolean,
)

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
    data class Exported(
        override val fileName: String,
        val inDownloads: Boolean = false,
        val count: Int = 1,
    ) : TransferNotice
    data class Offered(val offer: FileOffer) : TransferNotice {
        override val fileName: String get() = offer.name
    }
    data class Failed(val message: String, val retry: TransferState.Resting) : TransferNotice {
        override val fileName: String? get() = retry.file?.name
    }
}

/**
 * Active transfer lifecycle for one paired host, orthogonal to its incoming offer queue
 * ([HostTransfer.incomingOffers]).
 *
 * ```
 *   Idle <--[discard / send done / export done]----------------------+
 *    |                                                               |
 *    +--[refresh(src)]----------> Preparing --> Offered(outgoing)    |  (emits Offered notice)
 *    +--[checkOnOpen()]---------> Checking  --> Idle | Paused | Verified
 *    +--[acceptIncoming(f)]-----> Copying(f) <-> Paused(f)           |  (send ok emits Sent once)
 *    +--[acceptSelected(sel)]---> Copying(f_k, k/N)                  |  (acceptAll delegates here)
 *                                      |         \                   |
 *                                [API < 29]    [API 29+]             |
 *                                      v           v                 |
 *                                  Verified(f)  Exporting(f, k/N) ---+  (export ok emits Exported & records savedFiles)
 *                                      |             |               |
 *                                [refresh(dst)]  [fail/cancel]       |
 *                                      +---> Exporting(f) -> Verified(f)
 *
 *   incomingOffers (orthogonal queue):
 *     onRemoteOffers(list) -> visible = list - suppressedOffers
 *     declineIncoming(f)   -> suppresses f immediately, notifies host asynchronously
 *     declineAllIncoming() -> suppresses queuedIncomingOffers immediately, notifies host asynchronously
 *
 *   [Checking error]        --> Failed(message, prior, fromCheck = true)     (no notice)
 *   [other Working error]   --> Failed(message, currentWork.interrupted, F)  (emits Failed)
 *   [cancel / pause]        --> currentWork.interrupted(prior)               (no notice)
 *   [close / closeAndJoin]  --> cancel/join declines, clear queue, close notices & runner (terminal)
 * ```
 */
internal sealed class TransferState(val message: String, val file: FileOffer? = null) {
    sealed class Working(message: String, file: FileOffer? = null) : TransferState(message, file) {
        open fun interrupted(prior: Resting): Resting = prior
    }
    data object Checking : Working("Checking host…")
    data object Preparing : Working("Preparing file…")
    data object Discarding : Working("Discarding…")
    data class Exporting(
        val item: FileOffer,
        val batch: BatchProgress? = null,
    ) : Working("Saving on phone…", item) {
        init { require(!item.sending) }
        override fun interrupted(prior: Resting): Resting = Verified(item)
    }
    data class Copying(
        val item: FileOffer,
        val bytes: Long = 0,
        val attemptId: Long = 0,
        val batch: BatchProgress? = null,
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
    class Offered(item: FileOffer) : Resting("Send to the host inbox?", item) {
        init { require(item.sending) }
    }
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
    data class Exported(
        val fileName: String,
        val inDownloads: Boolean = false,
        val count: Int = 1,
    ) : TransferOutcome {
        override val nextState: TransferState.Resting = TransferState.Idle(
            when {
                inDownloads && count > 1 -> "Saved $count files to Downloads/$DOWNLOADS_SUBDIR."
                inDownloads -> "Saved to Downloads/$DOWNLOADS_SUBDIR."
                else -> "Saved on phone."
            },
        )
    }
    data class Discarded(val notified: Boolean) : TransferOutcome {
        override val nextState: TransferState.Resting = TransferState.Idle(
            if (notified) "Choose a file to send." else "Removed on phone. Couldn’t notify the host.",
        )
    }
}

private sealed interface CheckHostResult {
    data class Pending(val offer: FileOffer, val ready: Boolean) : CheckHostResult
    data class Remote(val offers: List<FileOffer>) : CheckHostResult
}

private sealed interface ReceiveStep {
    data object ReadyToExport : ReceiveStep
    data class PreservedVerified(val existing: FileOffer) : ReceiveStep
    data class OfferChanged(val freshOffers: List<FileOffer>?, val genBefore: Long) : ReceiveStep
}

private const val MAX_SAVED_FILES = 20

/**
 * Main-thread-mutated remote incoming offer queue with offline suppression, generation guard,
 * and session-scoped saved export history.
 * Every mutation must occur on [HostTransfer]'s main scope under `stateLock`.
 */
private class IncomingOfferQueue {
    private var raw: List<FileOffer> = emptyList()
    private val suppressed = LinkedHashSet<FileOffer>()
    private var generation: Long = 0L
    private var localChecked = false
    private var visible by mutableStateOf<List<FileOffer>>(emptyList())
    private var saved by mutableStateOf<List<SavedTransfer>>(emptyList())

    fun current(): List<FileOffer> = visible
    fun savedFiles(): List<SavedTransfer> = saved
    fun hasOffers(): Boolean = visible.isNotEmpty()
    fun containsVisible(offer: FileOffer): Boolean = offer in visible
    fun snapshot(): List<FileOffer> = visible.toList()
    fun currentGeneration(): Long = generation
    fun isSuppressed(offer: FileOffer): Boolean = offer in suppressed
    fun needsLocalCheck(): Boolean = !localChecked
    fun markLocalChecked() { localChecked = true }

    fun recordSaved(name: String, size: Long, inDownloads: Boolean) {
        val entry = SavedTransfer(name = name, size = size, inDownloads = inDownloads)
        saved = (listOf(entry) + saved).take(MAX_SAVED_FILES)
    }

    fun queuedExcluding(activeIncoming: FileOffer?): List<FileOffer> {
        val current = visible
        return if (activeIncoming == null) current else current.filterNot { it == activeIncoming }
    }

    fun countWithActive(activeIncoming: FileOffer?): Int {
        val current = visible
        return if (activeIncoming == null || activeIncoming in current) current.size else current.size + 1
    }

    fun replaceFromPush(offers: List<FileOffer>) {
        generation += 1L
        applyRemote(offers)
    }

    fun replaceIfCurrent(expectedGen: Long, offers: List<FileOffer>) {
        if (generation == expectedGen) applyRemote(offers)
    }

    fun applyOfferChanged(offer: FileOffer, step: ReceiveStep.OfferChanged) {
        localChecked = true
        if (step.freshOffers != null) {
            replaceIfCurrent(step.genBefore, step.freshOffers)
        } else if (generation == step.genBefore) {
            raw = raw.filterNot { it == offer }
            publish()
        }
    }

    fun suppressAndHide(offer: FileOffer) {
        suppressed.add(offer)
        raw = raw.filterNot { it == offer }
        publish()
    }

    fun suppressPendingDecline(offer: FileOffer): Boolean {
        if (offer !in raw && offer !in visible) return false
        suppressed.add(offer)
        publish()
        return true
    }

    fun confirmNotified(offer: FileOffer) {
        raw = raw.filterNot { it == offer }
        suppressed.remove(offer)
        publish()
    }

    fun clear() {
        raw = emptyList()
        suppressed.clear()
        visible = emptyList()
        saved = emptyList()
    }

    private fun applyRemote(offers: List<FileOffer>) {
        val sanitized = offers.filterNot { it.sending }.distinct()
        suppressed.retainAll(sanitized.toSet())
        raw = sanitized
        publish()
    }

    private fun publish() {
        visible = if (suppressed.isEmpty()) raw else raw.filterNot { it in suppressed }
    }
}

/** Serialize changes to one host's partial file, incoming offer queue, and outcome receipt queue. */
internal class HostTransfer(
    scope: CoroutineScope,
    private val io: HostTransferIo,
    private val ioDispatcher: CoroutineDispatcher? = null,
    private val clock: () -> Long = ::monotonicMillis,
    scheduler: NoticeScheduler = coroutineNoticeScheduler(scope),
) : AutoCloseable {
    constructor(
        scope: CoroutineScope,
        app: Application,
        access: LinkAccess,
        host: () -> Host,
    ) : this(
        scope = scope,
        io = LinkHostTransferIo(
            files = LinkFiles(access, host, File(app.noBackupFilesDir, "ghost-link")),
            resolver = app.contentResolver,
        ),
        ioDispatcher = access.io,
    )

    private val stateLock = Any()
    private val incomingQueue = IncomingOfferQueue()
    private val nextAttemptId = AtomicLong(0L)
    private var activeAttemptId = 0L
    private var closed = false
    private val runner = SingleFlight(scope, ioDispatcher)
    private val declineScope = CoroutineScope(
        SupervisorJob(scope.coroutineContext[Job]) + scope.coroutineContext.minusKey(Job),
    )
    private val notices = NoticeQueue<TransferNotice>(
        clock = clock,
        parentScope = scope,
        scheduler = scheduler,
    )

    var state by mutableStateOf<TransferState>(TransferState.Idle())
        private set

    val savedFiles: List<SavedTransfer>
        get() = incomingQueue.savedFiles()

    val incomingOffers: List<FileOffer>
        get() = incomingQueue.current()

    val queuedIncomingOffers: List<FileOffer>
        get() = incomingQueue.queuedExcluding(state.file?.takeIf { !it.sending })

    val incomingCount: Int
        get() = incomingQueue.countWithActive(state.file?.takeIf { !it.sending })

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
                if (shouldPublish) publishTransferOutcome(notices, outcome)
            },
            onCancel = {
                synchronized(stateLock) {
                    if (!closed && activeAttemptId == attemptId) {
                        val currentWork = (state as? TransferState.Working) ?: workingState
                        activeAttemptId = 0L
                        state = interrupted(currentWork, prior)
                    }
                }
            },
            onError = { error ->
                val message = formatTransferError(error)
                var failedNotice: TransferNotice.Failed? = null
                synchronized(stateLock) {
                    if (!closed && activeAttemptId == attemptId) {
                        val currentWork = (state as? TransferState.Working) ?: workingState
                        val isCheck = currentWork === TransferState.Checking
                        val retry = interrupted(currentWork, prior)
                        activeAttemptId = 0L
                        state = TransferState.Failed(message, retry, fromCheck = isCheck)
                        if (!isCheck) failedNotice = TransferNotice.Failed(message, retry)
                    }
                }
                failedNotice?.let { replaceTransferNotice(notices, it) }
            },
            onFinish = {
                synchronized(stateLock) {
                    if (activeAttemptId == attemptId) activeAttemptId = 0L
                }
            },
        ) {
            task(attemptId)
        }
    }

    /** Run an automatic check only when idle and open; skips network check if offers are already queued. */
    fun checkOnOpen(): Boolean {
        val localOnly = synchronized(stateLock) {
            if (closed || state !is TransferState.Idle || runner.active) return false
            if (incomingQueue.hasOffers()) {
                if (!incomingQueue.needsLocalCheck()) return false
                true
            } else {
                false
            }
        }
        if (!localOnly) return refreshTarget(source = null, destination = null)
        return runTask(TransferState.Checking) {
            val pendingInfo = io {
                val pending = io.pending()
                pending?.let { it to io.ready(it) }
            }
            synchronized(stateLock) { incomingQueue.markLocalChecked() }
            TransferOutcome.Checked(
                when {
                    pendingInfo != null && pendingInfo.second -> TransferState.Verified(pendingInfo.first)
                    pendingInfo != null -> TransferState.Paused(pendingInfo.first)
                    else -> TransferState.Idle()
                },
            )
        }
    }

    fun refresh(source: Uri?, destination: Uri?): Boolean = refreshTarget(
        source = source?.let(::AndroidTransferTarget),
        destination = destination?.let(::AndroidTransferTarget),
    )

    internal fun refreshTarget(source: TransferTarget?, destination: TransferTarget?): Boolean {
        val next = when {
            destination != null -> {
                val target = synchronized(stateLock) {
                    state.available()?.file?.takeIf { !it.sending }
                } ?: return false
                TransferState.Exporting(target)
            }
            source != null -> TransferState.Preparing
            else -> TransferState.Checking
        }
        val exported = AtomicBoolean(false)
        return runTask(
            next = next,
            interrupted = { work, prev ->
                if (exported.get()) TransferState.Idle("Saved on phone.") else work.interrupted(prev)
            },
        ) {
            when {
                destination != null -> {
                    val outcome = io { runManualExportOnIo(io, destination, exported) }
                    synchronized(stateLock) { incomingQueue.markLocalChecked() }
                    if (outcome is TransferOutcome.Exported) {
                        val exportedOffer = synchronized(stateLock) { state.file }
                        synchronized(stateLock) {
                            if (!closed) {
                                incomingQueue.recordSaved(
                                    name = outcome.fileName,
                                    size = exportedOffer?.size ?: 0L,
                                    inDownloads = outcome.inDownloads,
                                )
                            }
                        }
                        if (exportedOffer != null) {
                            completeExportNotification(
                                io,
                                exportedOffer,
                                onSuppress = { synchronized(stateLock) { if (!closed) incomingQueue.suppressAndHide(it) } },
                                onConfirmed = { synchronized(stateLock) { if (!closed) incomingQueue.confirmNotified(it) } },
                            )
                        }
                    }
                    outcome
                }
                source != null -> {
                    val outcome = io { runPrepareOnIo(io, source) }
                    synchronized(stateLock) { incomingQueue.markLocalChecked() }
                    outcome
                }
                else -> {
                    val genBefore = synchronized(stateLock) { incomingQueue.currentGeneration() }
                    val result = io { runHostCheckOnIo(io) }
                    synchronized(stateLock) {
                        incomingQueue.markLocalChecked()
                        if (!closed && result is CheckHostResult.Remote) {
                            incomingQueue.replaceIfCurrent(genBefore, result.offers)
                        }
                    }
                    TransferOutcome.Checked(
                        when (result) {
                            is CheckHostResult.Pending -> if (result.ready) {
                                TransferState.Verified(result.offer)
                            } else {
                                TransferState.Paused(result.offer)
                            }
                            is CheckHostResult.Remote -> TransferState.Idle()
                        },
                    )
                }
            }
        }
    }

    /**
     * Applies an asynchronous multi-offer update from [OfferWatcher] on the main scope.
     * Updates [incomingOffers] orthogonally without clobbering active transfers or outgoing offers.
     */
    fun onRemoteOffers(offers: List<FileOffer>) {
        synchronized(stateLock) {
            if (closed) return
            incomingQueue.replaceFromPush(offers)
            val current = state
            if (incomingQueue.hasOffers() && current is TransferState.Failed && current.fromCheck) {
                state = TransferState.Idle()
            }
        }
    }

    /**
     * One-tap receive and auto-save one incoming [offer] into `Downloads/Ghost Terminal` (API 29+),
     * falling back to [TransferState.Verified] for manual SAF export on API 26–28 or export error.
     */
    fun acceptIncoming(offer: FileOffer): Boolean {
        if (offer.sending) return false
        val alreadyVerified = synchronized(stateLock) {
            if (closed) return false
            val current = state.available() ?: return false
            when (current) {
                is TransferState.Offered -> return false
                is TransferState.Paused -> if (current.file?.sending == true) return false
                is TransferState.Verified -> if (current.file != offer) return false
                is TransferState.Idle -> Unit
            }
            if (!incomingQueue.containsVisible(offer) && current.file != offer) return false
            current is TransferState.Verified
        }
        val verifiedFile = AtomicReference<FileOffer?>(if (alreadyVerified) offer else null)
        val exportedFile = AtomicReference<FileOffer?>(null)
        return runTask(
            next = if (alreadyVerified) TransferState.Exporting(offer) else TransferState.Copying(offer),
            interrupted = { work, prev ->
                rollbackIncomingWork(work, prev, exportedFile.get(), verifiedFile.get())
            },
        ) { attemptId ->
            if (!alreadyVerified) {
                val genBefore = synchronized(stateLock) { incomingQueue.currentGeneration() }
                val step = io {
                    receiveOfferOnIo(io, clock, offer, genBefore, verifiedFile) { bytes ->
                        commitCopyBytes(attemptId, offer, bytes)
                    }
                }
                when (step) {
                    is ReceiveStep.PreservedVerified -> {
                        synchronized(stateLock) { incomingQueue.markLocalChecked() }
                        return@runTask TransferOutcome.Checked(TransferState.Verified(step.existing))
                    }
                    is ReceiveStep.OfferChanged -> {
                        synchronized(stateLock) { if (!closed) incomingQueue.applyOfferChanged(offer, step) }
                        return@runTask TransferOutcome.Checked(TransferState.Idle("Offer changed."))
                    }
                    ReceiveStep.ReadyToExport -> {
                        verifiedFile.set(offer)
                        synchronized(stateLock) {
                            incomingQueue.markLocalChecked()
                            if (!closed && activeAttemptId == attemptId) {
                                state = TransferState.Exporting(offer)
                            }
                        }
                    }
                }
            }
            when (val result = io { io.exportToDownloads(offer) }) {
                AutoSaveResult.ManualSaveRequired -> TransferOutcome.Received(offer)
                is AutoSaveResult.Saved -> {
                    exportedFile.set(offer)
                    synchronized(stateLock) {
                        if (!closed) incomingQueue.recordSaved(result.fileName, offer.size, inDownloads = true)
                    }
                    completeExportNotification(
                        io,
                        offer,
                        onSuppress = { synchronized(stateLock) { if (!closed) incomingQueue.suppressAndHide(it) } },
                        onConfirmed = { synchronized(stateLock) { if (!closed) incomingQueue.confirmNotified(it) } },
                    )
                    TransferOutcome.Exported(result.fileName, inDownloads = true, count = 1)
                }
            }
        }
    }

    /**
     * Sequentially receives and auto-saves the currently visible incoming offers (snapshotted at
     * invocation so offers arriving mid-batch are never downloaded without consent).
     */
    fun acceptAllIncoming(): Boolean = acceptSelectedIncoming(incomingOffers)

    /**
     * Sequentially receives and auto-saves [selected] incoming offers currently visible in
     * [incomingOffers] (preserving queue order, deduplicated, snapshotted at invocation).
     */
    fun acceptSelectedIncoming(selected: List<FileOffer>): Boolean {
        val targets = synchronized(stateLock) {
            if (closed) return false
            val current = state.available() ?: return false
            val allowed = when (current) {
                is TransferState.Idle -> true
                is TransferState.Paused -> current.file?.let { !it.sending && incomingQueue.containsVisible(it) } == true
                is TransferState.Offered,
                is TransferState.Verified,
                -> false
            }
            if (!allowed) return false
            val selectedSet = selected.filterNot { it.sending }.toSet()
            if (selectedSet.isEmpty()) return false
            val snapshot = incomingQueue.snapshot().filter { it in selectedSet }
            if (snapshot.isEmpty()) return false
            snapshot
        }
        val firstBatch = if (targets.size > 1) BatchProgress(1, targets.size) else null
        val verifiedFile = AtomicReference<FileOffer?>(null)
        val exportedFile = AtomicReference<FileOffer?>(null)
        return runTask(
            next = TransferState.Copying(targets.first(), batch = firstBatch),
            interrupted = { work, prev ->
                rollbackIncomingWork(work, prev, exportedFile.get(), verifiedFile.get())
            },
        ) { attemptId ->
            var savedCount = 0
            var lastSavedName: String? = null
            var availableFresh: Set<FileOffer>? = null
            val total = targets.size
            for ((index, offer) in targets.withIndex()) {
                if (availableFresh != null && offer !in availableFresh) continue
                if (synchronized(stateLock) { incomingQueue.isSuppressed(offer) }) continue
                val batch = if (total > 1) BatchProgress(index + 1, total) else null
                synchronized(stateLock) {
                    if (!closed && activeAttemptId == attemptId) {
                        state = TransferState.Copying(offer, bytes = 0L, attemptId = attemptId, batch = batch)
                    }
                }
                val genBefore = synchronized(stateLock) { incomingQueue.currentGeneration() }
                val step = io {
                    receiveOfferOnIo(io, clock, offer, genBefore, verifiedFile) { bytes ->
                        commitCopyBytes(attemptId, offer, bytes)
                    }
                }
                when (step) {
                    is ReceiveStep.PreservedVerified -> {
                        synchronized(stateLock) { incomingQueue.markLocalChecked() }
                        return@runTask TransferOutcome.Checked(TransferState.Verified(step.existing))
                    }
                    is ReceiveStep.OfferChanged -> {
                        synchronized(stateLock) { if (!closed) incomingQueue.applyOfferChanged(offer, step) }
                        step.freshOffers?.let { availableFresh = it.toSet() }
                        continue
                    }
                    ReceiveStep.ReadyToExport -> {
                        verifiedFile.set(offer)
                        synchronized(stateLock) {
                            incomingQueue.markLocalChecked()
                            if (!closed && activeAttemptId == attemptId) {
                                state = TransferState.Exporting(offer, batch = batch)
                            }
                        }
                    }
                }
                when (val result = io { io.exportToDownloads(offer) }) {
                    AutoSaveResult.ManualSaveRequired -> return@runTask TransferOutcome.Received(offer)
                    is AutoSaveResult.Saved -> {
                        exportedFile.set(offer)
                        synchronized(stateLock) {
                            if (!closed) incomingQueue.recordSaved(result.fileName, offer.size, inDownloads = true)
                        }
                        completeExportNotification(
                            io,
                            offer,
                            onSuppress = { synchronized(stateLock) { if (!closed) incomingQueue.suppressAndHide(it) } },
                            onConfirmed = { synchronized(stateLock) { if (!closed) incomingQueue.confirmNotified(it) } },
                        )
                        savedCount += 1
                        lastSavedName = result.fileName
                    }
                }
            }
            if (savedCount > 0) {
                TransferOutcome.Exported(checkNotNull(lastSavedName), inDownloads = true, count = savedCount)
            } else {
                TransferOutcome.Checked(TransferState.Idle("Offer changed."))
            }
        }
    }

    /**
     * Declines one incoming [offer]. Delegates to [discard] when [offer] is the active paused or
     * verified transfer; otherwise suppresses it from [incomingOffers] immediately and notifies
     * the host asynchronously without disturbing another active transfer.
     */
    fun declineIncoming(offer: FileOffer): Boolean {
        if (offer.sending) return false
        val delegateToDiscard = synchronized(stateLock) {
            if (closed) return false
            val current = state
            if (current is TransferState.Working && current.file == offer) return false
            if (current.available()?.file == offer) {
                true
            } else {
                if (!incomingQueue.suppressPendingDecline(offer)) return false
                false
            }
        }
        if (delegateToDiscard) {
            discard()
            return true
        }
        launchDeclineNotification(declineScope, ioDispatcher, io, offer) {
            synchronized(stateLock) { if (!closed) incomingQueue.confirmNotified(offer) }
        }
        return true
    }

    /**
     * Declines all currently queued incoming offers (excluding any active incoming slot) by
     * suppressing them immediately on Main and notifying the host asynchronously per offer.
     */
    fun declineAllIncoming(): Boolean {
        val targets = synchronized(stateLock) {
            if (closed) return false
            val activeIncoming = state.file?.takeIf { !it.sending }
            val snapshot = incomingQueue.queuedExcluding(activeIncoming)
            if (snapshot.isEmpty()) return false
            snapshot.filter { incomingQueue.suppressPendingDecline(it) }
        }
        if (targets.isEmpty()) return false
        for (offer in targets) {
            launchDeclineNotification(declineScope, ioDispatcher, io, offer) {
                synchronized(stateLock) { if (!closed) incomingQueue.confirmNotified(offer) }
            }
        }
        return true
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

    /** Terminally close declines, queue, notice delivery, and in-flight work. Safe to repeat. */
    override fun close() {
        synchronized(stateLock) {
            closed = true
            activeAttemptId = 0L
            incomingQueue.clear()
        }
        declineScope.cancel()
        notices.close()
        runner.close()
    }

    /** Terminally close and join pending declines and in-flight work. */
    suspend fun closeAndJoin() {
        synchronized(stateLock) {
            closed = true
            activeAttemptId = 0L
            incomingQueue.clear()
        }
        declineScope.coroutineContext[Job]?.cancelAndJoin()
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
            io {
                copyWithProgress(io, clock, file) { bytes -> commitCopyBytes(attemptId, file, bytes) }
                if (file.sending) TransferOutcome.Sent(file) else TransferOutcome.Received(file)
            }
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
            io {
                io.discard(file)
                localDiscarded.set(true)
            }
            if (!file.sending) {
                synchronized(stateLock) { if (!closed) incomingQueue.suppressAndHide(file) }
            }
            val notified = io { bestEffortNotifyDiscard(io, file) }
            if (notified && !file.sending) {
                synchronized(stateLock) { if (!closed) incomingQueue.confirmNotified(file) }
            }
            TransferOutcome.Discarded(notified)
        }
    }

    private fun SingleFlight.Attempt.commitCopyBytes(attemptId: Long, file: FileOffer, safeBytes: Long) {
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

    companion object {
        const val NOTICE_DURATION_MS = 6_000L
        internal const val PROGRESS_INTERVAL_MS = 50L
        internal const val PROGRESS_MIN_BYTES = 1024L * 1024L
    }
}

private fun launchDeclineNotification(
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher?,
    io: HostTransferIo,
    offer: FileOffer,
    onConfirmed: () -> Unit,
) {
    scope.launch {
        val notified = try {
            if (ioDispatcher != null) {
                withContext(ioDispatcher) { io.notifyDiscard(offer) }
            } else {
                io.notifyDiscard(offer)
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            false
        }
        if (notified) onConfirmed()
    }
}

private fun runManualExportOnIo(
    io: HostTransferIo,
    destination: TransferTarget,
    exported: AtomicBoolean,
): TransferOutcome {
    val pending = io.pending()
    if (pending != null && io.ready(pending)) {
        io.export(destination)
        exported.set(true)
        return TransferOutcome.Exported(pending.name, inDownloads = false)
    }
    return TransferOutcome.Checked(pending?.let { TransferState.Paused(it) } ?: TransferState.Idle())
}

private suspend fun runPrepareOnIo(io: HostTransferIo, source: TransferTarget): TransferOutcome {
    val pending = io.pending()
    return when {
        pending != null && io.ready(pending) -> TransferOutcome.Checked(TransferState.Verified(pending))
        pending != null -> TransferOutcome.Checked(TransferState.Paused(pending))
        else -> TransferOutcome.Prepared(io.prepare(source))
    }
}

private fun runHostCheckOnIo(io: HostTransferIo): CheckHostResult {
    val pending = io.pending()
    return if (pending != null) {
        CheckHostResult.Pending(pending, io.ready(pending))
    } else {
        CheckHostResult.Remote(io.offeredAll())
    }
}

private suspend fun receiveOfferOnIo(
    io: HostTransferIo,
    clock: () -> Long,
    file: FileOffer,
    genBefore: Long,
    verifiedFile: AtomicReference<FileOffer?>,
    onCommitBytes: (Long) -> Unit,
): ReceiveStep {
    val pending = io.pending()
    if (pending != null) {
        when {
            pending == file && io.ready(file) -> {
                verifiedFile.set(file)
                return ReceiveStep.ReadyToExport
            }
            pending != file && io.ready(pending) -> return ReceiveStep.PreservedVerified(pending)
            pending != file -> io.discard(pending)
        }
    }
    return try {
        copyWithProgress(io, clock, file, onCommitBytes)
        ReceiveStep.ReadyToExport
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (error.linkError() != LinkError.OfferChanged) throw error
        ReceiveStep.OfferChanged(bestEffortDiscardAndFetch(io, file), genBefore)
    }
}

private suspend fun SingleFlight.Attempt.completeExportNotification(
    io: HostTransferIo,
    offer: FileOffer,
    onSuppress: (FileOffer) -> Unit,
    onConfirmed: (FileOffer) -> Unit,
) {
    onSuppress(offer)
    val notified = io { bestEffortNotifyDiscard(io, offer) }
    if (notified) onConfirmed(offer)
}

private fun rollbackIncomingWork(
    work: TransferState.Working,
    prior: TransferState.Resting,
    exportedFile: FileOffer?,
    verifiedFile: FileOffer?,
): TransferState.Resting {
    val active = work.file
    return when {
        active != null && exportedFile == active -> TransferState.Idle("Saved to Downloads/$DOWNLOADS_SUBDIR.")
        active != null && verifiedFile == active -> TransferState.Verified(active)
        else -> work.interrupted(prior)
    }
}

private fun publishTransferOutcome(notices: NoticeQueue<TransferNotice>, outcome: TransferOutcome) {
    when (outcome) {
        is TransferOutcome.Checked -> Unit
        is TransferOutcome.Prepared -> replaceTransferNotice(notices, TransferNotice.Offered(outcome.offer))
        is TransferOutcome.Sent -> replaceTransferNotice(notices, TransferNotice.Sent(outcome.offer.name))
        is TransferOutcome.Received -> Unit
        is TransferOutcome.Exported -> replaceTransferNotice(
            notices,
            TransferNotice.Exported(outcome.fileName, outcome.inDownloads, outcome.count),
        )
        is TransferOutcome.Discarded -> notices.clear()
    }
}

private fun replaceTransferNotice(notices: NoticeQueue<TransferNotice>, notice: TransferNotice) {
    notices.clear()
    notices.post(notice, HostTransfer.NOTICE_DURATION_MS)
}

private fun bestEffortNotifyDiscard(io: HostTransferIo, offer: FileOffer): Boolean = try {
    io.notifyDiscard(offer)
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: IOException) {
    false
}

private fun bestEffortDiscardAndFetch(io: HostTransferIo, offer: FileOffer): List<FileOffer>? {
    try {
        io.discard(offer)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Best-effort cleanup of stale partial copy before refreshing offer list.
    }
    return try {
        io.offeredAll()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        null
    }
}

private suspend fun copyWithProgress(
    io: HostTransferIo,
    clock: () -> Long,
    file: FileOffer,
    onCommitBytes: (Long) -> Unit,
) {
    val progressLock = Any()
    val byteThreshold = maxOf(HostTransfer.PROGRESS_MIN_BYTES, file.size / 100L)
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
        if (shouldCommit) onCommitBytes(safeBytes)
    }
}

private fun formatTransferError(error: Exception): String = when (error.linkError()) {
    LinkError.Unsupported -> "Update ghostd to use Files."
    LinkError.TooLarge -> "Choose a file up to 256 MiB."
    LinkError.PartialMismatch -> "File differs. Discard the partial copy and try again."
    LinkError.DestinationExists -> "That name is taken. Rename the source."
    LinkError.Full -> "Free space on the receiving device."
    LinkError.OfferChanged -> "Offer changed on the host."
    else -> "Interrupted. Check the host and retry."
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
    return (nowMs - lastCommittedAtMs) >= HostTransfer.PROGRESS_INTERVAL_MS ||
        (safeBytes - lastCommittedBytes) >= byteThreshold
}
