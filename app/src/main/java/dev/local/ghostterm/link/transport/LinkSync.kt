package dev.local.ghostterm.link.transport

import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.Scheduler
import dev.local.ghostterm.core.ThreadTimers
import dev.local.ghostterm.core.Timer
import dev.local.ghostterm.runtime.NativeVtBackend
import dev.local.ghostterm.vt.DetachedVt
import dev.local.ghostterm.vt.LiveVt
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SyncHeader(val flags: Int, val offset: Long, val generation: String, val grid: Grid) {
    val cursorLost: Boolean get() = flags and FLAG_CURSOR_LOST != 0
    val historyTruncated: Boolean get() = flags and FLAG_HISTORY_TRUNCATED != 0
    val hasGap: Boolean get() = flags and FLAG_GAP_MASK != 0

    companion object {
        const val SIZE = 56
        const val FLAG_CURSOR_LOST = 0x01
        const val FLAG_HISTORY_TRUNCATED = 0x02
        const val FLAG_GAP_MASK = FLAG_CURSOR_LOST or FLAG_HISTORY_TRUNCATED

        fun decode(bytes: ByteArray): SyncHeader {
            val input = ByteBuffer.wrap(bytes)
            val flags = input.get().toInt() and 0xFF
            val offset = input.long
            val generation = ByteArray(43).also { input.get(it) }.decodeToString()
            require(offset >= 0 && generation.matches(Regex("[A-Za-z0-9_-]{43}")))
            return SyncHeader(flags, offset, generation, Grid(input.short.toInt(), input.short.toInt()))
        }
    }
}

/**
 * Immutable sync metadata produced when [LinkProgress.replayed] commits a snapshot.
 * Legacy tag-4 snapshots carry no [SyncHeader] and commit no gap metadata.
 */
internal data class CommittedSync(
    val generation: String,
    val offset: Long,
    val flags: Int,
) {
    val cursorLost: Boolean get() = flags and SyncHeader.FLAG_CURSOR_LOST != 0
    val historyTruncated: Boolean get() = flags and SyncHeader.FLAG_HISTORY_TRUNCATED != 0
    val hasGap: Boolean get() = cursorLost || historyTruncated

    companion object {
        fun from(header: SyncHeader): CommittedSync = CommittedSync(
            generation = header.generation,
            offset = header.offset,
            flags = header.flags,
        )
    }
}

/**
 * Single-owner transfer slot for a parked [DetachedVt] between reconnect attempts of one shell.
 *
 * ```
 *   Empty --[park(detached)]--> Holding(engine, cursor) --[take()]--> Empty
 *     ^                            |    ^
 *     +---------[close()]----------+    +--[park() closes & replaces prior engine]
 * ```
 */
internal class ResumeScreen : AutoCloseable {
    private sealed interface Slot {
        data object Empty : Slot
        data class Holding(val engine: DetachedVt, val cursor: SyncHeader) : Slot
    }

    private var slot: Slot = Slot.Empty

    @Synchronized fun park(engine: DetachedVt, current: SyncHeader) {
        check(engine.isOpen) { "Cannot park a consumed DetachedVt" }
        val previous = slot as? Slot.Holding
        check(previous?.engine !== engine) { "DetachedVt is already parked" }
        slot = Slot.Holding(engine, current)
        previous?.engine?.close()
    }

    @Synchronized fun request(id: String): String {
        val held = slot as? Slot.Holding ?: return id
        val c = held.cursor
        return "$id:${c.generation}:${c.offset}:${c.grid.columns}:${c.grid.rows}"
    }

    @Synchronized fun take(next: SyncHeader, length: Int): DetachedVt {
        val saved = checkNotNull(slot as? Slot.Holding) { "No parked screen to resume" }
        val c = saved.cursor
        require(next.generation == c.generation && next.offset - c.offset == length.toLong())
        require(next.grid.columns == c.grid.columns && next.grid.rows == c.grid.rows)
        slot = Slot.Empty
        return saved.engine
    }

    @Synchronized override fun close() {
        val held = slot as? Slot.Holding ?: return
        slot = Slot.Empty
        held.engine.close()
    }
}

