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

private sealed interface Lifecycle {
    val activeSockets: ScreenTransport?
        get() = when (this) {
            is Connecting -> sockets
            is Live -> sockets
            is New, is Dropped, is Closed -> null
        }

    data object New : Lifecycle
    data class Connecting(val sockets: ScreenTransport) : Lifecycle
    data class Live(
        val sockets: ScreenTransport,
        val vt: LiveVt,
        val refreshing: Boolean = false,
        val scrolled: Boolean = false,
    ) : Lifecycle
    data class Dropped(
        val reason: LinkStatus,
        val keepReading: Boolean,
        val sockets: ScreenTransport? = null,
        val vt: LiveVt? = null,
    ) : Lifecycle
    data class Closed(val keepReading: Boolean = false) : Lifecycle
}

internal class RemoteTerminal(
    private val resume: ResumeScreen? = null,
    previous: Frame? = null,
    private val cache: java.io.File? = null,
    private val onCommittedSync: (RemoteTerminal, CommittedSync) -> Unit = { _, _ -> },
    private val clockNanos: () -> Long = System::nanoTime,
    scheduler: Scheduler = RemoteFlushTimers,
    createEngine: (Int, Int) -> DetachedVt = { columns, rows ->
        DetachedVt.create(columns, rows, NativeVtBackend)
    },
) : RemoteDisplay(resume, previous, clockNanos, scheduler, createEngine), AutoCloseable {
    @Volatile private var lifecycle: Lifecycle = Lifecycle.New
    private val images = kotlinx.coroutines.flow.MutableStateFlow<GhostLinkImageStore?>(null)
    fun observeImages(): StateFlow<GhostLinkImageStore?> = images
    private var recorder: LinkRecorder? = null
    private val echoMatcher = LinkEchoMatcher({ recorder }, clockNanos)
    @Volatile private var grid = Grid(80, 24)
    override val history = LocalHistory(::capture, ::refresh)
    override val selection = GuardedSelection(
        lock = this,
        onScreen = {
            val state = liveState()
            if (state != null) {
                flushPendingLocked(state.vt)
                latest.value
            } else null
        },
        apply = { column, row, edit -> liveState()?.vt?.let { it.isOpen && it.selectCell(column, row, edit) } == true },
        applyRange = { range -> liveState()?.vt?.let { it.isOpen && it.selectRange(range) } == true },
        readText = { liveState()?.vt?.takeIf { it.isOpen }?.selectionText() },
        publish = { liveState()?.vt?.let { publish(it, observeSelection = false) } },
        adjustBounds = { left, right -> liveState()?.vt?.let { it.isOpen && it.adjustBounds(left, right) } == true },
    )
    fun freezeHistory() = history.freeze()
    fun start(
        access: LinkAccess,
        host: Host,
        remote: Remote,
        create: Boolean,
        transport: ScreenTransport? = null,
    ) {
        val (activeSockets, previousSockets, previousVt) = synchronized(this) {
            pathWarning.value = PathWarning.None
            echoMatcher.clear()
            when (val current = lifecycle) {
                is Lifecycle.Dropped, is Lifecycle.Closed -> return
                is Lifecycle.New -> {
                    val next = transport ?: LinkSockets()
                    lifecycle = Lifecycle.Connecting(next)
                    Triple(next, null, null)
                }
                is Lifecycle.Connecting -> {
                    val next = transport ?: LinkSockets()
                    lifecycle = Lifecycle.Connecting(next)
                    Triple(next, current.sockets, null)
                }
                is Lifecycle.Live -> {
                    val next = transport ?: LinkSockets()
                    coalescer.reset()
                    selection.invalidate()
                    preview.clear()
                    images.value = null
                    status.value = LinkStatus.Connecting
                    lifecycle = Lifecycle.Connecting(next)
                    Triple(next, current.sockets, current.vt)
                }
            }
        }
        previousVt?.close()
        if (previousSockets !== activeSockets) previousSockets?.close()
        recorder = access.recorder
        recorder?.event(if (create) LinkEvent.Creating else LinkEvent.Attaching)
        val request = if (create) remote.id else resume?.request(remote.id) ?: remote.id
        activeSockets.start(
            access,
            host,
            request,
            create,
            { reason, cause -> dropped(reason, cause, expectedSockets = activeSockets) },
            onStreamEnd = {
                synchronized(this) {
                    val state = liveState()
                    if (state != null && state.sockets === activeSockets) flushPendingLocked(state.vt)
                }
            },
        ) { tag, bytes ->
            when (tag) {
                2 -> output(activeSockets, bytes)
                4, 11, 12 -> snapshot(activeSockets, tag, bytes, access, host, remote)
                13, 14 -> {
                    val accepted = synchronized(this) {
                        if (lifecycle.activeSockets !== activeSockets) return@synchronized false
                        flushPendingLocked()
                        progress.sample(tag, bytes)
                        true
                    }
                    if (accepted && tag == 13) recorder?.path(progress.observeMetrics().value)
                }
                15 -> {
                    synchronized(this) {
                        if (lifecycle.activeSockets !== activeSockets) return@synchronized
                        flushPendingLocked()
                        val delayed = bytes.single().toInt() != 0
                        if (slow.value != delayed) recorder?.event(if (delayed) LinkEvent.HeartbeatLate else LinkEvent.HeartbeatBack)
                        slow.value = delayed
                        if (slow.value) preview.clear()
                    }
                }
                16 -> {
                    synchronized(this) {
                        if (lifecycle.activeSockets !== activeSockets) return@synchronized
                        flushPendingLocked()
                        val status = bytes.firstOrNull()?.toInt()?.and(0xff) ?: return@synchronized
                        val next = when (status) {
                            0 -> PathWarning.None
                            1 -> PathWarning.SlowReply
                            2, 3 -> PathWarning.Stalled
                            else -> return@synchronized
                        }
                        if (pathWarning.value != next) {
                            val event = when {
                                next == PathWarning.None -> LinkEvent.PathCleared
                                next == PathWarning.SlowReply -> LinkEvent.PathSlow
                                status == 3 -> LinkEvent.PathCoalesced
                                else -> LinkEvent.PathStalled
                            }
                            recorder?.event(event)
                            pathWarning.value = next
                        }
                    }
                }
                17 -> {
                    synchronized(this) {
                        if (lifecycle.activeSockets !== activeSockets) return@synchronized
                        flushPendingLocked()
                        if (bytes.size < 8) return@synchronized
                        recorder?.ping(bytes.uint32Be(0), bytes.uint32Be(4))
                    }
                }
                else -> {
                    val matches = synchronized(this) {
                        if (lifecycle.activeSockets !== activeSockets) return@synchronized false
                        flushPendingLocked()
                        true
                    }
                    if (matches) error("Unknown screen frame")
                }
            }
        }
    }

    // A drop while scrolled up or in the reader must never move the visible line.
    val keepReading: Boolean
        get() = when (val state = lifecycle) {
            is Lifecycle.Dropped -> state.keepReading
            is Lifecycle.Closed -> state.keepReading
            is Lifecycle.New, is Lifecycle.Connecting, is Lifecycle.Live -> false
        }

    @Synchronized private fun dropped(
        reason: LinkStatus,
        cause: FailureKind? = null,
        expectedSockets: ScreenTransport? = null,
    ) {
        val current = lifecycle
        if (current is Lifecycle.Dropped || current is Lifecycle.Closed) return
        if (expectedSockets != null && current.activeSockets !== expectedSockets) return
        var remainingVt: LiveVt? = null
        var shouldKeepReading = false
        if (current is Lifecycle.Live) {
            val live = current.vt
            val alreadyReading = history.observe().value != null
            history.freeze()
            val scrolledNow = (lifecycle as? Lifecycle.Live)?.scrolled ?: current.scrolled
            shouldKeepReading = alreadyReading || scrolledNow || latest.value.hasSelection ||
                latest.value.selectionStart != null || latest.value.selectionEnd != null
            // Freeze the reading page before invalidating live edits. Never park a highlighted VT.
            selection.invalidate()
            coalescer.drainPending()?.let(progress::advance)
            if (live.isOpen) publish(live)
            remainingVt = live
            if (reason.retry) {
                try {
                    if (progress.park(live, grid)) remainingVt = null
                } finally {
                    if (!live.isOpen) remainingVt = null
                }
            }
        } else {
            coalescer.reset()
        }
        preview.clear()
        pathWarning.value = PathWarning.None
        echoMatcher.clear()
        if (reason != LinkStatus.Offline) recorder?.failed(reason, cause)
        images.value = null
        lifecycle = Lifecycle.Dropped(reason, shouldKeepReading, current.activeSockets, remainingVt)
        status.value = reason
    }

    private fun snapshot(
        expectedSockets: ScreenTransport,
        tag: Int,
        bytes: ByteArray,
        access: LinkAccess,
        host: Host,
        remote: Remote,
    ) {
        val committedSync = synchronized(this) {
            val current = lifecycle
            val activeSockets = when (current) {
                is Lifecycle.Connecting -> current.sockets
                is Lifecycle.Live -> current.sockets
                is Lifecycle.New, is Lifecycle.Dropped, is Lifecycle.Closed -> return
            }
            if (activeSockets !== expectedSockets) return
            val currentLive = current as? Lifecycle.Live
            val existingVt = currentLive?.vt
            flushPendingLocked(existingVt)
            val reusable = existingVt?.takeIf { it.isOpen && status.value == LinkStatus.Live }
            val inPlace = reusable?.let { progress.prepareInPlace(tag, bytes, grid) }
            val incoming = if (inPlace == null) progress.prepare(tag, bytes) else null
            var attached: LiveVt? = null
            var mutatedInPlace = false
            var committed = false
            try {
                val first: Frame
                val previous: LiveVt?
                val nextLive: LiveVt
                val initialGrid: Grid?
                if (inPlace != null) {
                    mutatedInPlace = true
                    first = checkNotNull(reusable.resetForSnapshot(activeSockets.inputFd(), inPlace))
                    previous = null
                    nextLive = reusable
                    initialGrid = null
                } else {
                    val (next, initial, payload) = checkNotNull(incoming)
                    // DetachedVt has no fd: terminal queries in a replay cannot generate input on the new connection.
                    next.feed(payload)
                    next.scroll(0)
                    if (existingVt != null && initial != grid) next.resize(grid)
                    first = checkNotNull(next.frame())
                    val live = next.attach(activeSockets.inputFd())
                    attached = live
                    previous = existingVt
                    nextLive = live
                    initialGrid = initial
                }
                val sync = progress.replayed()
                if (inPlace == null && previous == null && initialGrid != null) grid = initialGrid
                val wasRefreshing = currentLive?.refreshing == true
                val nextRefreshing = if (inPlace == null) false else wasRefreshing
                lifecycle = Lifecycle.Live(
                    sockets = activeSockets,
                    vt = nextLive,
                    refreshing = nextRefreshing,
                    scrolled = currentLive?.scrolled == true,
                )
                committed = true
                clearPathWarningLocked()
                echoMatcher.clear()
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
                if (inPlace == null && wasRefreshing) history.dismiss()
                sync
            } finally {
                if (!committed) {
                    progress.abortReplay()
                    if (mutatedInPlace) {
                        lifecycle = Lifecycle.Connecting(activeSockets)
                        selection.invalidate()
                        reusable?.close()
                    }
                    if (attached != null && (lifecycle as? Lifecycle.Live)?.vt !== attached) attached.close()
                    incoming?.engine?.close()
                }
            }
        }
        // Forward after releasing this terminal's monitor so link-level locking cannot invert.
        committedSync?.let { onCommittedSync(this, it) }
    }

    @Synchronized private fun output(expectedSockets: ScreenTransport, bytes: ByteArray) {
        val state = liveState() ?: return
        if (state.sockets !== expectedSockets) return
        clearPathWarningLocked()
        val live = state.vt
        live.feed(bytes)
        if (recorder?.recording == true) echoMatcher.observe { live.frame() }
        val readyBytes = coalescer.record(bytes.size) { token ->
            synchronized(this) {
                val active = liveState() ?: return@synchronized
                if (active.sockets !== expectedSockets) return@synchronized
                val flushed = coalescer.onTimer(token) ?: return@synchronized
                progress.advance(flushed)
                if (active.vt.isOpen) publish(active.vt, recordPublish = false)
            }
        } ?: return
        progress.advance(readyBytes)
        if (live.isOpen) publish(live, recordPublish = false)
    }

    private fun flushPendingLocked(live: LiveVt? = liveState()?.vt) {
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
        if (liveState() != null && history.observe().value == null) capture() else null

    @Synchronized private fun capture(): ReadingPage? {
        val state = liveState() ?: return null
        flushPendingLocked(state.vt)
        progress.markRead()
        val captured = state.vt.captureHistory(latest.value)
        lifecycle = state.copy(scrolled = captured.scrolled)
        return captured.page
    }

    @Synchronized private fun refresh(): Boolean {
        val state = liveState()
        if (state != null && !state.refreshing) {
            lifecycle = state.copy(refreshing = true)
            deliver { state.sockets.send(byteArrayOf(8, 0, 0, 0, 0)) }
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

    private fun liveState(): Lifecycle.Live? = lifecycle as? Lifecycle.Live

    @Synchronized private fun clearPathWarningLocked() {
        if (pathWarning.value == PathWarning.None) return
        pathWarning.value = PathWarning.None
        recorder?.event(LinkEvent.InboundResumed)
    }

    @Synchronized fun insertDraft(text: String): Boolean {
        if (liveState() == null || !validDraft(text)) return false
        return paste(text)
    }
    override fun resize(grid: Grid) {
        if (grid == this.grid) return
        synchronized(this) {
            val state = liveState() ?: return
            if (grid == this.grid) return
            if (grid.columns !in 2..300 || grid.rows !in 2..150) return
            coalescer.drainPending()?.let(progress::advance)
            this.grid = grid
            selection.invalidate()
            state.vt.resize(grid)
            deliver {
                publish(state.vt)
                state.sockets.send(ByteBuffer.allocate(9).put(3).putInt(4).putShort(grid.columns.toShort()).putShort(grid.rows.toShort()).array())
            }
        }
    }

    @Synchronized override fun send(bytes: ByteArray) {
        val state = liveState() ?: return
        if (preview.observeEnabled().value && !slow.value) {
            flushPendingLocked(state.vt)
            if (state.vt.primary()) preview.input(latest.value, bytes)
        }
        if (recorder?.recording == true) echoMatcher.input({ state.vt.frame() }, bytes)
        deliver { state.vt.send(bytes) }
    }
    @Synchronized override fun key(key: TerminalKey, modifiers: KeyModifiers) {
        preview.clear()
        // Every TerminalKey is a non-printable control or escape sequence; abandon pending
        // printable echo positions so later output cannot match stale cells.
        echoMatcher.clear()
        val state = liveState() ?: return
        deliver { state.vt.key(key, modifiers) }
    }
    override fun captureEdit(write: () -> Unit): () -> Boolean = {
        synchronized(this) {
            if (liveState() == null) false else {
                write()
                liveState() != null
            }
        }
    }

    @Synchronized override fun capturePaste(): PasteTarget? {
        if (liveState() == null) return null
        return PasteTarget { text ->
            synchronized(this) {
                if (liveState() == null) return@synchronized false
                // A write that dropped the link may have sent a prefix. Never report a clean refusal.
                check(paste(text)) { "Paste delivery unconfirmed." }
                true
            }
        }
    }

    @Synchronized override fun paste(text: String): Boolean {
        preview.clear()
        echoMatcher.clear()
        val state = liveState() ?: return false
        deliver { state.vt.send(PtyShell.pastePayload(text, state.vt.bracketedPaste())) }
        return liveState() != null
    }
    @Synchronized override fun scroll(lines: Int) {
        val state = liveState()
        if (state == null) {
            if (lines != 0) offlineScroll.value = true
            return
        }
        coalescer.drainPending()?.let(progress::advance)
        preview.clear()
        state.vt.scroll(lines)
        publish(state.vt)
    }
    @Synchronized override fun repaint() {
        val state = liveState() ?: return
        coalescer.drainPending()?.let(progress::advance)
        publish(state.vt)
    }
    @Synchronized override fun previewHistory(expected: Frame, lines: Int): Frame? {
        val state = liveState() ?: return null
        flushPendingLocked(state.vt)
        if (latest.value !== expected) return null
        return state.vt.moveHistory(expected, lines, commit = false)
    }

    @Synchronized override fun moveHistory(expected: Frame, lines: Int, allowed: () -> Boolean): Frame? {
        if (latest.value !== expected || !allowed()) return null
        val state = liveState()
        if (state == null) {
            if (lines != 0) offlineScroll.value = true
            return null
        }
        flushPendingLocked(state.vt)
        if (latest.value !== expected) return null
        val moved = state.vt.moveHistory(expected, lines) ?: return null
        if (moved !== expected) {
            preview.clear()
            frames++
            latest.value = moved
            selection.observe(moved)
        }
        return latest.value
    }
    @Synchronized override fun scrollAt(lines: Int, x: Float, y: Float) {
        val state = liveState()
        if (state == null || !state.vt.scrollInput(lines, x, y)) scroll(lines)
    }
    @Synchronized override fun tap(x: Float, y: Float, modifiers: KeyModifiers) =
        liveState()?.vt?.tapInput(x, y, modifiers) == true

    override fun resync() = Resync()

    @Synchronized fun offline() {
        dropped(LinkStatus.Offline)
        close()
    }

    @Synchronized override fun close() {
        val current = lifecycle
        if (current is Lifecycle.Closed) return
        val keep = (current as? Lifecycle.Dropped)?.keepReading == true
        lifecycle = Lifecycle.Closed(keep)
        pathWarning.value = PathWarning.None
        echoMatcher.clear()
        coalescer.close()
        selection.invalidate()
        when (current) {
            is Lifecycle.Live -> {
                current.vt.close()
                current.sockets.close()
            }
            is Lifecycle.Connecting -> current.sockets.close()
            is Lifecycle.Dropped -> {
                current.vt?.close()
                current.sockets?.close()
            }
            is Lifecycle.New, is Lifecycle.Closed -> Unit
        }
    }
}

private fun ByteArray.uint32Be(offset: Int): Long {
    var value = 0L
    for (index in 0 until 4) value = (value shl 8) or (this[offset + index].toLong() and 0xff)
    return value
}
