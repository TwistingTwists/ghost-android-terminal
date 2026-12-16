package dev.local.ghostterm.io

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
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
 * - [close] is idempotent and thread-safe: it issues `SHUT_RDWR` on the local descriptor to
 *   unblock any blocked read/write, closes the local end once, and closes the remote end if
 *   no worker ever claimed it.
 * - [claimRemote] hands exclusive ownership of the remote descriptor to a worker block.
 */
internal class SocketPair : AutoCloseable {
    private val ends = ParcelFileDescriptor.createSocketPair()
    private val lock = Any()
    private var remoteClaimed = false
    private var closed = false

    val localFd: Int get() = ends[0].fd
    val localFileDescriptor: FileDescriptor get() = ends[0].fileDescriptor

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
        val closeRemote: Boolean
        synchronized(lock) {
            if (closed) return
            closed = true
            closeRemote = !remoteClaimed
        }
        if (closeRemote) runCatching { ends[1].close() }
        runCatching { Os.shutdown(ends[0].fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { ends[0].close() }
    }
}

/**
 * Run a blocking native [worker] on the remote end of a [SocketPair] while [read] consumes
 * the local stream on [io] and emits events into a structured [Flow].
 *
 * Cancelling collection runs `awaitClose`, shutting down and closing the [SocketPair]
 * idempotently so both the reader and the native worker exit cleanly.
 */
internal fun <T> socketPairFlow(
    workerName: String,
    io: CoroutineDispatcher,
    worker: (remoteFd: Int) -> Unit,
    read: (InputStream, emit: (T) -> Unit) -> Unit,
): Flow<T> = callbackFlow {
    val pair = SocketPair()
    val remote = pair.claimRemote()
    if (remote == null) {
        pair.close()
        close()
        return@callbackFlow
    }
    thread(name = workerName, isDaemon = true) {
        remote.use { fd -> worker(fd.fd) }
    }
    val reader = launch(io) {
        try {
            read(pair.inputStream()) { event -> trySend(event) }
        } finally {
            pair.close()
            close()
        }
    }
    awaitClose {
        reader.cancel()
        pair.close()
    }
}
