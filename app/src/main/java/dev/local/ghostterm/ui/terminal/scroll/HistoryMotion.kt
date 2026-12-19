package dev.local.ghostterm.ui.terminal.scroll

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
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
 * Idle --[first drag]--> Moving --[release or fling ends]--> Settling --> Idle
 *                           |                                     |
 *                           +--[row needed]--> pending move <------+
 *                           |                      |
 *                           +<--[same gesture]-----+
 * Any --[cancel, stale owner, failure]--> Idle
 * ```
 *
 * Advance to the row just beyond the target. The outgoing row fills the exposed
 * edge until the finger crosses another row. During a move only distance changes.
 * A canceled job cannot commit after waiting on the session lock.
 */
internal class HistoryMotion(
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher,
    private val show: (Frame) -> Unit,
    private val invalidate: () -> Unit,
) {
    private class Motion(val source: HistoryScroll, var frame: Frame, val height: Int) {
        var distance = 0f
        var settling = false
        var pending: Job? = null
        var deferred = false
        var retried = false
        var edge: List<Cell>? = null
        var edgeBelow = false
        var ahead: Frame? = null
        var stride = 1

        // Read only as far as one more motion sample. Retain one immutable preview
        // across the asynchronous crossing without publishing a speculative VT offset.
        fun readAhead(lines: Int): Int = when {
            settling || source.preview == null -> 0
            lines < 0 -> -stride
            else -> stride
        }

        fun compatible(next: Frame): Boolean {
            val old = checkNotNull(frame.scrollBounds)
            val new = next.scrollBounds ?: return false
            return frame.rows.size == next.rows.size && frame.rows.first().size == next.rows.first().size &&
                (new.offset == old.offset || old.offset == old.maxOffset && new.offset == new.maxOffset)
        }

        fun clamp() {
            val bounds = checkNotNull(frame.scrollBounds)
            val limit = frame.rows.size.toFloat() * height
            distance = distance.coerceIn(
                maxOf(-limit, -bounds.offset.toFloat() * height),
                minOf(limit, (bounds.maxOffset - bounds.offset).toFloat() * height),
            )
        }

        fun lines(): Int {
            val fraction = distance / height
            if (settling) return fraction.roundToInt()
            if (edge != null) {
                val covered = if (edgeBelow) fraction else -fraction
                if (covered >= 0f && covered <= 1f) return 0
            }
            return (if (fraction < 0) floor(fraction) else ceil(fraction)).toInt()
        }

        fun shift(): Float {
            val preview = ahead?.scrollBounds
            val delta = if (preview == null) 0 else preview.offset - checkNotNull(frame.scrollBounds).offset
            val above = maxOf(-delta, if (edge != null && !edgeBelow) 1 else 0)
            val below = maxOf(delta, if (edge != null && edgeBelow) 1 else 0)
            return -distance.coerceIn(-above.toFloat() * height, below.toFloat() * height)
        }
    }

    private var motion: Motion? = null
    val active get() = motion != null
    val translationY get() = motion?.shift() ?: 0f
    val edge get() = motion?.edge
    val preview get() = motion?.ahead

    fun start(source: HistoryScroll, rowHeight: Int) {
        cancel()
        val frame = source.current()
        if (frame.scrollBounds != null && frame.rows.isNotEmpty()) motion = Motion(source, frame, rowHeight)
    }

    fun move(pixels: Float): Boolean {
        val state = motion ?: return false
        if (state.settling || !pixels.isFinite()) return false
        state.retried = false
        state.stride = ceil(abs(pixels) / state.height).toInt().coerceIn(1, minOf(3, state.frame.rows.size))
        val before = state.distance
        state.distance += pixels
        state.clamp()
        if (before == state.distance) return false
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
        state.settling = true
        advance(state)
    }

    fun cancel() {
        val state = motion ?: return
        motion = null
        state.pending?.cancel()
        if (state.deferred) show(state.source.current())
        invalidate()
    }

    /** A StateFlow emission can reach Compose before or after the move's continuation. */
    fun accept(source: HistoryScroll?, frame: Frame?): Boolean {
        val state = motion ?: return true
        if (source !== state.source || frame?.scrollBounds == null || frame.rows.size != state.frame.rows.size) {
            cancel()
            return true
        }
        if (source.current() !== frame) return false
        if (state.pending != null) {
            state.deferred = true
            return false
        }
        if (frame !== state.frame) {
            if (!state.compatible(frame)) cancel()
            else if (state.edge != null) {
                // Keep the exposed edge and its frame together across output. Use the
                // newest compatible generation on the next row crossing or release.
                state.deferred = true
                return false
            } else {
                state.frame = frame
                state.ahead = null
            }
        }
        return true
    }

    private fun advance(state: Motion) {
        val lines = state.lines()
        if (lines == 0 && state.settling && state.pending == null) return cancel()
        invalidate()
        if (state.pending != null || lines == 0) return
        val before = state.source.current()
        if (!state.compatible(before)) {
            cancel()
            show(before)
            return
        }
        val lookahead = state.readAhead(lines)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var prediction: Frame? = null
            val after = withContext(worker) {
                val result = state.source.move(before, lines) { isActive }
                if (lookahead != 0 && result != null && isActive) {
                    prediction = state.source.preview?.invoke(result, lookahead)
                }
                result
            }
            if (motion !== state) return@launch
            state.pending = null
            state.deferred = false
            state.ahead = prediction?.takeIf {
                after != null && it.rows.size == after.rows.size &&
                    it.scrollBounds?.generation == after.scrollBounds?.generation
            }
            complete(state, before, after)
        }
        state.pending = job
        job.start()
    }

    private fun complete(state: Motion, before: Frame, after: Frame?) {
        val latest = state.source.current()
        if (latest.scrollBounds == null || latest.rows.size != before.rows.size) {
            cancel()
            show(latest)
            return
        }
        val old = checkNotNull(before.scrollBounds)
        val moved = after?.scrollBounds
        val delta = (moved?.offset ?: old.offset) - old.offset
        val failed = if (after == null) latest === before || state.retried || !state.compatible(latest) else delta == 0
        if (failed) {
            cancel()
            show(latest)
            return
        }
        state.retried = after == null
        state.distance -= delta * state.height
        state.frame = after ?: latest
        if (!state.compatible(latest)) {
            cancel()
            show(latest)
            return
        }
        state.clamp()
        state.edgeBelow = delta < 0
        state.edge = if (moved?.generation == old.generation) {
            before.rows.getOrNull(if (delta < 0) before.rows.size + delta else delta - 1)
        } else null
        state.deferred = latest !== state.frame
        show(state.frame)
        if (after != null && state.edge == null && !state.settling) return
        advance(state)
    }
}
