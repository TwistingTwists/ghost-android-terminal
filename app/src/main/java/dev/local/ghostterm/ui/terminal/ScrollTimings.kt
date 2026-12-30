package dev.local.ghostterm.ui.terminal

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Log

/**
 * Pure frame-timing accumulator for [ScrollTimings].
 *
 * ```
 * Idle --[start(t)]--> Measuring(t, window=null) --[finish(now)]--> BetweenDraws(SampleWindow(now))
 * BetweenDraws(w) --[start(t)]--> Measuring(t, w) --[finish(now)]--> BetweenDraws(w' or reset)
 * ```
 *
 * Avoids `0L` nanoTime sentinels so negative/near-zero clocks and unmatched `finish()` calls
 * never corrupt the rolling window.
 */
internal class ScrollTimingSampler {
    private data class SampleWindow(
        val startNs: Long,
        val drawn: Int = 0,
        val totalRows: Int = 0,
        val reusedRows: Int = 0,
        val costNs: Long = 0L,
    )

    private sealed interface State {
        data object Idle : State
        data class Measuring(val drawStartNs: Long, val window: SampleWindow?) : State
        data class BetweenDraws(val window: SampleWindow) : State
    }

    private var state: State = State.Idle
    var label: String = INITIAL_LABEL
        private set

    fun start(nowNs: Long) {
        val window = when (val current = state) {
            State.Idle -> null
            is State.Measuring -> current.window
            is State.BetweenDraws -> current.window
        }
        state = State.Measuring(drawStartNs = nowNs, window = window)
    }

    fun finish(nowNs: Long, reused: Int, rows: Int): String {
        val active = state as? State.Measuring ?: return label
        val window = active.window
        if (window == null || nowNs - window.startNs > WINDOW_STALE_NS) {
            state = State.BetweenDraws(SampleWindow(startNs = nowNs))
            return label
        }
        val elapsed = nowNs - window.startNs
        val next = SampleWindow(
            startNs = window.startNs,
            drawn = window.drawn + 1,
            totalRows = window.totalRows + rows,
            reusedRows = window.reusedRows + reused,
            costNs = window.costNs + (nowNs - active.drawStartNs),
        )
        state = if (elapsed >= WINDOW_REPORT_NS) {
            val rate = next.drawn * 1_000_000_000L / elapsed
            val percent = 100 * next.reusedRows / next.totalRows.coerceAtLeast(1)
            label = "$rate draws/s   ${next.costNs / next.drawn / 1000} µs/draw   $percent% rows reused"
            State.BetweenDraws(SampleWindow(startNs = nowNs))
        } else {
            State.BetweenDraws(next)
        }
        return label
    }

    companion object {
        const val INITIAL_LABEL = "Scroll statistics"
        const val WINDOW_REPORT_NS = 500_000_000L
        const val WINDOW_STALE_NS = 1_000_000_000L
    }
}

/** Opt-in debug overlay. Reports view draws, not GPU presentation or input latency. */
internal class ScrollTimings private constructor(scale: Float) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12 * scale }
    private val sampler = ScrollTimingSampler()

    fun start() {
        sampler.start(System.nanoTime())
    }

    fun finish(canvas: Canvas, reused: Int, rows: Int) {
        val label = sampler.finish(System.nanoTime(), reused, rows)
        ink.color = 0xdd101214.toInt()
        canvas.drawRect(0f, 0f, ink.measureText(label) + 20, 2 * ink.textSize, ink)
        ink.color = 0xffffd599.toInt()
        canvas.drawText(label, 10f, 1.4f * ink.textSize, ink)
    }

    companion object {
        fun create(context: Context): ScrollTimings? {
            if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0 ||
                !Log.isLoggable("GhostScroll", Log.DEBUG)) return null
            return ScrollTimings(context.resources.displayMetrics.density)
        }
    }
}
