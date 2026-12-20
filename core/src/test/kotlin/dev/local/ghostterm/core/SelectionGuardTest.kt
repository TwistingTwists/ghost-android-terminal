package dev.local.ghostterm.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionGuardTest {
    /** In-memory engine mirroring the native selection contract (Clear returns false, bounds take columns). */
    private class Harness(private val rows: Int = 4, private val columns: Int = 8) {
        val lock = Any()
        var generation = 1L
        var start: Pair<Int, Int>? = null
        var end: Pair<Int, Int>? = null
        var text: String? = null
        var accept = true
        var live = true
        var applies = 0
        var clears = 0
        var shown: Frame = frame()

        val gate = GuardedSelection(
            lock = lock,
            onScreen = { if (live) shown else null },
            apply = { column, row, edit -> apply(column, row, edit) },
            applyRange = { range -> applyRange(range) },
            readText = { text },
            publish = ::publish,
        )

        fun frame(selectionStart: Pair<Int, Int>? = start, selectionEnd: Pair<Int, Int>? = end): Frame = Frame(
            rows = List(rows) { List(columns) { Cell("x", 0, 0, 0) } },
            background = 0,
            cursor = null,
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
            scrollBounds = ScrollBounds(0, 0, generation, 0),
        )

        private fun publish() {
            shown = frame()
            gate.observe(shown)
        }

        fun current(): Frame = synchronized(lock) { shown }

        /** An ordinary repaint that keeps the engine anchors. */
        fun repaint() = synchronized(lock) {
            generation++
            shown = frame()
            gate.observe(shown)
        }

        /** A repaint whose content change dropped the anchors. */
        fun loseAnchors() = synchronized(lock) {
            start = null
            end = null
            text = null
            generation++
            shown = frame(null, null)
            gate.observe(shown)
        }

        /** A viewport-only scroll: same cell generation, anchors off screen. */
        fun scrollAway() = synchronized(lock) {
            shown = frame(null, null)
            gate.observe(shown)
        }

        fun scrollBack() = synchronized(lock) {
            shown = frame()
            gate.observe(shown)
        }

        private fun apply(column: Int, row: Int, edit: SelectionEdit): Boolean {
            synchronized(lock) {
                applies++
                if (!accept) return false
                when (edit) {
                    SelectionEdit.Begin -> {
                        start = 0 to row
                        end = columns - 1 to row
                        text = "line$row"
                    }
                    SelectionEdit.MoveStart -> {
                        val anchor = end ?: return false
                        start = column to row
                        text = "start$column,$row->${anchor.first},${anchor.second}"
                    }
                    SelectionEdit.MoveEnd -> {
                        val anchor = start ?: return false
                        end = column to row
                        text = "end$column,$row->${anchor.first},${anchor.second}"
                    }
                    SelectionEdit.AdjustBounds -> {
                        val left = start ?: return false
                        val right = end ?: return false
                        start = column to left.second
                        end = row to right.second
                        text = "bounds$column-$row"
                    }
                    SelectionEdit.Clear -> {
                        clears++
                        start = null
                        end = null
                        text = null
                        generation++
                        return false
                    }
                }
                generation++
                return true
            }
        }

        private fun applyRange(range: CellRange): Boolean = synchronized(lock) {
            applies++
            if (!accept) return false
            start = range.start
            end = range.end
            text = "range${range.start.first},${range.start.second}-${range.end.first},${range.end.second}"
            generation++
            true
        }
    }

    @Test fun beginRejectsStaleFrameAndOutOfBoundsWithoutSuperseding() {
        val h = Harness()
        val first = h.shown
        val token = h.gate.begin(first, 2, 1, null)
        assertNotNull(token)
        val second = h.current()
        assertNotSame(first, second)

        // A replayed or stale frame is refused before it touches the live attempt.
        assertNull(h.gate.begin(first, 0, 0, null))
        assertNull(h.gate.begin(second, -1, 0, null))
        assertNull(h.gate.begin(second, 8, 0, null))
        assertNull(h.gate.begin(second, 0, 4, null))
        assertNull(h.gate.begin(second, 0, 0, CellRange(0 to 0, 9 to 0)))
        assertNull(h.gate.begin(second, 0, 0, CellRange(0 to -1, 1 to 0)))
        assertEquals("line1", h.gate.text(requireNotNull(token)))
        assertTrue(h.gate.edit(token, 4, 2, SelectionEdit.MoveEnd))
    }

    @Test fun rangeBeginEditsAdjustBoundsAndClearOnce() {
        val h = Harness()
        val token = h.gate.begin(h.current(), 0, 0, CellRange(1 to 1, 6 to 1))
        assertNotNull(token)
        assertEquals("range1,1-6,1", h.gate.text(requireNotNull(token)))
        assertTrue(h.gate.edit(token, 0, 2, SelectionEdit.MoveStart))
        assertTrue(h.gate.edit(token, 4, 3, SelectionEdit.MoveEnd))
        assertEquals("end4,3->0,2", h.gate.text(token))
        assertTrue(h.gate.edit(token, 1, 3, SelectionEdit.AdjustBounds))
        assertEquals("bounds1-3", h.gate.text(token))

        h.gate.clear(token)
        assertEquals(1, h.clears)
        assertNull(h.gate.text(token))
        h.gate.clear(token)
        assertEquals(1, h.clears)
        assertFalse(h.gate.edit(token, 0, 0, SelectionEdit.MoveEnd))
        assertEquals(1, h.clears)
    }

    @Test fun newBeginSupersedesAndOldTokenCannotClearOrCopy() {
        val h = Harness()
        val old = h.gate.begin(h.current(), 1, 0, null)
        assertNotNull(old)
        val fresh = h.gate.begin(h.current(), 3, 2, null)
        assertNotNull(fresh)
        assertNotSame(old, fresh)

        assertFalse(h.gate.edit(requireNotNull(old), 0, 1, SelectionEdit.MoveEnd))
        assertNull(h.gate.text(old))
        h.gate.clear(old)
        assertEquals(0, h.clears)
        assertEquals("line2", h.gate.text(requireNotNull(fresh)))
        assertTrue(h.gate.edit(fresh, 5, 3, SelectionEdit.MoveEnd))
    }

    @Test fun ordinaryPaintKeepsAttemptAndLostAnchorsReject() {
        val h = Harness()
        val token = h.gate.begin(h.current(), 1, 1, null)
        assertNotNull(token)
        h.repaint()
        h.repaint()
        assertEquals("line1", h.gate.text(requireNotNull(token)))
        assertTrue(h.gate.edit(token, 2, 2, SelectionEdit.MoveEnd))

        h.loseAnchors()
        assertNull(h.gate.text(token))
        assertFalse(h.gate.edit(token, 3, 2, SelectionEdit.MoveEnd))
        h.gate.clear(token)
        assertEquals(0, h.clears)
    }

    @Test fun viewportOnlyScrollKeepsAttemptUntilContentChanges() {
        val h = Harness()
        val token = h.gate.begin(h.current(), 1, 1, null)
        assertNotNull(token)
        h.scrollAway()
        assertEquals("line1", h.gate.text(requireNotNull(token)))
        h.scrollBack()
        assertTrue(h.gate.edit(token, 2, 2, SelectionEdit.MoveEnd))

        h.scrollAway()
        h.loseAnchors()
        assertNull(h.gate.text(token))
        assertFalse(h.gate.edit(token, 3, 2, SelectionEdit.MoveEnd))
    }

    @Test fun invalidateRejectsReplayResizeAndDisconnect() {
        val h = Harness()
        val old = h.gate.begin(h.current(), 0, 0, null)
        assertNotNull(old)
        h.gate.invalidate()

        assertNull(h.gate.text(requireNotNull(old)))
        assertFalse(h.gate.edit(old, 1, 1, SelectionEdit.MoveEnd))
        h.gate.clear(old)
        assertEquals(0, h.clears)

        val fresh = h.gate.begin(h.current(), 0, 0, null)
        assertNotNull(fresh)
        assertNull(h.gate.text(old))
        assertEquals("line0", h.gate.text(requireNotNull(fresh)))
        assertTrue(h.gate.edit(fresh, 1, 1, SelectionEdit.MoveEnd))
    }

    @Test fun failedBeginLeavesNoSelectionAndSupersedesOldAttempt() {
        val h = Harness()
        val old = h.gate.begin(h.current(), 0, 0, null)
        assertNotNull(old)
        h.accept = false
        assertNull(h.gate.begin(h.current(), 1, 1, null))
        assertNull(h.gate.begin(h.current(), 0, 0, CellRange(0 to 0, 2 to 2)))
        assertNull(h.gate.text(requireNotNull(old)))
        assertFalse(h.gate.edit(old, 0, 0, SelectionEdit.MoveEnd))

        h.accept = true
        val fresh = h.gate.begin(h.current(), 2, 2, null)
        assertNotNull(fresh)
        assertEquals("line2", h.gate.text(requireNotNull(fresh)))
    }

    @Test fun nonLiveSessionRejectsEverything() {
        val h = Harness()
        val token = h.gate.begin(h.current(), 0, 0, null)
        assertNotNull(token)
        h.live = false
        assertNull(h.gate.begin(h.current(), 1, 1, null))
        assertNull(h.gate.text(requireNotNull(token)))
        assertFalse(h.gate.edit(token, 1, 1, SelectionEdit.MoveEnd))
        h.gate.clear(token)
        assertEquals(0, h.clears)

        h.gate.invalidate()
        h.live = true
        assertNull(h.gate.text(token))
    }

    @Test fun editValidatesCoordinatesAndAdjustBoundsOrder() {
        val h = Harness()
        val token = h.gate.begin(h.current(), 0, 0, null)
        assertNotNull(token)
        val before = h.applies
        assertFalse(h.gate.edit(requireNotNull(token), -1, 0, SelectionEdit.MoveStart))
        assertFalse(h.gate.edit(token, 8, 0, SelectionEdit.MoveEnd))
        assertFalse(h.gate.edit(token, 0, 4, SelectionEdit.MoveEnd))
        assertFalse(h.gate.edit(token, 3, 1, SelectionEdit.AdjustBounds))
        assertFalse(h.gate.edit(token, 0, 8, SelectionEdit.AdjustBounds))
        assertEquals(before, h.applies)

        assertTrue(h.gate.edit(token, 0, 0, SelectionEdit.AdjustBounds))
        // Clear ignores coordinates and ends the attempt.
        assertTrue(h.gate.edit(token, 99, 99, SelectionEdit.Clear))
        assertEquals(1, h.clears)
        assertNull(h.gate.text(token))
    }

    @Test fun concurrentBeginsLeaveOneLiveAttempt() {
        val h = Harness()
        val start = CyclicBarrier(8)
        val tokens = java.util.concurrent.ConcurrentLinkedQueue<SelectionToken>()
        val threads = List(8) { index ->
            thread {
                start.await(5, TimeUnit.SECONDS)
                repeat(50) {
                    val token = h.gate.begin(h.current(), index % 8, index % 4, null)
                    if (token != null) {
                        tokens.add(token)
                        return@thread
                    }
                    Thread.yield()
                }
            }
        }
        threads.forEach { it.join(10_000) }
        assertEquals(8, tokens.size)
        assertEquals(8, tokens.toSet().size)
        val live = tokens.count { h.gate.text(it) != null }
        assertEquals(1, live)
    }

    @Test fun delayedClearOfOldAttemptNeverClearsNewerSelection() {
        repeat(100) {
            val h = Harness()
            val old = h.gate.begin(h.current(), 0, 0, null)
            assertNotNull(old)
            val ready = CountDownLatch(1)
            val done = CountDownLatch(1)
            val canceller = thread {
                ready.await(5, TimeUnit.SECONDS)
                h.gate.clear(requireNotNull(old))
                done.countDown()
            }
            ready.countDown()
            val fresh = h.gate.begin(h.current(), 3, 2, null)
            done.await(5, TimeUnit.SECONDS)
            canceller.join(5_000)
            if (fresh != null) {
                assertEquals("line2", h.gate.text(fresh))
                assertTrue(h.gate.edit(fresh, 4, 3, SelectionEdit.MoveEnd))
            } else {
                assertEquals(1, h.clears)
            }
        }
    }

}
