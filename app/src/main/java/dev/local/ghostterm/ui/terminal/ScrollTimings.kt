package dev.local.ghostterm.ui.terminal

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Log

/** Opt-in debug overlay. Reports view draws, not GPU presentation or input latency. */
internal class ScrollTimings private constructor(scale: Float) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12 * scale }
    private var started = 0L
    private var window = 0L
    private var drawn = 0
    private var total = 0
    private var hits = 0
    private var cost = 0L
    private var label = "Scroll statistics"

    fun start() {
        started = System.nanoTime()
    }

    fun finish(canvas: Canvas, reused: Int, rows: Int) {
        val now = System.nanoTime()
        val elapsed = now - window
        if (elapsed > 1_000_000_000L) {
            reset(now)
        } else {
            cost += now - started
            drawn++
            total += rows
            hits += reused
            if (elapsed >= 500_000_000L) {
                val rate = drawn * 1_000_000_000L / elapsed
                val percent = 100 * hits / total.coerceAtLeast(1)
                label = "$rate draws/s   ${cost / drawn / 1000} µs/draw   $percent% rows reused"
                reset(now)
            }
        }
        ink.color = 0xdd101214.toInt()
        canvas.drawRect(0f, 0f, ink.measureText(label) + 20, 2 * ink.textSize, ink)
        ink.color = 0xffffd599.toInt()
        canvas.drawText(label, 10f, 1.4f * ink.textSize, ink)
    }

    private fun reset(now: Long) {
        window = now
        cost = 0
        drawn = 0
        hits = 0
        total = 0
    }

    companion object {
        fun create(context: Context): ScrollTimings? {
            if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0 ||
                !Log.isLoggable("GhostScroll", Log.DEBUG)) return null
            return ScrollTimings(context.resources.displayMetrics.density)
        }
    }
}
