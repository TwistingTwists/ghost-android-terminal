package dev.local.ghostterm.link

import dev.local.ghostterm.io.SocketPair
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.concurrent.thread

/** The worker keeps the Rust descriptors alive. Closing the UI end cancels the attachment. */
internal class LinkSockets : AutoCloseable {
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
    fun inputFd() = data.localFd
    fun send(bytes: ByteArray) = commands.write(bytes)

    fun start(
        access: LinkAccess, host: Host, request: String, create: Boolean,
        dropped: (LinkStatus, FailureKind?) -> Unit, receive: (Int, ByteArray) -> Unit,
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
                            access.call(host.ticket, if (create) "create" else "attach",
                                request, keys.fd, stream.fd)
                        }
                    }
                    dropped(LinkStatus.Ended, null)
                } catch (failure: Exception) {
                    val detail = failure.message.orEmpty()
                    val status = LinkStatus.failure(detail)
                    dropped(status, if (status == LinkStatus.Interrupted) FailureKind.classify(detail) else null)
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
                val input = DataInputStream(control.inputStream())
                while (true) {
                    val tag = input.readUnsignedByte()
                    val size = input.readInt()
                    require(size in 0..2097152)
                    val bytes = ByteArray(size)
                    input.readFully(bytes)
                    receive(tag, bytes)
                }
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
