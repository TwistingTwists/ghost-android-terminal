package dev.local.ghostterm.ui.terminal

import android.view.MotionEvent
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.ScrollBounds
import dev.local.ghostterm.ui.terminal.scroll.HistoryScroll
import dev.local.ghostterm.ui.terminal.scroll.TouchScroll
import org.junit.Assert.*
import org.junit.Test

class TouchScrollTest {
    @Test fun applicationReceivesOnlyWholeTicksAtOriginalPointAndNeverInertia() {
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.runOnMainSync {
            val scroll = TouchScroll(View(runner.targetContext)) { fail("No local movement") }
            val start = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 70f, 80f, 0)
            val ticks = mutableListOf<Int>()
            fun drag(dy: Float) = scroll.drag(dy, 40, null, start) { lines, x, y ->
                assertEquals(70f, x, 0f)
                assertEquals(80f, y, 0f)
                ticks.add(lines)
            }
            try {
                scroll.down(false)
                drag(39f)
                assertTrue(ticks.isEmpty())
                drag(45f)
                drag(-44f)
                assertFalse(scroll.fling(3000f))
                scroll.up()
                drag(100f)
                assertEquals(listOf(2, -1), ticks)
            } finally {
                scroll.stop()
                start.recycle()
            }
        }
    }

    @Test fun touchingMovingHistoryConsumesTheTapAndCancelsThePendingFrameCallback() {
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.runOnMainSync {
            val scroll = TouchScroll(View(runner.targetContext)) { fail("Stale result") }
            val start = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
            val frame = Frame(listOf(listOf(Cell("a", 0, 0, 0))), 0, null, scrollBounds = ScrollBounds(0, 10))
            val source = HistoryScroll({ frame }) { _, _, _ -> null }
            try {
                scroll.down(true)
                scroll.drag(5f, 40, source, start) { _, _, _ -> fail("Must not send input") }
                assertTrue(scroll.fling(-3000f))
                scroll.up()
                scroll.down(false)
                assertTrue(scroll.consumesTap)
                scroll.run()
                var ticks = 0
                scroll.drag(40f, 40, null, start) { lines, _, _ -> ticks += lines }
                assertEquals(1, ticks)
                assertEquals(0f, scroll.translationY, 0f)
                assertNull(scroll.edge)
            } finally {
                scroll.stop()
                start.recycle()
            }
        }
    }
}
