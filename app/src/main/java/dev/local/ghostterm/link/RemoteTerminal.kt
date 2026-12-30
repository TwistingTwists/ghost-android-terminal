package dev.local.ghostterm.link

import dev.local.ghostterm.core.*
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.CommittedSync
import dev.local.ghostterm.link.transport.FailureKind
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkEvent
import dev.local.ghostterm.link.transport.LinkRecorder
import dev.local.ghostterm.link.transport.LinkSockets
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.RemoteFlushTimers
import dev.local.ghostterm.link.transport.ResumeScreen
import dev.local.ghostterm.link.transport.ScreenTransport
import dev.local.ghostterm.runtime.NativeVtBackend
import dev.local.ghostterm.runtime.PtyShell
import dev.local.ghostterm.vt.DetachedVt
import dev.local.ghostterm.vt.LiveVt
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.StateFlow

internal class RemoteTerminal(
    private val resume: ResumeScreen? = null,
    previous: Frame? = null,
    private val cache: java.io.File? = null,
    private val onCommittedSync: (RemoteTerminal, CommittedSync) -> Unit = { _, _ -> },
    clockNanos: () -> Long = System::nanoTime,
    scheduler: Scheduler = RemoteFlushTimers,
    createEngine: (Int, Int) -> DetachedVt = { columns, rows ->
        DetachedVt.create(columns, rows, NativeVtBackend)
    },
) : RemoteDisplay(resume, previous, clockNanos, scheduler, createEngine), AutoCloseable {
    private var sockets: ScreenTransport? = null
    private val images = kotlinx.coroutines.flow.MutableStateFlow<GhostLinkImageStore?>(null)
    fun observeImages(): StateFlow<GhostLinkImageStore?> = images
    private var recorder: LinkRecorder? = null
    private var vt: LiveVt? = null
    @Volatile private var grid = Grid(80, 24)
    private var closed = false
    private var refreshing = false
    override val history = LocalHistory(::capture, ::refresh)
    override val selection = GuardedSelection(
        lock = this,
        onScreen = {
            if (live()) {
                flushPendingLocked()
                latest.value
            } else null
        },
        apply = { column, row, edit -> vt?.isOpen == true && vt?.selectCell(column, row, edit) == true },
        applyRange = { range -> vt?.isOpen == true && vt?.selectRange(range) == true },
        readText = { vt?.takeIf { it.isOpen }?.selectionText() },
        publish = { vt?.let { publish(it, observeSelection = false) } },
        adjustBounds = { left, right -> vt?.isOpen == true && vt?.adjustBounds(left, right) == true },
    )
    fun freezeHistory() = history.freeze()
    fun start(
        access: LinkAccess,
        host: Host,
        remote: Remote,
        create: Boolean,
        transport: ScreenTransport? = null,
    ) {
        val activeSockets = synchronized(this) {
            if (closed) return
            (transport ?: LinkSockets()).also { sockets = it }
        }
        recorder = access.recorder
        recorder?.event(if (create) LinkEvent.Creating else LinkEvent.Attaching)
        val request = if (create) remote.id else resume?.request(remote.id) ?: remote.id
        activeSockets.start(
            access,
            host,
            request,
            create,
            ::dropped,
            onStreamEnd = { synchronized(this) { if (!closed) flushPendingLocked() } },
        ) { tag, bytes ->
            when (tag) {
                2 -> output(bytes)
                4, 11, 12 -> snapshot(tag, bytes, access, host, remote)
                13, 14 -> {
                    synchronized(this) {
                        flushPendingLocked()
                        progress.sample(tag, bytes)
                    }
                    if (tag == 13) recorder?.path(progress.observeMetrics().value)
                }
                15 -> {
                    synchronized(this) {
                        flushPendingLocked()
                        val delayed = bytes.single().toInt() != 0
                        if (slow.value != delayed) recorder?.event(if (delayed) LinkEvent.HeartbeatLate else LinkEvent.HeartbeatBack)
                        slow.value = delayed
                        if (slow.value) preview.clear()
                    }
                }
                else -> {
                    synchronized(this) { if (!closed) flushPendingLocked() }
                    error("Unknown screen frame")
                }
            }
        }
    }

    // A drop while scrolled up or in the reader must never move the visible line.
    @Volatile var keepReading = false
        private set

    @Synchronized private fun dropped(reason: LinkStatus, cause: FailureKind? = null) {
        if (closed || (status.value != LinkStatus.Live && status.value != LinkStatus.Connecting)) return
        val live = vt
        if (live != null) {
            val alreadyReading = history.observe().value != null
            history.freeze()
            keepReading = alreadyReading || scrolled || latest.value.hasSelection ||
                latest.value.selectionStart != null || latest.value.selectionEnd != null
            // Freeze the reading page before invalidating live edits. Never park a highlighted VT.
            selection.invalidate()
            coalescer.drainPending()?.let(progress::advance)
            if (live.isOpen) publish(live)
            if (reason.retry) {
                try {
                    if (progress.park(live, grid)) vt = null
                } finally {
                    if (!live.isOpen) vt = null
                }
            }
        } else {
            coalescer.reset()
        }
        preview.clear()
        if (reason != LinkStatus.Offline) recorder?.failed(reason, cause)
        images.value = null
        status.value = reason
    }

    private fun snapshot(tag: Int, bytes: ByteArray, access: LinkAccess, host: Host, remote: Remote) {
        val committedSync = synchronized(this) {
            if (closed || (status.value != LinkStatus.Live && status.value != LinkStatus.Connecting)) return
            val activeSockets = sockets ?: return
            flushPendingLocked()
            val reusable = vt?.takeIf { it.isOpen && status.value == LinkStatus.Live }
            val inPlace = reusable?.let { progress.prepareInPlace(tag, bytes, grid) }
            val incoming = if (inPlace == null) progress.prepare(tag, bytes) else null
            var attached: LiveVt? = null
            var mutatedInPlace = false
            var committed = false
            try {
                val first: Frame
                val previous: LiveVt?
                val nextLive: LiveVt?
                val initialGrid: Grid?
                if (inPlace != null) {
                    mutatedInPlace = true
                    first = checkNotNull(reusable.resetForSnapshot(activeSockets.inputFd(), inPlace))
                    previous = null
                    nextLive = null
                    initialGrid = null
                } else {
                    val (next, initial, payload) = checkNotNull(incoming)
                    // DetachedVt has no fd: terminal queries in a replay cannot generate input on the new connection.
                    next.feed(payload)
                    next.scroll(0)
                    if (vt != null && initial != grid) next.resize(grid)
                    first = checkNotNull(next.frame())
                    val live = next.attach(activeSockets.inputFd())
                    attached = live
                    previous = vt
                    nextLive = live
                    initialGrid = initial
                }
                val sync = progress.replayed()
                if (nextLive != null) {
                    if (previous == null && initialGrid != null) grid = initialGrid
                    vt = nextLive
                }
                committed = true
                previous?.close()
                preview.clear()
                selection.invalidate()
                latest.value = first
                frames++
                coalescer.markPublished()
                selection.observe(first)
                if (status.value != LinkStatus.Live) recorder?.event(LinkEvent.Live)
                if (status.value == LinkStatus.Connecting) {
                    images.value = progress.imageGeneration()?.let { GhostLinkImageStore(access, host, remote.id, it, cache?.takeIf { progress.resumableImages() }) }
                }
                status.value = LinkStatus.Live
                if (inPlace == null) {
                    if (refreshing) history.dismiss()
                    refreshing = false
                }
                sync
            } finally {
                if (!committed) {
                    progress.abortReplay()
                    if (mutatedInPlace) {
                        vt = null
                        selection.invalidate()
                        reusable?.close()
                    }
                    if (attached != null && vt !== attached) attached.close()
                    incoming?.engine?.close()
                }
            }
        }
        // Forward after releasing this terminal's monitor so link-level locking cannot invert.
        committedSync?.let { onCommittedSync(this, it) }
    }

    @Synchronized private fun output(bytes: ByteArray) {
        val live = vt ?: return
        if (closed) return
        live.feed(bytes)
        if (recorder?.recording == true) recorder?.output()
        val readyBytes = coalescer.record(bytes.size) { token ->
            synchronized(this) {
                val active = vt ?: return@synchronized
                if (!live()) return@synchronized
                val flushed = coalescer.onTimer(token) ?: return@synchronized
                progress.advance(flushed)
                if (active.isOpen) publish(active, recordPublish = false)
            }
        } ?: return
        progress.advance(readyBytes)
        if (live.isOpen) publish(live, recordPublish = false)
    }

    private fun flushPendingLocked(live: LiveVt? = vt) {
        val bytes = coalescer.drainPending() ?: return
        progress.advance(bytes)
        if (live != null && live.isOpen) publish(live)
    }

    private fun publish(
        live: LiveVt,
        observeSelection: Boolean = true,
        recordPublish: Boolean = true,
    ) {
        frames++
        if (recordPublish) coalescer.markPublished()
        val next = live.frame() ?: return
        latest.value = next
        if (preview.observeEnabled().value && preview.hasPending()) {
            if (live.primary()) preview.reconcile(next) else preview.clear()
        }
        if (observeSelection) selection.observe(next)
    }

    @Synchronized fun detachCopy(): ReadingPage? =
        if (live() && history.observe().value == null) capture() else null

    private var scrolled = false
    @Synchronized private fun capture(): ReadingPage? {
        flushPendingLocked()
        progress.markRead()
        val live = vt ?: return null
        val captured = live.captureHistory(latest.value)
        scrolled = captured.scrolled
        return captured.page
    }

    @Synchronized private fun refresh(): Boolean {
        val activeSockets = sockets
        if (live() && !refreshing && activeSockets != null) {
            refreshing = true
            deliver { activeSockets.send(byteArrayOf(8, 0, 0, 0, 0)) }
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

    private fun live() = !closed && vt != null && status.value == LinkStatus.Live

    @Synchronized fun insertDraft(text: String): Boolean {
        if (!live() || !validDraft(text)) return false
        return paste(text)
    }
    override fun resize(grid: Grid) {
        if (grid == this.grid) return
        synchronized(this) {
            val live = vt ?: return
            val activeSockets = sockets ?: return
            if (!live() || grid == this.grid) return
            if (grid.columns !in 2..300 || grid.rows !in 2..150) return
            coalescer.drainPending()?.let(progress::advance)
            this.grid = grid
            selection.invalidate()
            live.resize(grid)
            deliver {
                publish(live)
                activeSockets.send(ByteBuffer.allocate(9).put(3).putInt(4).putShort(grid.columns.toShort()).putShort(grid.rows.toShort()).array())
            }
        }
    }

    @Synchronized override fun send(bytes: ByteArray) {
        val live = vt ?: return
        if (!live()) return
        if (preview.observeEnabled().value && !slow.value) {
            flushPendingLocked()
            if (live.primary()) preview.input(latest.value, bytes)
        }
        if (recorder?.recording == true) recorder?.input()
        deliver { live.send(bytes) }
    }
    @Synchronized override fun key(key: TerminalKey, modifiers: KeyModifiers) {
        preview.clear()
        val live = vt ?: return
        if (!live()) return
        if (recorder?.recording == true) recorder?.input()
        live.key(key, modifiers)
    }
    override fun captureEdit(write: () -> Unit): () -> Boolean = {
        synchronized(this) {
            if (!live()) false else {
                write()
                live()
            }
        }
    }

    @Synchronized override fun capturePaste(): PasteTarget? {
        if (!live()) return null
        return PasteTarget { text ->
            synchronized(this) {
                if (!live()) return@synchronized false
                // A write that dropped the link may have sent a prefix. Never report a clean refusal.
                check(paste(text)) { "Paste delivery unconfirmed." }
                true
            }
        }
    }

    @Synchronized override fun paste(text: String): Boolean {
        preview.clear()
        val live = vt ?: return false
        if (!live()) return false
        deliver { live.send(PtyShell.pastePayload(text, live.bracketedPaste())) }
        return live()
    }
    @Synchronized override fun scroll(lines: Int) {
        val live = vt
        if (!live() || live == null) {
            if (lines != 0) offlineScroll.value = true
            return
        }
        coalescer.drainPending()?.let(progress::advance)
        preview.clear()
        live.scroll(lines)
        publish(live)
    }
    @Synchronized override fun repaint() {
        val live = vt
        if (live == null || !live()) return
        coalescer.drainPending()?.let(progress::advance)
        publish(live)
    }
    @Synchronized override fun previewHistory(expected: Frame, lines: Int): Frame? {
        if (!live()) return null
        flushPendingLocked()
        if (latest.value !== expected) return null
        return vt?.moveHistory(expected, lines, commit = false)
    }

    @Synchronized override fun moveHistory(expected: Frame, lines: Int, allowed: () -> Boolean): Frame? {
        if (latest.value !== expected || !allowed()) return null
        if (!live()) {
            if (lines != 0) offlineScroll.value = true
            return null
        }
        flushPendingLocked()
        if (latest.value !== expected) return null
        val moved = vt?.moveHistory(expected, lines) ?: return null
        if (moved !== expected) {
            preview.clear()
            frames++
            latest.value = moved
            selection.observe(moved)
        }
        return latest.value
    }
    @Synchronized override fun scrollAt(lines: Int, x: Float, y: Float) {
        val live = vt
        if (live == null || !live() || !live.scrollInput(lines, x, y)) scroll(lines)
    }
    @Synchronized override fun tap(x: Float, y: Float, modifiers: KeyModifiers) =
        live() && vt?.tapInput(x, y, modifiers) == true

    override fun resync() = Resync()

    @Synchronized fun offline() {
        dropped(LinkStatus.Offline)
        close()
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        coalescer.close()
        selection.invalidate()
        vt?.close()
        vt = null
        sockets?.close()
        sockets = null
    }
}
