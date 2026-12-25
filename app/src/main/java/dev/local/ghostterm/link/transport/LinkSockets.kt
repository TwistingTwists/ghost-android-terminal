package dev.local.ghostterm.link.transport

import dev.local.ghostterm.io.SocketPair
import dev.local.ghostterm.link.model.Host
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread

private const val SCREEN_READ_BUFFER_BYTES = 64 * 1024
private const val MAX_SCREEN_FRAME_BYTES = 2097152
private val EMPTY_FRAME_BYTES = ByteArray(0)

internal interface ScreenTransport : AutoCloseable {
    fun inputFd(): Int
    fun send(bytes: ByteArray)
    fun start(
        access: LinkAccess,
        host: Host,
        request: String,
        create: Boolean,
        dropped: (LinkStatus, FailureKind?) -> Unit,
        onStreamEnd: () -> Unit = {},
        receive: (Int, ByteArray, Boolean) -> Unit,
    )
}

private class PeekableBufferedInputStream(
    input: InputStream,
    size: Int,
) : BufferedInputStream(input, size) {
    /** Fast-path user-space check avoids an FIONREAD syscall per packet during bursts. */
    fun hasMore(): Boolean {
        if (count > pos) return true
        return try {
            available() > 0
        } catch (_: IOException) {
            false
        }
    }
}

internal fun readScreenFrames(
    raw: InputStream,
    onStreamEnd: () -> Unit = {},
    receive: (tag: Int, bytes: ByteArray, moreBuffered: Boolean) -> Unit,
) {
    val buffered = PeekableBufferedInputStream(raw, SCREEN_READ_BUFFER_BYTES)
    val input = DataInputStream(buffered)
    val header = ByteArray(5)
    try {
        while (true) {
            input.readFully(header)
            val tag = header[0].toInt() and 0xFF
            val size = ((header[1].toInt() and 0xFF) shl 24) or
                ((header[2].toInt() and 0xFF) shl 16) or
                ((header[3].toInt() and 0xFF) shl 8) or
                (header[4].toInt() and 0xFF)
            require(size in 0..MAX_SCREEN_FRAME_BYTES)
            val bytes = if (size == 0) EMPTY_FRAME_BYTES else ByteArray(size).also { input.readFully(it) }
            receive(tag, bytes, buffered.hasMore())
        }
    } finally {
        onStreamEnd()
    }
}

/** The worker keeps the Rust descriptors alive. Closing the UI end cancels the attachment. */
internal class LinkSockets : ScreenTransport {
    private val data = SocketPair().apply {
        try {
            setLocalNonBlocking()
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }
    private val control = try {
        SocketPair()
    } catch (failure: Exception) {
        data.close()
        throw failure
    }
    private val commands = DataOutputStream(control.outputStream())
    override fun inputFd() = data.localFd
    override fun send(bytes: ByteArray) = commands.write(bytes)

    override fun start(
        access: LinkAccess, host: Host, request: String, create: Boolean,
        dropped: (LinkStatus, FailureKind?) -> Unit,
        onStreamEnd: () -> Unit,
        receive: (Int, ByteArray, Boolean) -> Unit,
    ) {
        val remoteData = data.claimRemote() ?: return
        val remoteControl = control.claimRemote() ?: run {
            remoteData.close()
            return
        }
        var linkStarted = false
        try {
            thread(name = "ghost-link", isDaemon = true) {
                try {
                    remoteData.use { keys ->
                        remoteControl.use { stream ->
                            access.call(host.ticket, if (create) LinkOp.Create else LinkOp.Attach,
                                request, keys.fd, stream.fd)
                        }
                    }
                    dropped(LinkStatus.Ended, null)
                } catch (failure: Exception) {
                    val cause = failure.linkError()
                    val status = LinkStatus.failure(cause)
                    dropped(status, if (status == LinkStatus.Interrupted) FailureKind.classify(cause) else null)
                }
            }
            linkStarted = true
        } finally {
            if (!linkStarted) {
                runCatching { remoteData.close() }
                runCatching { remoteControl.close() }
            }
        }
        thread(name = "ghost-screen", isDaemon = true) {
            try {
                readScreenFrames(control.inputStream(), onStreamEnd, receive)
            } catch (_: java.io.EOFException) {
                // The network worker reports the cause when it closes its end of the socket.
            } catch (_: Exception) {
                dropped(LinkStatus.Interrupted, FailureKind.Read)
            }
        }
    }

    override fun close() {
        control.close()
        data.close()
    }
}
