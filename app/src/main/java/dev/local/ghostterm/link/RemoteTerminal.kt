package dev.local.ghostterm.link

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import dev.local.ghostterm.core.*
import dev.local.ghostterm.runtime.HistoryNative
import dev.local.ghostterm.runtime.Native
import dev.local.ghostterm.runtime.PtyShell
import dev.local.ghostterm.runtime.PasteNative
import dev.local.ghostterm.runtime.decodeTerminalFrame
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The worker keeps the Rust descriptors alive. Closing the UI end cancels the attachment. */
internal class RemoteTerminal : TerminalSession, AutoCloseable {
    private val data = ParcelFileDescriptor.createSocketPair()
    private val control = ParcelFileDescriptor.createSocketPair()
    private val commands = DataOutputStream(FileOutputStream(control[0].fileDescriptor))
    private val latest = MutableStateFlow(Frame(emptyList(), 0xff101214.toInt(), null))
    private var handle = 0L
    private var grid = Grid(80, 24)
    private var started = false
    private var closed = false
    private var refreshing = false
    private val status = MutableStateFlow(LinkStatus.Connecting)
    override val frame = latest.asStateFlow()
    override var frames = 0L
        private set
    override val history = LocalHistory(::capture, ::refresh)
    private val connection = status.asStateFlow()
    fun observe() = connection

    fun start(access: LinkAccess, host: Host, remote: Remote, create: Boolean) {
        started = true
        val flags = Os.fcntlInt(data[0].fileDescriptor, OsConstants.F_GETFL, 0)
        Os.fcntlInt(data[0].fileDescriptor, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
        thread(name = "ghost-link", isDaemon = true) {
            try {
                data[1].use { keys ->
                    control[1].use { stream ->
                        access.call(host.ticket, if (create) "create" else "attach",
                            remote.id, keys.fd, stream.fd)
                    }
                }
                dropped(LinkStatus.Ended)
            } catch (failure: Exception) {
                dropped(LinkStatus.failure(failure.message.orEmpty()))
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
                    if (tag == 4) snapshot(bytes) else {
                        require(tag == 2)
                        output(bytes)
                    }
                }
            } catch (_: java.io.EOFException) {
                // The network worker reports the cause when it closes its end of the socket.
            } catch (_: Exception) {
                dropped(LinkStatus.Interrupted)
                close()
            }
        }
    }

    // A drop while scrolled up or in the reader must never move the visible line.
    @Volatile var keepReading = false
        private set

    @Synchronized private fun dropped(reason: LinkStatus) {
        if (closed || (status.value != LinkStatus.Live && status.value != LinkStatus.Connecting)) return
        if (handle != 0L) {
            val alreadyReading = history.observe().value != null
            history.freeze()
            keepReading = alreadyReading || scrolled || latest.value.selectionStart != null
        }
        status.value = reason
    }

    @Synchronized private fun snapshot(bytes: ByteArray) {
        if (closed || (status.value != LinkStatus.Live && status.value != LinkStatus.Connecting)) return
        val header = ByteBuffer.wrap(bytes)
        val initial = Grid(header.short.toInt(), header.short.toInt())
        require(initial.columns in 2..300 && initial.rows in 2..150)
        val next = Native.create(data[0].fd, initial.columns, initial.rows)
        try {
            HistoryNative.feed(next, bytes.copyOfRange(4, bytes.size))
            if (handle != 0L && initial != grid) Native.resize(next, grid.columns, grid.rows, grid.cellWidth, grid.cellHeight)
            val first = decodeTerminalFrame(checkNotNull(Native.frame(next)))
            if (handle == 0L) grid = initial
            if (handle != 0L) Native.destroy(handle)
            handle = next
            latest.value = first
            frames++
            status.value = LinkStatus.Live
            if (refreshing) history.dismiss()
            refreshing = false
        } finally {
            if (handle != next) Native.destroy(next)
        }
    }

