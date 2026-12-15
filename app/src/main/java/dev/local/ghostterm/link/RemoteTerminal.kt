package dev.local.ghostterm.link

import dev.local.ghostterm.core.*
import dev.local.ghostterm.core.input.PasteTarget
import dev.local.ghostterm.runtime.HistoryNative
import dev.local.ghostterm.runtime.Native
import dev.local.ghostterm.runtime.PtyShell
import dev.local.ghostterm.runtime.PasteNative
import dev.local.ghostterm.runtime.decodeTerminalFrame
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.StateFlow

internal class RemoteTerminal(private val resume: ResumeScreen? = null, previous: Frame? = null, private val cache: java.io.File? = null) : RemoteDisplay(resume, previous), AutoCloseable {
    private val sockets = LinkSockets()
    private val images = kotlinx.coroutines.flow.MutableStateFlow<GhostLinkImageStore?>(null)
    fun observeImages(): StateFlow<GhostLinkImageStore?> = images
    private var recorder: LinkRecorder? = null
    private lateinit var route: StateFlow<Long?>
    private var handle = 0L
    private var grid = Grid(80, 24)
    private var closed = false
    private var refreshing = false
    override val history = LocalHistory(::capture, ::refresh)
    fun freezeHistory() = history.freeze()
    fun start(access: LinkAccess, host: Host, remote: Remote, create: Boolean) {
        recorder = access.recorder
        recorder?.event(if (create) LinkEvent.Creating else LinkEvent.Attaching)
        route = access.observeRoute()
        val request = if (create) remote.id else resume?.request(remote.id) ?: remote.id
        sockets.start(access, host, request, create, ::dropped) { tag, bytes ->
            when (tag) {
                2 -> output(bytes)
                4, 11, 12 -> snapshot(tag, bytes, access, host, remote)
                13, 14 -> {
                    progress.sample(tag, bytes)
                    if (tag == 13) recorder?.path(progress.observeMetrics().value)
                }
                15 -> {
                    val delayed = bytes.single().toInt() != 0
                    if (slow.value != delayed) recorder?.event(if (delayed) LinkEvent.HeartbeatLate else LinkEvent.HeartbeatBack)
                    slow.value = delayed
                    if (slow.value) preview.clear()
                }
                else -> error("Unknown screen frame")
            }
        }
    }

    // A drop while scrolled up or in the reader must never move the visible line.
    @Volatile var keepReading = false
        private set

    @Synchronized private fun dropped(reason: LinkStatus, cause: FailureKind? = null) {
        if (closed || (status.value != LinkStatus.Live && status.value != LinkStatus.Connecting)) return
        if (handle != 0L) {
            val alreadyReading = history.observe().value != null
            history.freeze()
            keepReading = alreadyReading || scrolled || latest.value.selectionStart != null
            if (reason.retry && progress.park(handle, grid)) handle = 0
        }
        preview.clear()
        if (reason != LinkStatus.Offline) recorder?.failed(reason, cause)
        images.value = null
        status.value = reason
    }

    @Synchronized private fun snapshot(tag: Int, bytes: ByteArray, access: LinkAccess, host: Host, remote: Remote) {
        if (closed || (status.value != LinkStatus.Live && status.value != LinkStatus.Connecting)) return
        val (next, initial, payload) = progress.prepare(tag, bytes)
        try {
            // Keep the socket disconnected while feeding historical output. Terminal
            // queries in a replay must never generate input on the new connection.
            HistoryNative.feed(next, payload)
            Native.scroll(next, 0)
            if (handle != 0L && initial != grid) Native.resize(next, grid.columns, grid.rows, grid.cellWidth, grid.cellHeight)
            val first = decodeTerminalFrame(checkNotNull(Native.frame(next)))
            Native.attach(next, sockets.inputFd())
            if (handle == 0L) grid = initial
            if (handle != 0L) Native.destroy(handle)
            handle = next
            progress.replayed()
            preview.clear()
            latest.value = first
            frames++
            if (status.value != LinkStatus.Live) recorder?.event(LinkEvent.Live)
            if (status.value == LinkStatus.Connecting) {
                images.value = progress.imageGeneration()?.let { GhostLinkImageStore(access, host, remote.id, it, cache?.takeIf { progress.resumableImages() }) }
            }
            status.value = LinkStatus.Live
            if (refreshing) history.dismiss()
            refreshing = false
        } finally {
            if (handle != next) {
                progress.abortReplay()
                Native.destroy(next)
            }
        }
    }

