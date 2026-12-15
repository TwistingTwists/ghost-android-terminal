package dev.local.ghostterm.core.input

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** UI-thread admission and submission, with one FIFO shared by pastes and terminal edits. */
class PasteController(
    parent: CoroutineScope,
    private val io: CoroutineDispatcher,
    val capabilities: PasteCapabilities,
    private val images: ImageStore?,
    private val capture: () -> PasteTarget?,
) : AutoCloseable {
    init {
        require(!capabilities.images || images != null) { "Image paste requires an image store." }
    }

    private val lifetime = Job(parent.coroutineContext.job)
    private val scope = CoroutineScope(parent.coroutineContext + lifetime)
    private var generation = 0L

    /** Finish admitted image copies but invalidate all input queued by the departing view. */
    fun detach() { generation++ }

    private val queue = Mutex()
    private val status = PasteStatusMachine()

    fun observe() = status.observe()
    fun dismiss(notice: PasteNotice) = status.dismiss(notice)

    /** True means admitted, including requests waiting behind another paste. */
    fun paste(read: () -> PasteContent): Boolean = pasteWithReceipt({}, read)

    fun pasteWithReceipt(sent: () -> Unit, read: () -> PasteContent): Boolean {
        if (!lifetime.isActive) return false
        try {
            val captured = checkNotNull(capture()) { "Terminal input unavailable." }
            val admitted = generation
            val target = PasteTarget { admitted == generation && captured.submit(it) }
            when (val content = read()) {
                is PasteContent.Text -> {
                    if (queue.isLocked && content.value.any { it == '\n' || it == '\r' }) {
                        blockedEnter()
                        return false
                    }
                    enqueue { submit(target, content.value, image = false) }
                }
                is PasteContent.Image -> {
                    check(capabilities.images) { "This session supports text paste only." }
                    val source = content.acquire()
                    enqueue(source) {
                        status.progress(PasteState.Preparing)
                        val path = source.place(io, checkNotNull(images), object : ImageProgress {
                            override fun invoke(bytes: Long) = status.progress(PasteState.Copying(bytes))
                            override fun uploading(bytes: Long) = status.progress(PasteState.Uploading(bytes))
                            override fun waitingForHost() = status.progress(PasteState.WaitingForHost)
                        })
                        currentCoroutineContext().ensureActive()
                        status.progress(PasteState.Submitting)
                        submit(target, path.value, image = true).also { if (it == PasteState.PathSent) sent() }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            enqueue { PasteState.Failed(error.message ?: "Cannot read clipboard.") }
            return false
        }
        return true
    }

    private fun submit(target: PasteTarget, text: String, image: Boolean): PasteState.Finished? =
        if (target.submit(text)) {
            if (image) PasteState.PathSent else null
        } else {
            if (image) PasteState.SavedOnly else PasteState.Failed("Terminal input unavailable.")
        }

    internal fun pending() = queue.isLocked
    internal fun interrupt() {
        // Cancel queued edits before releasing the operation holding the lock.
        lifetime.children.toList().asReversed().forEach { it.cancel() }
    }
    internal fun blockedEnter() = status.notify(PasteState.EnterBlocked)
    internal fun defer(write: () -> Boolean) {
        val admitted = generation
        enqueue {
            if (admitted != generation || write()) null else PasteState.Failed("Terminal input unavailable.")
        }
    }

    private fun enqueue(source: ImageSource? = null, operation: suspend () -> PasteState.Finished?) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                queue.withLock {
                    ensureActive()
                    try {
                        operation()?.let(status::finish)
                    } catch (error: Exception) {
                        if (!isActive || error is CancellationException) {
                            status.finish(PasteState.Cancelled)
                            ensureActive()
                            throw error
                        }
                        status.failed(error)
                    }
                }
            } finally {
                source?.releaseGrant()
            }
        }
    }

    override fun close() = lifetime.cancel()
}
