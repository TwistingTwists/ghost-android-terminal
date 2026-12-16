package dev.local.ghostterm.io

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

/**
 * Owned POSIX socket pair separating the local end (`ends[0]`) from the native worker end (`ends[1]`).
 *
 * ```
 *   Open --[claimRemote()]--> Claimed --[close()]--> Closed
 *     |                                                ^
 *     +-------------------[close()]--------------------+
 * ```
 *
 * - [close] is idempotent, synchronous, and thread-safe: inside the lock it issues `SHUT_RDWR`
 *   on the local descriptor to unblock any blocked read/write, closes the local end once, and
 *   closes the remote end if no worker ever claimed it.
 * - [claimRemote] hands exclusive ownership of the remote descriptor to a worker block.
 */
internal class SocketPair : AutoCloseable {
    private val ends = ParcelFileDescriptor.createSocketPair()
    private val lock = Any()
    private var remoteClaimed = false
    private var closed = false

    val localFd: Int get() = ends[0].fd

    fun inputStream(): InputStream = FileInputStream(ends[0].fileDescriptor)
    fun outputStream(): OutputStream = FileOutputStream(ends[0].fileDescriptor)

    fun setLocalNonBlocking() {
        synchronized(lock) {
            check(!closed) { "SocketPair is closed" }
            val flags = Os.fcntlInt(ends[0].fileDescriptor, OsConstants.F_GETFL, 0)
            Os.fcntlInt(ends[0].fileDescriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
        }
    }

    /**
     * Claim exclusive ownership of the remote descriptor for a worker thread.
     * Returns `null` if already claimed or closed.
     */
    fun claimRemote(): ParcelFileDescriptor? = synchronized(lock) {
        if (remoteClaimed || closed) return null
        remoteClaimed = true
        ends[1]
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            if (!remoteClaimed) runCatching { ends[1].close() }
            runCatching { Os.shutdown(ends[0].fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { ends[0].close() }
        }
    }
}

/**
 * Run a blocking native [worker] on the remote end of [pair] while [read] consumes the local
 * stream on [io] and emits events with backpressure into a structured [Flow].
 *
 * Cancelling collection runs `awaitClose`, shutting down and closing [pair] idempotently so both
 * the reader and the native worker exit cleanly. Callers that need synchronous off-thread
 * teardown can pass their own [pair] and call `pair.close()` alongside cancelling collection.
 */
internal fun <T> socketPairFlow(
    workerName: String,
    io: CoroutineDispatcher,
    pair: SocketPair = SocketPair(),
    worker: (remoteFd: Int) -> Unit,
    read: (InputStream, emit: (T) -> Unit) -> Unit,
): Flow<T> = callbackFlow {
    ensureActive()
    val remote = pair.claimRemote() ?: run {
        pair.close()
        close()
        return@callbackFlow
    }
    var workerStarted = false
    try {
        thread(name = workerName, isDaemon = true) {
            remote.use { fd -> worker(fd.fd) }
        }
        workerStarted = true
    } finally {
        if (!workerStarted) {
            runCatching { remote.close() }
            pair.close()
        }
    }
    val reader = launch(io) {
        var failure: Exception? = null
        try {
            read(pair.inputStream()) { event -> trySendBlocking(event) }
        } catch (error: Exception) {
            failure = error
        } finally {
            pair.close()
            close(failure)
        }
    }
    awaitClose {
        reader.cancel()
        pair.close()
    }
}
