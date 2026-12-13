package dev.local.ghostterm.link

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.concurrent.thread

/** The worker keeps the Rust descriptors alive. Closing the UI end cancels the attachment. */
internal class LinkSockets : AutoCloseable {
    private val data = ParcelFileDescriptor.createSocketPair()
    private val control = ParcelFileDescriptor.createSocketPair()
    private val commands = DataOutputStream(FileOutputStream(control[0].fileDescriptor))
    private var started = false
    fun inputFd() = data[0].fd
    fun send(bytes: ByteArray) = commands.write(bytes)

    fun start(
        access: LinkAccess, host: Host, request: String, create: Boolean,
        dropped: (LinkStatus, FailureKind?) -> Unit, receive: (Int, ByteArray) -> Unit,
    ) {
        started = true
        val flags = Os.fcntlInt(data[0].fileDescriptor, OsConstants.F_GETFL, 0)
        Os.fcntlInt(data[0].fileDescriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
        thread(name = "ghost-link", isDaemon = true) {
            try {
                data[1].use { keys ->
                    control[1].use { stream ->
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
        thread(name = "ghost-screen", isDaemon = true) {
            try {
                val input = DataInputStream(FileInputStream(control[0].fileDescriptor))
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
        if (!started) { data[1].close(); control[1].close() }
        runCatching { Os.shutdown(control[0].fileDescriptor, OsConstants.SHUT_RDWR) }
        control[0].close()
        data[0].close()
    }
}