internal enum class SelectedPath(val label: String) {
    Unknown("Finding path"), Direct("Direct"), Relay("Relay"), DirectPrivate("Direct · private IP")
}

internal data class LinkMetrics(
    val route: SelectedPath = SelectedPath.Unknown, val ms: Long? = null,
    val direct: Int = 0, val relays: Int = 0, val switches: Int = 0,
    val packets: Long = 0, val lost: Long = 0,
    val sent: Long = 0, val received: Long = 0, val sync: String = "Connecting",
    val local: Long? = null, val server: Long? = null, val gap: Boolean = false,
) {
    fun update(bytes: ByteArray): LinkMetrics {
        val buffer = ByteBuffer.wrap(bytes)
        val path = when (buffer.get().toInt()) {
            1 -> SelectedPath.Direct
            2 -> SelectedPath.Relay
            3 -> SelectedPath.DirectPrivate
            else -> SelectedPath.Unknown
        }
        return copy(route = path, ms = buffer.long.takeIf { path != SelectedPath.Unknown }, sent = buffer.long, received = buffer.long,
            direct = buffer.get().toInt() and 255, relays = buffer.get().toInt() and 255,
            packets = buffer.long, lost = buffer.long,
            switches = switches + if (ms != null && path != route && path != SelectedPath.Unknown) 1 else 0)
    }
}

internal data class IncomingScreen(val engine: DetachedVt, val grid: Grid, val payload: ByteArray)

/**
 * Screen parser sync lifecycle for one remote terminal attempt.
 *
 * ```
 *   Awaiting --[prepare()]--> Replaying(header, syncMode, unread, prior) --[replayed()]--> Live(header)
 *      ^                         |                                                            |  ^   |
 *      +----[abortReplay()]------+----[abortReplay() when prior=Live]-------------------------+  |   |
 *                                                                                                |   |
 *                                  [prepare() on full/delta refresh]-----------------------------+   |
 *                                                                                                    v
 *                                                                                           [park()] -> Frozen
 * ```
 *
 * [Replaying] stages the header, mode label, and pending unread flag without mutating
 * live metrics or unread state until [LinkProgress.replayed] commits the replay.
 */
internal sealed interface ScreenSync {
    data object Awaiting : ScreenSync
    data class Replaying(
        val header: SyncHeader?,
        val syncMode: String,
        val unread: Boolean?,
        val prior: ScreenSync,
    ) : ScreenSync
    data class Live(val header: SyncHeader?) : ScreenSync
    data object Frozen : ScreenSync
}

private const val FRAME_COALESCE_NANOS = 16_000_000L
private const val QUIET_FLUSH_NANOS = 2_000_000L

internal object RemoteFlushTimers : Scheduler {
    private val timers by lazy { ThreadTimers() }
    override fun after(delayMs: Long, action: () -> Unit): Timer = timers.after(delayMs, action)
}

