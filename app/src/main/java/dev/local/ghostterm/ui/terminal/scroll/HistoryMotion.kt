package dev.local.ghostterm.ui.terminal.scroll

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.ScrollBounds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Stable for the lifetime of a terminal binding. Moving history can never send application input. */
internal class HistoryScroll(
    val current: () -> Frame,
    val preview: ((Frame, Int) -> Frame?)? = null,
    val move: (Frame, Int, () -> Boolean) -> Frame?,
)

/**
 * One UI-owned camera. Positive distance looks further down the history.
 *
 * ```
 * Idle --[drag]--> Moving --[release / fling ends]--> Settling --> Idle
 *                    ^   |                                |
 *                    |   +--[contact]--> Held <-----------+
 *                    +-------[drag]-------+--[release]--> Settling
 * Any --[cancel, stale owner, failure]--> Idle
 *
 * Ready --[row needed]--> Crossing --[reply or one retry]--> Ready
 *                             +--[contact]--> Interrupted --[reply]--> Ready
 * ```
 *
 * The window covers fractional motion using one outgoing row and a bounded
 * preview. A crossing can publish before its continuation. On contact, keep
 * the window intact and account for that commit in the next requested move.
 *
 * A difference between two frames uses [ScrollBounds.position], so pruning that
 * leaves the rows in place keeps the motion. A bound inside one frame uses the
 * offset. A window whose rows were pruned, or that belongs to an older epoch,
 * sits below the latest origin and cancels.
 */
