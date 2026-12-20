package dev.local.ghostterm.ui.terminal

import android.view.MotionEvent
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.ScrollBounds
import dev.local.ghostterm.ui.terminal.scroll.HistoryScroll
import dev.local.ghostterm.ui.terminal.scroll.TouchScroll
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
                scroll.close()
                scroll.down(false)
                drag(40f)
                assertTrue(ticks.isEmpty())
                scroll.attach()
                scroll.down(false)
                drag(39f)
                drag(45f)
                drag(-44f)
                assertFalse(scroll.fling(3000f))
                scroll.up()
                drag(100f)
                assertEquals(listOf(2, -1), ticks)
            } finally {
                scroll.close()
                start.recycle()
            }
        }
    }

    @Test fun localContactStopsInertiaButKeepsTheDrawnFractionUntilTheNextDrag() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val presented = CountDownLatch(1)
        val start = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        var frame = Frame(listOf(listOf(Cell("a", 0, 0, 0))), 0, null, scrollBounds = ScrollBounds(5, 10, generation = 0, origin = 0))
        val source = HistoryScroll({ frame }) { _, _, allowed ->
            if (allowed()) frame.copy(scrollBounds = ScrollBounds(4, 10, generation = 0, origin = 0)).also { frame = it } else null
        }
        lateinit var scroll: TouchScroll
        fun drag(dy: Float) = scroll.drag(dy, 40, source, start) { _, _, _ -> fail("Unexpected wheel input") }
        try {
            runner.runOnMainSync {
                scroll = TouchScroll(View(runner.targetContext)) { presented.countDown() }
                scroll.down(true)
                drag(-5f)
            }
            assertTrue(presented.await(2, TimeUnit.SECONDS))
            runner.runOnMainSync {
                assertEquals(-35f, scroll.translationY, 0f)
                assertTrue(scroll.fling(3000f))
                scroll.up()
                scroll.down(true)
                assertTrue(scroll.consumesTap)
                scroll.run()
                assertEquals(-35f, scroll.translationY, 0f)
                assertEquals("a", scroll.edge?.single()?.text)
                drag(1f)
                assertEquals(-36f, scroll.translationY, 0f)
                scroll.stop()
                assertEquals(0f, scroll.translationY, 0f)
                assertNull(scroll.edge)
            }
        } finally {
            runner.runOnMainSync { scroll.close() }
            start.recycle()
        }
    }

    @Test fun touchingMovingHistoryConsumesTheTapAndCancelsThePendingFrameCallback() {
        val runner = InstrumentationRegistry.getInstrumentation()
        runner.runOnMainSync {
            val scroll = TouchScroll(View(runner.targetContext)) { fail("Stale result") }
            val start = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
            val frame = Frame(listOf(listOf(Cell("a", 0, 0, 0))), 0, null, scrollBounds = ScrollBounds(0, 10, generation = 0, origin = 0))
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
                scroll.close()
                start.recycle()
            }
        }
    }
}