/**
 * Burst output coalescer for a remote screen stream.
 *
 * Keeps interactive output immediate while coalescing network-paced and buffered bursts to ~60 Hz
 * (16 ms) with a 2 ms trailing quiet flush:
 * - First output after an idle gap (>= [intervalNanos]) publishes immediately (0 ms).
 * - Follow-up output within [intervalNanos] enters [State.Pending] and arms a single trailing
 *   timer; if the stream goes quiet for [quietFlushNanos], one quiet flush publishes the tail
 *   without waiting the full 16 ms.
 * - Sustained bursts never stay quiet long enough to trigger repeated quiet flushes, so they
 *   publish at most once per [intervalNanos] (~60 Hz).
 * - Snapshots, control tags, resize, scroll, user actions, stream end, and disconnect drain
 *   pending bytes and cancel any armed timer immediately.
 * - [close] transitions to terminal [State.Closed], cancelling any pending timer and ignoring
 *   late callbacks.
 *
 * ```
 *   Idle(lastPublish, quietFlushed)
 *     |--[record(n) when due]-----------> Idle(now, quietFlushed=false) [publish n]
 *     |--[record(n) when coalescing]----> Pending(n, lastPublish, lastData=now, quietFlushed, timer, token)
 *     |--[markPublished()]--------------> Idle(now, quietFlushed=false)
 *     |--[close()]----------------------> Closed
 *
 *   Pending(bytes, lastPublish, lastData, quietFlushed, timer, token)
 *     |--[record(n) when dt >= 16ms]----> cancel timer -> Idle(now, quietFlushed=false) [publish bytes+n]
 *     |--[record(n) when dt < 16ms]-----> Pending(bytes+n, lastPublish, lastData=now, quietFlushed, timer, token)
 *     |--[onTimer(token) when frame due]-> Idle(now, quietFlushed=false) [publish bytes]
 *     |--[onTimer(token) when quiet due]-> Idle(now, quietFlushed=true)  [publish bytes]
 *     |--[onTimer(token) when not due]---> Pending(..., timer=newTimer, token=newToken)
 *     |--[onTimer(stale token)]----------> unchanged
 *     |--[drainPending() / reset()]------> cancel timer -> Idle(lastPublish, quietFlushed=false)
 *     |--[close()]-----------------------> cancel timer -> Closed
 * ```
 */
