package dev.local.ghostterm.core.input

import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

class OpenImage(val stream: InputStream, val extension: String)

/**
 * The grant lasts from admission through cleanup, even for a request waiting in the queue.
 * Android can cancel an in-flight open. Once open, closing the stream wakes a blocked reader.
 */
class ImageSource(
    private val open: () -> OpenImage,
    private val release: () -> Unit = {},
    private val cancelOpen: () -> Unit = {},
) {
    private val reading = AtomicReference<InputStream?>()

    internal suspend fun place(io: CoroutineDispatcher, store: ImageStore, copied: (Long) -> Unit): ImagePath =
        coroutineScope {
            val worker = async(io) {
                try {
                    val image = runInterruptible { open().also { reading.set(it.stream) } }
                    ensureActive()
                    store.store(image, copied)
                } finally {
                    closeStream()
                }
            }
            try {
                worker.await()
            } catch (cancelled: CancellationException) {
                // A regular withContext(io) waits for the blocking call before its finally can run.
                withContext(NonCancellable + io) {
                    try {
                        cancelOpen()
                    } finally {
                        closeStream()
                    }
                }
                throw cancelled
            }
        }

    private fun closeStream() {
        reading.getAndSet(null)?.close()
    }

    internal fun releaseGrant() = release()
}