    @Synchronized private fun output(bytes: ByteArray) {
        if (closed || handle == 0L) return
        HistoryNative.feed(handle, bytes)
        if (recorder?.recording == true) recorder?.output()
        progress.advance(bytes.size)
        publish()
    }

    private fun publish() {
        frames++
        latest.value = decodeTerminalFrame(Native.frame(handle) ?: return)
        if (preview.observeEnabled().value) {
            if (HistoryNative.primary(handle)) preview.reconcile(latest.value) else preview.clear()
        }
    }

    @Synchronized fun detachCopy(): ReadingPage? =
        if (live() && history.observe().value == null) capture() else null

    private var scrolled = false
    @Synchronized private fun capture(): ReadingPage? {
        progress.markRead()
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
            deliver { sockets.send(byteArrayOf(8, 0, 0, 0, 0)) }
        }
        // The reader remains visible until snapshot() commits a complete replacement.
        return false
    }

    private fun deliver(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            dropped(LinkStatus.Interrupted, FailureKind.Write)
            close()
        }
    }

    private fun live() = !closed && handle != 0L && status.value == LinkStatus.Live
    private fun writable() = !closed && handle != 0L && inputReady(status.value, route.value != null, slow.value)

    @Synchronized fun insertDraft(text: String): Boolean {
        if (!writable() || !validDraft(text)) return false
        return paste(text)
    }
    @Synchronized override fun resize(grid: Grid) {
        if (!live() || grid == this.grid) return
        if (grid.columns !in 2..300 || grid.rows !in 2..150) return
        this.grid = grid
        Native.resize(handle, grid.columns, grid.rows, grid.cellWidth, grid.cellHeight)
        deliver {
            sockets.send(ByteBuffer.allocate(9).put(3).putInt(4).putShort(grid.columns.toShort()).putShort(grid.rows.toShort()).array())
            publish()
        }
    }

    @Synchronized override fun send(bytes: ByteArray) {
        if (!writable()) return
        if (preview.observeEnabled().value && !slow.value && HistoryNative.primary(handle))
            preview.input(latest.value, bytes)
        if (recorder?.recording == true) recorder?.input()
        deliver { Native.send(handle, bytes) }
    }
    @Synchronized override fun key(key: TerminalKey, modifiers: KeyModifiers) {
        preview.clear()
        if (!writable()) return
        if (recorder?.recording == true) recorder?.input()
        Native.key(handle, key.ordinal, modifiers.shift, modifiers.ctrl, modifiers.alt)
    }
    override fun captureEdit(write: () -> Unit): () -> Boolean = {
        synchronized(this) {
            if (!writable()) false else {
                write()
                live()
            }
        }
    }

    @Synchronized override fun capturePaste(): PasteTarget? {
        if (!writable()) return null
        return PasteTarget { text ->
            synchronized(this) {
                if (!writable()) return@synchronized false
                // A write that dropped the link may have sent a prefix. Never report a clean refusal.
                check(paste(text)) { "Paste delivery unconfirmed." }
                true
            }
        }
    }

    @Synchronized override fun paste(text: String): Boolean {
        preview.clear()
        if (!writable()) return false
        deliver { Native.send(handle, PtyShell.pastePayload(text, PasteNative.bracketedPaste(handle))) }
        return live()
    }
    @Synchronized override fun scroll(lines: Int) {
        if (!live()) {
            if (lines != 0) offlineScroll.value = true
            return
        }
        preview.clear()
        Native.scroll(handle, lines)
        publish()
    }
    @Synchronized override fun scrollAt(lines: Int, x: Float, y: Float) {
        if (!writable() || !Native.scrollInput(handle, lines, x, y)) scroll(lines)
    }
    @Synchronized override fun tap(x: Float, y: Float, modifiers: KeyModifiers) =
        writable() && Native.tapInput(handle, x, y, modifiers.shift, modifiers.ctrl, modifiers.alt)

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
        if (handle != 0L) Native.destroy(handle)
        handle = 0L
        sockets.close()
    }
}