internal class OutputCoalescer(
    private val clockNanos: () -> Long = System::nanoTime,
    private val scheduler: Scheduler = RemoteFlushTimers,
    private val intervalNanos: Long = FRAME_COALESCE_NANOS,
    private val quietFlushNanos: Long = QUIET_FLUSH_NANOS,
) {
    private class TimerSlot {
        private var handle: Timer? = null
        private var cancelled = false

        fun attach(timer: Timer) {
            if (cancelled) timer.cancel() else handle = timer
        }

        fun cancel() {
            cancelled = true
            handle?.cancel()
            handle = null
        }
    }

    private sealed interface State {
        data class Idle(
            val lastPublishNanos: Long? = null,
            val quietFlushed: Boolean = false,
        ) : State

        data class Pending(
            val bytes: Long,
            val lastPublishNanos: Long?,
            val lastDataNanos: Long,
            val quietFlushed: Boolean,
            val timer: TimerSlot,
            val token: Long,
            val onTimerFire: (Long) -> Unit,
        ) : State

        data object Closed : State
    }

    private var state: State = State.Idle()
    private var nextToken = 0L

    fun markPublished() {
        val now = clockNanos()
        when (val current = state) {
            State.Closed -> return
            is State.Idle -> state = State.Idle(lastPublishNanos = now, quietFlushed = false)
            is State.Pending -> state = current.copy(lastPublishNanos = now, quietFlushed = false)
        }
    }

    /**
     * Records [byteCount] newly fed output bytes. Returns total bytes to publish immediately, or
     * `null` when coalescing in [State.Pending] with a trailing flush timer armed.
     */
    fun record(byteCount: Int, onTimerFire: (Long) -> Unit): Long? {
        val now = clockNanos()
        return when (val current = state) {
            State.Closed -> null
            is State.Idle -> {
                val lastPublish = current.lastPublishNanos
                if (lastPublish == null || now - lastPublish >= intervalNanos) {
                    state = State.Idle(lastPublishNanos = now, quietFlushed = false)
                    byteCount.toLong()
                } else {
                    armPending(
                        bytes = byteCount.toLong(),
                        lastPublishNanos = lastPublish,
                        lastDataNanos = now,
                        quietFlushed = current.quietFlushed,
                        now = now,
                        onTimerFire = onTimerFire,
                    )
                    null
                }
            }
            is State.Pending -> {
                val total = current.bytes + byteCount
                val lastPublish = current.lastPublishNanos
                if (lastPublish == null || now - lastPublish >= intervalNanos) {
                    current.timer.cancel()
                    state = State.Idle(lastPublishNanos = now, quietFlushed = false)
                    total
                } else {
                    state = current.copy(bytes = total, lastDataNanos = now)
                    null
                }
            }
        }
    }

    /**
     * Handles a trailing flush timer callback for [token]. Returns pending bytes when due, or
     * `null` if [token] is stale, idle/closed, or more data arrived recently and the timer was
     * re-armed for the remaining window.
     */
    fun onTimer(token: Long): Long? {
        val current = state as? State.Pending ?: return null
        if (current.token != token) return null
        val now = clockNanos()
        val lastPublish = current.lastPublishNanos
        if (lastPublish == null || now - lastPublish >= intervalNanos) {
            current.timer.cancel()
            state = State.Idle(lastPublishNanos = now, quietFlushed = false)
            return current.bytes
        }
        if (!current.quietFlushed && now - current.lastDataNanos >= quietFlushNanos) {
            current.timer.cancel()
            state = State.Idle(lastPublishNanos = now, quietFlushed = true)
            return current.bytes
        }
        current.timer.cancel()
        armPending(
            bytes = current.bytes,
            lastPublishNanos = lastPublish,
            lastDataNanos = current.lastDataNanos,
            quietFlushed = current.quietFlushed,
            now = now,
            onTimerFire = current.onTimerFire,
        )
        return null
    }

    fun drainPending(): Long? {
        val current = state as? State.Pending ?: return null
        current.timer.cancel()
        state = State.Idle(lastPublishNanos = current.lastPublishNanos, quietFlushed = false)
        return current.bytes
    }

    fun reset() {
        when (val current = state) {
            State.Closed -> return
            is State.Idle -> state = current.copy(quietFlushed = false)
            is State.Pending -> {
                current.timer.cancel()
                state = State.Idle(lastPublishNanos = current.lastPublishNanos, quietFlushed = false)
            }
        }
    }

    fun close() {
        val current = state
        state = State.Closed
        if (current is State.Pending) current.timer.cancel()
    }

    private fun armPending(
        bytes: Long,
        lastPublishNanos: Long?,
        lastDataNanos: Long,
        quietFlushed: Boolean,
        now: Long,
        onTimerFire: (Long) -> Unit,
    ) {
        val delayMs = nextDelayMs(lastPublishNanos, lastDataNanos, quietFlushed, now)
        val token = ++nextToken
        val slot = TimerSlot()
        state = State.Pending(
            bytes = bytes,
            lastPublishNanos = lastPublishNanos,
            lastDataNanos = lastDataNanos,
            quietFlushed = quietFlushed,
            timer = slot,
            token = token,
            onTimerFire = onTimerFire,
        )
        slot.attach(scheduler.after(delayMs) { onTimerFire(token) })
    }

    private fun nextDelayMs(
        lastPublishNanos: Long?,
        lastDataNanos: Long,
        quietFlushed: Boolean,
        now: Long,
    ): Long {
        val frameLeft = if (lastPublishNanos == null) 0L else intervalNanos - (now - lastPublishNanos)
        val quietLeft = if (!quietFlushed) quietFlushNanos - (now - lastDataNanos) else Long.MAX_VALUE
        val waitNs = minOf(frameLeft, quietLeft)
        if (waitNs <= 0L) return 1L
        return ((waitNs + 999_999L) / 1_000_000L).coerceAtLeast(1L)
    }
}

