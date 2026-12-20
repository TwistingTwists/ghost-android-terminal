package dev.local.ghostterm.core

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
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
        var onApply: (SelectionEdit) -> Unit = {}
        var onPublish: () -> Unit = {}
        var shown: Frame = frame()

        val gate = GuardedSelection(
            lock = lock,
            onScreen = { if (live) shown else null },
            apply = { column, row, edit -> apply(column, row, edit) },
            applyRange = { range -> applyRange(range) },
            readText = { text },
            publish = ::publish,
            adjustBounds = { left, right -> adjust(left, right) },
        )

        fun frame(
            selectionStart: Pair<Int, Int>? = start,
            selectionEnd: Pair<Int, Int>? = end,
            hasSelection: Boolean = selectionStart != null || selectionEnd != null,
            selectionColumns: IntRange? = null,
            scrollGeneration: Long = generation,
        ): Frame = Frame(
            rows = List(rows) { List(columns) { Cell("x", 0, 0, 0) } },
            background = 0,
            cursor = null,
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
            scrollBounds = ScrollBounds(0, 0, scrollGeneration, 0),
            hasSelection = hasSelection,
            selectionColumns = selectionColumns,
        )

        private fun publish() {
            onPublish()
            shown = frame()
        }

        fun current(): Frame = synchronized(lock) { shown }

        fun observeRaw(frame: Frame) = synchronized(lock) {
            shown = frame
            gate.observe(shown)
        }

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
            shown = frame(null, null, hasSelection = true)
            gate.observe(shown)
        }

        fun scrollBack() = synchronized(lock) {
            shown = frame()
            gate.observe(shown)
        }

        private fun apply(column: Int, row: Int, edit: SelectionEdit): Boolean {
            synchronized(lock) {
                applies++
                onApply(edit)
                if (!accept && edit != SelectionEdit.Clear) return false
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

        private fun adjust(left: Int, right: Int): Boolean = synchronized(lock) {
            applies++
            if (!accept) return false
            val first = start ?: return false
            val last = end ?: return false
            start = left to first.second
            end = right to last.second
            text = "bounds$left-$right"
            generation++
            true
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
        val token = requireNotNull(h.gate.begin(first, 2, 1, null))
        assertTrue(token.isActive)
        val second = h.current()
        assertNotSame(first, second)

        // A replayed or stale frame is refused before it touches the live attempt.
        assertNull(h.gate.begin(first, 0, 0, null))
        assertNull(h.gate.begin(second, -1, 0, null))
        assertNull(h.gate.begin(second, 8, 0, null))
        assertNull(h.gate.begin(second, 0, 4, null))
        assertNull(h.gate.begin(second, 0, 0, CellRange(0 to 0, 9 to 0)))
        assertNull(h.gate.begin(second, 0, 0, CellRange(0 to -1, 1 to 0)))
        assertTrue(token.isActive)
        assertEquals("line1", h.gate.text(token))
        assertTrue(h.gate.edit(token, 4, 2, SelectionEdit.MoveEnd))
    }

    @Test fun rangeBeginEditsAdjustBoundsAndClearOnce() {
        val h = Harness()
        val token = requireNotNull(h.gate.begin(h.current(), 0, 0, CellRange(1 to 1, 6 to 1)))
        assertTrue(token.isActive)
        assertEquals("range1,1-6,1", h.gate.text(token))
        assertTrue(h.gate.edit(token, 0, 2, SelectionEdit.MoveStart))
        assertTrue(h.gate.edit(token, 4, 3, SelectionEdit.MoveEnd))
        assertEquals("end4,3->0,2", h.gate.text(token))
        assertTrue(h.gate.adjustBounds(token, 1, 3))
        assertEquals("bounds1-3", h.gate.text(token))

        h.gate.clear(token)
        assertFalse(token.isActive)
        assertEquals(1, h.clears)
        assertNull(h.gate.text(token))
        h.gate.clear(token)
        assertEquals(1, h.clears)
        assertFalse(h.gate.edit(token, 0, 0, SelectionEdit.MoveEnd))
        assertEquals(1, h.clears)
    }

    @Test fun newBeginSupersedesAndOldTokenCannotClearOrCopy() {
        val h = Harness()
        val old = requireNotNull(h.gate.begin(h.current(), 1, 0, null))
        val fresh = requireNotNull(h.gate.begin(h.current(), 3, 2, null))
        assertNotSame(old, fresh)
        assertFalse(old.isActive)
        assertTrue(fresh.isActive)

        assertFalse(h.gate.edit(old, 0, 1, SelectionEdit.MoveEnd))
        assertFalse(h.gate.adjustBounds(old, 0, 2))
        assertNull(h.gate.text(old))
        h.gate.clear(old)
        assertEquals(0, h.clears)
        assertEquals("line2", h.gate.text(fresh))
        assertTrue(h.gate.edit(fresh, 5, 3, SelectionEdit.MoveEnd))
        assertTrue(h.gate.adjustBounds(fresh, 1, 2))
    }

    @Test fun ordinaryPaintKeepsAttemptAndLostAnchorsReject() {
        val h = Harness()
        val token = requireNotNull(h.gate.begin(h.current(), 1, 1, null))
        h.repaint()
        h.repaint()
        assertTrue(token.isActive)
        assertEquals("line1", h.gate.text(token))
        assertTrue(h.gate.edit(token, 2, 2, SelectionEdit.MoveEnd))

        h.loseAnchors()
        assertFalse(token.isActive)
        assertNull(h.gate.text(token))
        assertFalse(h.gate.edit(token, 3, 2, SelectionEdit.MoveEnd))
        h.gate.clear(token)
        assertEquals(0, h.clears)
    }

    @Test fun explicitHasSelectionControlsOffscreenValidity() {
        val h = Harness()
        val token = requireNotNull(h.gate.begin(h.current(), 1, 1, null))
        val generation = h.generation + 1
        // Native decode can report a selection with both endpoints above the viewport.
        h.observeRaw(h.frame(selectionStart = null, selectionEnd = null, hasSelection = true, scrollGeneration = generation))
        assertTrue(token.isActive)
        assertEquals("line1", h.gate.text(token))

        // Explicit false ends the attempt even if an endpoint were still present.
        h.observeRaw(
            h.frame(
                selectionStart = 0 to 0,
                selectionEnd = 1 to 0,
                hasSelection = false,
                scrollGeneration = generation,
            ),
        )
        assertFalse(token.isActive)
        assertNull(h.gate.text(token))
    }

    @Test fun frameDerivesHasSelectionAndCarriesSelectionColumns() {
        val cells = listOf(listOf(Cell("a", 0, 0, 0)))
        val plain = Frame(cells, 0, null)
        assertFalse(plain.hasSelection)
        assertNull(plain.selectionColumns)

        val selected = Frame(cells, 0, null, selectionStart = 0 to 0)
        assertTrue(selected.hasSelection)
        val explicit = Frame(
            cells, 0, null,
            selectionStart = 0 to 0,
            hasSelection = false,
            selectionColumns = 1..3,
        )
        assertFalse(explicit.hasSelection)
        assertEquals(1..3, explicit.selectionColumns)
    }

    @Test fun viewportOnlyScrollKeepsAttemptUntilContentChanges() {
        val h = Harness()
        val token = requireNotNull(h.gate.begin(h.current(), 1, 1, null))
        h.scrollAway()
        assertTrue(token.isActive)
        assertEquals("line1", h.gate.text(token))
        h.scrollBack()
        assertTrue(h.gate.edit(token, 2, 2, SelectionEdit.MoveEnd))

        h.scrollAway()
        h.loseAnchors()
        assertFalse(token.isActive)
        assertNull(h.gate.text(token))
        assertFalse(h.gate.edit(token, 3, 2, SelectionEdit.MoveEnd))
    }

    @Test fun invalidateRejectsReplayResizeAndDisconnect() {
        val h = Harness()
        val old = requireNotNull(h.gate.begin(h.current(), 0, 0, null))
        h.gate.invalidate()
        assertFalse(old.isActive)
        assertEquals(1, h.clears)

        assertNull(h.gate.text(old))
        assertFalse(h.gate.edit(old, 1, 1, SelectionEdit.MoveEnd))
        assertFalse(h.gate.adjustBounds(old, 0, 1))
        h.gate.clear(old)
        assertEquals(1, h.clears)

        val fresh = requireNotNull(h.gate.begin(h.current(), 0, 0, null))
        assertTrue(fresh.isActive)
        assertNull(h.gate.text(old))
        assertEquals("line0", h.gate.text(fresh))
        assertTrue(h.gate.edit(fresh, 1, 1, SelectionEdit.MoveEnd))
    }

    @Test fun failedBeginPreservesPriorValidToken() {
        val h = Harness()
        val old = requireNotNull(h.gate.begin(h.current(), 0, 0, null))
        assertNull(h.gate.begin(h.current(), -1, 0, null))
        assertTrue(old.isActive)

        h.accept = false
        assertNull(h.gate.begin(h.current(), 1, 1, null))
        assertNull(h.gate.begin(h.current(), 0, 0, CellRange(0 to 0, 2 to 2)))
        assertTrue(old.isActive)
        assertEquals("line0", h.gate.text(old))

        h.accept = true
        assertTrue(h.gate.edit(old, 4, 2, SelectionEdit.MoveEnd))
        val fresh = requireNotNull(h.gate.begin(h.current(), 2, 2, null))
        assertFalse(old.isActive)
        assertTrue(fresh.isActive)
        assertEquals("line2", h.gate.text(fresh))
    }

    @Test fun nonLiveSessionRejectsEverything() {
        val h = Harness()
        val token = requireNotNull(h.gate.begin(h.current(), 0, 0, null))
        h.live = false
        assertNull(h.gate.begin(h.current(), 1, 1, null))
        assertNull(h.gate.text(token))
        assertFalse(h.gate.edit(token, 1, 1, SelectionEdit.MoveEnd))
        assertFalse(h.gate.adjustBounds(token, 0, 1))
        h.gate.clear(token)
        assertEquals(0, h.clears)

        h.gate.invalidate()
        assertFalse(token.isActive)
        h.live = true
        assertNull(h.gate.text(token))
    }

    @Test fun editValidatesCoordinatesAndAdjustBoundsOrder() {
        val h = Harness()
        val token = requireNotNull(h.gate.begin(h.current(), 0, 0, null))
        val before = h.applies
        assertFalse(h.gate.edit(token, -1, 0, SelectionEdit.MoveStart))
        assertFalse(h.gate.edit(token, 8, 0, SelectionEdit.MoveEnd))
        assertFalse(h.gate.edit(token, 0, 4, SelectionEdit.MoveEnd))
        assertFalse(h.gate.adjustBounds(token, 3, 1))
        assertFalse(h.gate.adjustBounds(token, -1, 2))
        assertFalse(h.gate.adjustBounds(token, 0, 8))
        assertEquals(before, h.applies)
        assertTrue(token.isActive)

        assertTrue(h.gate.adjustBounds(token, 0, 0))
        assertEquals("bounds0-0", h.gate.text(token))
        // Clear ignores coordinates and ends the attempt.
        assertTrue(h.gate.edit(token, 99, 99, SelectionEdit.Clear))
        assertFalse(token.isActive)
        assertEquals(1, h.clears)
        assertNull(h.gate.text(token))
    }

    @Test fun concurrentBeginsLeaveOneLiveAttempt() {
        val h = Harness()
        val start = CountDownLatch(1)
        val displayed = h.current()
        val tokens = ConcurrentLinkedQueue<SelectionToken>()
        val threads = List(8) { index ->
            thread {
                check(start.await(5, TimeUnit.SECONDS))
                h.gate.begin(displayed, index, index % 4, null)?.let(tokens::add)
            }
        }
        start.countDown()
        threads.forEach { it.join(5_000) }
        assertTrue(threads.none { it.isAlive })
        // The winner publishes a new frame. All competing begins now refer to a stale frame.
        assertEquals(1, tokens.size)
        assertEquals(1, h.applies)
        assertEquals(1, tokens.count { it.isActive })
        assertEquals(1, tokens.count { h.gate.text(it) != null })
    }

    @Test fun delayedClearOfOldAttemptNeverClearsNewerSelection() {
        val h = Harness()
        val old = requireNotNull(h.gate.begin(h.current(), 0, 0, null))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.onApply = { edit ->
            if (edit == SelectionEdit.Begin) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val result = AtomicReference<SelectionToken?>()
        val beginner = thread { result.set(h.gate.begin(h.current(), 3, 2, null)) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val canceller = thread { h.gate.clear(old) }
        release.countDown()
        beginner.join(5_000)
        canceller.join(5_000)
        assertFalse(beginner.isAlive)
        assertFalse(canceller.isAlive)

        val fresh = requireNotNull(result.get())
        assertFalse(old.isActive)
        assertTrue(fresh.isActive)
        assertEquals(0, h.clears)
        assertEquals("line2", h.gate.text(fresh))
        h.onApply = {}
        assertTrue(h.gate.edit(fresh, 4, 3, SelectionEdit.MoveEnd))
    }

    @Test fun rejectedBeginRaceKeepsPriorTokenForDelayedClear() {
        val h = Harness()
        val old = requireNotNull(h.gate.begin(h.current(), 0, 0, null))
        h.accept = false
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.onApply = { edit ->
            if (edit == SelectionEdit.Begin) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val result = AtomicReference<SelectionToken?>()
        val beginner = thread { result.set(h.gate.begin(h.current(), 1, 1, null)) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val canceller = thread { h.gate.clear(old) }
        release.countDown()
        beginner.join(5_000)
        canceller.join(5_000)
        assertFalse(beginner.isAlive)
        assertFalse(canceller.isAlive)

        assertNull(result.get())
        assertEquals(1, h.clears)
        assertFalse(old.isActive)
        assertNull(h.gate.text(old))

        h.onApply = {}
        h.accept = true
        val fresh = requireNotNull(h.gate.begin(h.current(), 2, 2, null))
        assertTrue(fresh.isActive)
        assertEquals("line2", h.gate.text(fresh))
    }

    @Test fun reentrantClearOfOldDuringNewBeginLeavesNewAttempt() {
        val h = Harness()
        val old = requireNotNull(h.gate.begin(h.current(), 0, 0, null))
        var cleared = false
        h.onPublish = {
            if (!cleared) {
                cleared = true
                h.gate.clear(old)
            }
        }
        val fresh = requireNotNull(h.gate.begin(h.current(), 3, 2, null))
        assertTrue(cleared)
        assertFalse(old.isActive)
        assertTrue(fresh.isActive)
        assertEquals(0, h.clears)
        assertEquals("line2", h.gate.text(fresh))
    }
}
