package dev.local.ghostterm.core.input

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface PasteState {
    data object Idle : PasteState
    sealed interface Active : PasteState
    sealed interface Finished : PasteState
    data object Preparing : Active
    data class Copying(val bytes: Long) : Active
    data class Uploading(val bytes: Long) : Active
    data object WaitingForHost : Active
    data object UploadUnconfirmed : Finished
    data object Submitting : Active
    data object PathSent : Finished
    data object SavedOnly : Finished
    data object PathUnconfirmed : Finished
    data class Failed(val reason: String) : Finished
    data object Cancelled : Finished
}

/**
 * One controller per visible attachment. The UI thread admits requests, captures the destination
 * and submits input. Only opening and placing the image run on the worker. A queued IME grant
 * belongs to its request even if the screen disappears before the request takes the lock.
 */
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
    private val queue = Mutex()
    private val current = MutableStateFlow<PasteState>(PasteState.Idle)
    private val states = current.asStateFlow()
    fun observe() = states

    /** True means admitted, including requests waiting behind another paste. */
    fun paste(read: () -> PasteContent): Boolean {
        if (!lifetime.isActive) return false
        try {
            val target = checkNotNull(capture()) { "Terminal input unavailable." }
            when (val content = read()) {
                is PasteContent.Text -> enqueue {
                    if (target.submit(content.value)) PasteState.Idle
                    else PasteState.Failed("Terminal input unavailable.")
                }
                is PasteContent.Image -> {
                    check(capabilities.images) { "This session supports text paste only." }
                    val source = content.acquire()
                    enqueue(source) {
                        current.value = PasteState.Preparing
                        val path = place(source)
                        currentCoroutineContext().ensureActive()
                        current.value = PasteState.Submitting
                        if (target.submit(path.value)) PasteState.PathSent else PasteState.SavedOnly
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

    private fun enqueue(source: ImageSource? = null, operation: suspend () -> PasteState) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                queue.withLock {
                    ensureActive()
                    current.value = try {
                        operation()
                    } catch (cancelled: CancellationException) {
                        current.value = PasteState.Cancelled
                        throw cancelled
                    } catch (rejected: ImageRejected) {
                        PasteState.Failed(rejected.message ?: "Image rejected.")
                    } catch (error: Exception) {
                        when (current.value) {
                            PasteState.Submitting -> PasteState.PathUnconfirmed
                            PasteState.WaitingForHost -> PasteState.UploadUnconfirmed
                            is PasteState.Uploading -> PasteState.Failed(error.message ?: "Image upload failed.")
                            PasteState.Preparing, is PasteState.Copying -> PasteState.Failed(error.message ?: "Image copy failed.")
                            else -> PasteState.Failed(error.message ?: "Paste unconfirmed.")
                        }
                    }
                }
            } finally {
                source?.release?.invoke()
            }
        }
    }

    private suspend fun place(source: ImageSource): ImagePath = withContext(io) {
        val image = source.open()
        image.stream.use {
            checkNotNull(images).store(image, object : ImageProgress {
                private fun update(next: PasteState.Active) {
                    ensureActive()
                    current.value = next
                }
                override fun invoke(bytes: Long) = update(PasteState.Copying(bytes))
                override fun uploading(bytes: Long) = update(PasteState.Uploading(bytes))
                override fun waitingForHost() = update(PasteState.WaitingForHost)
            })
        }
    }

    fun dismiss(status: PasteState.Finished) {
        current.compareAndSet(status, PasteState.Idle)
    }

    override fun close() = lifetime.cancel()
}