internal class HistoryMotion(
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher,
    private val show: (Frame) -> Unit,
    private val invalidate: () -> Unit,
) {
    private enum class Phase { Moving, Held, Settling }

    // Keep the worker slot until the lock holder replies. Revocation can win
    // before the lock check, or race a successful commit already in progress.
    private class Crossing(val before: Frame, val drift: Int, val retry: Boolean) {
        lateinit var job: Job
        @Volatile var interrupted = false
    }

    private class Window(
        val frame: Frame,
        previous: Frame? = null,
        delta: Int = 0,
        preview: Frame? = null,
    ) {
        val bounds = checkNotNull(frame.scrollBounds)
        val ahead = preview?.takeIf {
            it.rows.size == frame.rows.size && it.scrollBounds?.generation == bounds.generation
        }
        private val below = delta < 0
        val edge: List<Cell>? = previous?.takeIf { it.scrollBounds?.generation == bounds.generation }
            ?.rows?.let { it.getOrNull(if (below) it.size + delta else delta - 1) }

        fun covers(fraction: Float): Boolean {
            val covered = if (below) fraction else -fraction
            return edge != null && covered >= 0f && covered <= 1f
        }

        fun shift(distance: Float, height: Int): Float {
            val delta = (ahead?.scrollBounds?.offset ?: bounds.offset) - bounds.offset
            val top = maxOf(-delta, if (edge != null && !below) 1 else 0)
            val bottom = maxOf(delta, if (edge != null && below) 1 else 0)
            return -distance.coerceIn(-top.toFloat() * height, bottom.toFloat() * height)
        }
    }

    private class Motion(val source: HistoryScroll, var window: Window, val height: Int) {
        var phase = Phase.Moving
        var crossing: Crossing? = null
        // Native position can differ from the displayed window only after an interrupted commit.
        var committed: ScrollBounds = window.bounds
        val displaced get() = committed.position != window.bounds.position
        var distance = 0f
        var stride = 1

        fun readAhead(lines: Int): Int = when {
            phase == Phase.Settling || source.preview == null -> 0
            lines < 0 -> -stride
            else -> stride
        }

        fun sameGrid(next: Frame) = next.scrollBounds != null &&
            window.frame.rows.size == next.rows.size && window.frame.rows.first().size == next.rows.first().size

        fun compatible(next: Frame): Boolean {
            val new = next.scrollBounds ?: return false
            return sameGrid(next) && (new.position == committed.position ||
                committed.offset == committed.maxOffset && new.offset == new.maxOffset)
        }

        /** The displayed rows still exist in [latest]'s history, in the same epoch. */
        fun retained(latest: Frame) = window.bounds.position >= checkNotNull(latest.scrollBounds).origin

        fun clamp() {
            val bounds = window.bounds
            val limit = window.frame.rows.size.toFloat() * height
            distance = distance.coerceIn(
                maxOf(-limit, -bounds.offset.toFloat() * height),
                minOf(limit, (bounds.maxOffset - bounds.offset).toFloat() * height),
            )
        }

        fun lines(): Int {
            val fraction = distance / height
            if (phase == Phase.Settling) return fraction.roundToInt()
            if (window.covers(fraction)) return 0
            return (if (fraction < 0) floor(fraction) else ceil(fraction)).toInt()
        }
    }

    private var motion: Motion? = null
    val active get() = motion != null
    val translationY get() = motion?.let { it.window.shift(it.distance, it.height) } ?: 0f
    val edge get() = motion?.window?.edge
    val preview get() = motion?.window?.ahead

    fun start(source: HistoryScroll, rowHeight: Int) {
        cancel()
        val frame = source.current()
        if (frame.scrollBounds != null && frame.rows.isNotEmpty() && rowHeight > 0) {
            motion = Motion(source, Window(frame), rowHeight)
        }
    }

    fun hold() {
        val state = motion ?: return
        state.crossing?.interrupted = true
        state.phase = Phase.Held
        // A fast fling may have requested more travel than we could draw.
        state.distance = -translationY
    }

    fun move(pixels: Float): Boolean {
        val state = motion ?: return false
        if (state.phase == Phase.Settling || !pixels.isFinite()) return false
        state.stride = ceil(abs(pixels) / state.height).toInt().coerceIn(1, minOf(3, state.window.frame.rows.size))
        val before = state.distance
        state.distance += pixels
        state.clamp()
        if (before == state.distance) return false
        state.phase = Phase.Moving
        advance(state)
        return true
    }

    // Fit the natural trajectory to a cell boundary so the last animation frame
    // does not jump backwards by up to half a row when returning to the live grid.
    fun alignedTravel(projected: Int): Float {
        val state = motion ?: return 0f
        val final = (state.distance + projected) / state.height
        return final.roundToInt().toFloat() * state.height - state.distance
    }

    fun settle() {
        val state = motion ?: return
        state.phase = Phase.Settling
        advance(state)
    }

    fun cancel() {
        val state = motion ?: return
        clear(state)
        val latest = state.source.current()
        if (latest !== state.window.frame) show(latest)
    }

    private fun clear(state: Motion) {
        motion = null
        state.crossing?.job?.cancel()
        invalidate()
    }

    /** A StateFlow emission can reach Compose before or after the move's continuation. */
    fun accept(source: HistoryScroll?, frame: Frame?): Boolean {
        val state = motion ?: return true
        if (source !== state.source || frame == null || !state.sameGrid(frame)) {
            clear(state)
            return true
        }
        if (source.current() !== frame) return false
        if (state.crossing != null) return false
        if (!state.compatible(frame)) {
            clear(state)
            return true
        }
        if (frame === state.window.frame) return true
        // Preserve one generation of rows until the next crossing or release.
        if (state.phase == Phase.Held || state.displaced || edge != null || preview != null) return false
        state.window = Window(frame)
        state.committed = state.window.bounds
        return true
    }

    private fun advance(state: Motion, retry: Boolean = false) {
        if (state.phase == Phase.Held) return
        invalidate()
        if (state.crossing != null) return
        val target = state.lines()
        if (target == 0 && state.phase == Phase.Moving) return
        if (target == 0 && !state.displaced) return cancel()
        val before = state.source.current()
        if (!state.compatible(before) || !state.retained(before)) return cancel()
        // An interrupted commit or a partially exposed edge can leave the VT at
        // live while the displayed target is still in history. Include new output.
        val drift = (checkNotNull(before.scrollBounds).position - state.window.bounds.position).toInt()
        val lines = target - drift
        if (lines == 0) return present(state, state.window.frame, before, target, null)
        val lookahead = state.readAhead(target)
        val attempt = Crossing(before, drift, retry)
        attempt.job = scope.launch(start = CoroutineStart.LAZY) {
            var prediction: Frame? = null
            val after = withContext(worker) {
                val result = state.source.move(before, lines) { isActive && !attempt.interrupted }
                if (lookahead != 0 && result != null && isActive && !attempt.interrupted) {
                    prediction = state.source.preview?.invoke(result, lookahead)
                }
                result
            }
            if (motion !== state || state.crossing !== attempt) return@launch
            state.crossing = null
            complete(state, attempt, after, prediction)
        }
        state.crossing = attempt
        attempt.job.start()
    }

    private fun complete(state: Motion, attempt: Crossing, after: Frame?, prediction: Frame?) {
        val latest = state.source.current()
        val before = attempt.before
        val old = checkNotNull(before.scrollBounds)
        val moved = after?.scrollBounds
        if (moved != null) state.committed = moved
        if (!state.compatible(latest) || !state.retained(latest)) return cancel()
        if (attempt.interrupted) return advance(state)
        if (after == null) {
            if (latest === before || attempt.retry) return cancel()
            return advance(state, retry = true)
        }
        if (moved == null || !state.sameGrid(after) || moved.offset == old.offset) return cancel()
        val previous = if (attempt.drift == 0) before else state.window.frame
        present(state, previous, after, attempt.drift + (moved.offset - old.offset), prediction)
    }

    private fun present(state: Motion, previous: Frame, frame: Frame, delta: Int, prediction: Frame?) {
        state.distance -= delta * state.height
        state.window = Window(frame, previous, delta, prediction)
        state.committed = state.window.bounds
        state.clamp()
        show(frame)
        if (state.window.edge == null && state.phase == Phase.Moving) return
        advance(state)
    }
}