internal class LinkProgress(
    private val resume: ResumeScreen?,
    private val createEngine: (Int, Int) -> DetachedVt = { columns, rows ->
        DetachedVt.create(columns, rows, NativeVtBackend)
    },
) {
    private var screen: ScreenSync = ScreenSync.Awaiting
    private val cursor get() = (screen as? ScreenSync.Live)?.header

    fun replayed(): CommittedSync? {
        val replay = checkNotNull(screen as? ScreenSync.Replaying)
        screen = ScreenSync.Live(replay.header)
        val header = replay.header
        if (header == null) {
            metrics.value = metrics.value.copy(sync = replay.syncMode)
            return null
        }
        metrics.value = metrics.value.copy(
            sync = replay.syncMode,
            local = header.offset,
            server = header.offset,
            gap = header.hasGap,
        )
        replay.unread?.let { unread.value = it }
        return CommittedSync.from(header)
    }

    fun abortReplay() {
        val replay = screen as? ScreenSync.Replaying ?: return
        screen = replay.prior
    }

    private val metrics = MutableStateFlow(LinkMetrics())
    private val unread = MutableStateFlow(false)
    private val diagnostics = metrics.asStateFlow()
    private val arrivals = unread.asStateFlow()
    fun resumableImages() = cursor?.let { it.flags and 8 != 0 } == true
    fun imageGeneration() = cursor?.takeIf { it.flags and 4 != 0 }?.generation
    fun observeMetrics() = diagnostics
    fun observeUnread() = arrivals
    fun markRead() { unread.value = false }
    fun park(live: LiveVt, grid: Grid): Boolean {
        val current = cursor ?: return false
        if (resume == null) return false
        val parked = live.park()
        var handedOff = false
        try {
            resume.park(parked, current.copy(grid = grid))
            handedOff = true
        } finally {
            if (!handedOff) parked.close()
        }
        screen = ScreenSync.Frozen
        return true
    }

    fun sample(tag: Int, bytes: ByteArray) {
        metrics.value = if (tag == 13) metrics.value.update(bytes)
            else metrics.value.copy(server = ByteBuffer.wrap(bytes).long)
    }

    fun advance(size: Int) = advance(size.toLong())

    fun advance(size: Long) {
        check(screen is ScreenSync.Live)
        val next = cursor?.let { it.copy(offset = it.offset + size) }
        screen = ScreenSync.Live(next)
        val offset = next?.offset
        if (metrics.value.local != offset) {
            metrics.value = metrics.value.copy(local = offset)
        }
        if (!unread.value) {
            unread.value = true
        }
    }

    /**
     * Stages a live-overflow `FULL` frame for in-place reset on an active [LiveVt] when the
     * session is already [ScreenSync.Live] with matching generation and grid dimensions.
     * Returns the raw VT replay payload when eligible (transitioning to [ScreenSync.Replaying]),
     * or `null` without mutating state when a full engine replacement via [prepare] is required.
     */
    fun prepareInPlace(tag: Int, bytes: ByteArray, currentGrid: Grid): ByteArray? {
        if (tag != 11) return null
        val prior = screen as? ScreenSync.Live ?: return null
        val priorHeader = prior.header ?: return null
        val header = SyncHeader.decode(bytes)
        if (!header.cursorLost ||
            header.generation != priorHeader.generation ||
            header.grid.columns != currentGrid.columns ||
            header.grid.rows != currentGrid.rows
        ) {
            return null
        }
        val payload = bytes.copyOfRange(SyncHeader.SIZE, bytes.size)
        resume?.close()
        screen = ScreenSync.Replaying(
            header = header,
            syncMode = "Full screen",
            unread = false,
            prior = prior,
        )
        return payload
    }

    fun prepare(tag: Int, bytes: ByteArray): IncomingScreen {
        val prior = screen
        check(prior == ScreenSync.Awaiting || prior is ScreenSync.Live)
        require(tag == 4 || tag == 11 || tag == 12)
        if (tag == 4) {
            val header = ByteBuffer.wrap(bytes)
            val initial = Grid(header.short.toInt(), header.short.toInt())
            val payload = bytes.copyOfRange(4, bytes.size)
            resume?.close()
            val next = createEngine(initial.columns, initial.rows)
            screen = ScreenSync.Replaying(
                header = null,
                syncMode = "Full screen · legacy host",
                unread = null,
                prior = prior,
            )
            return IncomingScreen(next, initial, payload)
        }
        val delta = tag == 12
        val header = SyncHeader.decode(bytes)
        val payload = bytes.copyOfRange(SyncHeader.SIZE, bytes.size)
        val next = if (delta) checkNotNull(resume).take(header, payload.size) else {
            resume?.close()
            createEngine(header.grid.columns, header.grid.rows)
        }
        val mode = if (delta) "Incremental · ${payload.size} B" else "Full screen"
        screen = ScreenSync.Replaying(
            header = header,
            syncMode = mode,
            unread = delta && payload.isNotEmpty(),
            prior = prior,
        )
        return IncomingScreen(next, header.grid, payload)
    }
}