    @Synchronized private fun output(bytes: ByteArray) {
        if (closed || handle == 0L) return
        HistoryNative.feed(handle, bytes)
        publish()
    }

    private fun publish() {
        frames++
        latest.value = decodeTerminalFrame(Native.frame(handle) ?: return)
    }

    @Synchronized fun detachCopy(): ReadingPage? =
        if (live() && history.observe().value == null) capture() else null

    private var scrolled = false
    @Synchronized private fun capture(): ReadingPage? {
        if (handle == 0L) return null
        fun outside(before: Boolean) = HistoryNative.history(handle, before).decodeToString()
            .takeIf { it.isNotEmpty() }?.lines().orEmpty()
        val above = outside(true)
        val below = outside(false)
        scrolled = below.isNotEmpty()
        return ReadingPage(above + latest.value.text().lines() + below, above.size)
    }

    @Synchronized private fun refresh(): Boolean {
        if (live() && !refreshing) {
            refreshing = true
            deliver { commands.write(byteArrayOf(8, 0, 0, 0, 0)) }
        }
        // The reader remains visible until snapshot() commits a complete replacement.
        return false
    }

    private fun deliver(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            dropped(LinkStatus.Interrupted)
            close()
        }
    }

    private fun live() = !closed && handle != 0L && status.value == LinkStatus.Live
    @Synchronized override fun resize(grid: Grid) {
        if (!live() || grid == this.grid) return
        if (grid.columns !in 2..300 || grid.rows !in 2..150) return
        this.grid = grid
        Native.resize(handle, grid.columns, grid.rows, grid.cellWidth, grid.cellHeight)
        deliver {
            commands.write(ByteBuffer.allocate(9).put(3).putInt(4).putShort(grid.columns.toShort()).putShort(grid.rows.toShort()).array())
            publish()
        }
    }

    @Synchronized override fun send(bytes: ByteArray) {
        if (live()) deliver { Native.send(handle, bytes) }
    }
    @Synchronized override fun key(key: TerminalKey, modifiers: KeyModifiers) {
        if (live()) Native.key(handle, key.ordinal, modifiers.shift, modifiers.ctrl, modifiers.alt)
    }
    @Synchronized override fun paste(text: String) {
        if (live()) send(PtyShell.pastePayload(text, PasteNative.bracketedPaste(handle)))
    }
    @Synchronized override fun scroll(lines: Int) {
        if (handle == 0L) return
        Native.scroll(handle, lines)
        publish()
    }
    @Synchronized override fun scrollAt(lines: Int, x: Float, y: Float) {
        if (!live() || !Native.scrollInput(handle, lines, x, y)) scroll(lines)
    }
    @Synchronized override fun tap(x: Float, y: Float, modifiers: KeyModifiers) =
        live() && Native.tapInput(handle, x, y, modifiers.shift, modifiers.ctrl, modifiers.alt)

    @Synchronized override fun selectCell(column: Int, row: Int, edit: SelectionEdit): Boolean {
        if (handle == 0L) return false
        return Native.selectCell(handle, column, row, edit.ordinal).also { publish() }
    }
    @Synchronized override fun selectRange(frame: Frame, range: CellRange): Boolean {
        if (handle == 0L || frame !== latest.value) return false
        return Native.selectRange(handle, range.start.first, range.start.second, range.end.first, range.end.second)
            .also { publish() }
    }
    @Synchronized override fun selectionText() =
        if (handle == 0L) null else Native.selectionText(handle)?.decodeToString()
    override fun resync() = Resync()

    @Synchronized fun offline() {
        dropped(LinkStatus.Offline)
        close()
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        if (!started) { data[1].close(); control[1].close() }
        if (handle != 0L) Native.destroy(handle)
        handle = 0L
        runCatching { Os.shutdown(control[0].fileDescriptor, OsConstants.SHUT_RDWR) }
        control[0].close()
        data[0].close()
    }
}
