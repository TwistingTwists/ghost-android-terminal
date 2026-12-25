package dev.local.ghostterm.io

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/**
 * One data stream and a separate cancellation signal per invocation. The worker borrows both
 * descriptors only until it returns. The caller owns the wire format, including end markers.
 *
 * Acquire data -> acquire cancellation -> exchange -> release both
 * Each acquisition has its own rollback. Aborting an exchange shuts down both local ends
 * before waiting for blocking I/O to return. The worker alone closes the remote ends.
 */
internal class TransferChannel<T>(
    private val openPair: () -> SocketPair = ::SocketPair,
    private val worker: (dataFd: Int, cancelFd: Int) -> T,
) {
    suspend fun receive(read: (DataInputStream) -> Unit): T =
        exchange { pair ->
            DataInputStream(BufferedInputStream(pair.inputStream(), RECEIVE_BUFFER_BYTES)).use(read)
        }

    suspend fun send(write: suspend (DataOutputStream) -> Unit): T =
        exchange { pair -> DataOutputStream(pair.outputStream()).use { write(it) } }

    private suspend fun exchange(local: suspend (SocketPair) -> Unit): T = withContext(Dispatchers.IO) {
        openPair().use { data ->
            openPair().use { stop ->
                coroutineScope {
                    // A child Job runs its completion handler on cancellation even when both
                    // I/O threads are blocked. Never dispatch this wakeup to a busy I/O pool.
                    val owner = coroutineContext.job
                    val abort = Job(owner)
                    abort.invokeOnCompletion {
                        stop.shutdown()
                        data.shutdown()
                    }
                    try {
                        ensureActive()
                        val reply = async(nativeWorkers) {
                            checkNotNull(data.claimRemote()).use { stream ->
                                checkNotNull(stop.claimRemote()).use { signal ->
                                    try {
                                        worker(stream.fd, signal.fd)
                                    } catch (failure: IOException) {
                                        // JNI reports a closed cancellation socket as an I/O error.
                                        // Preserve cancellation before the child can fail its parent.
                                        owner.ensureActive()
                                        throw failure
                                    }
                                }
                            }
                        }
                        local(data)
                        reply.await()
                    } catch (failure: IOException) {
                        // A socket woken by cancellation can surface EPIPE instead.
                        ensureActive()
                        throw failure
                    } finally {
                        abort.cancel()
                    }
                }
            }
        }
    }
}

private const val RECEIVE_BUFFER_BYTES = 8 * 1024

// A blocking local read can occupy the last ordinary IO slot. Use an elastic view so
// the corresponding native worker can always start, even with IO parallelism set to one.
private val nativeWorkers = Dispatchers.IO.limitedParallelism(16)
