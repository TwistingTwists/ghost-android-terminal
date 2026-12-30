package dev.local.ghostterm.ui.terminal.scroll

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.ScrollBounds
import dev.local.ghostterm.core.config.ScrollOnInput
import dev.local.ghostterm.ui.terminal.scroll.ReadingPosition.Action
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test

class ReadingPositionTest {
    private val position = ReadingPosition()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var frame = page(5)
    private val requests = mutableListOf<Int>()
    private var live = 0
    private var beforeMove = {}

    private fun page(offset: Int, origin: Long = 0, generation: Long = 1, top: String = "line ${origin + offset}") =
        Frame(
            rows = listOf(top, "changing output $generation").map { listOf(Cell(it, 0, 0, 0)) },
            background = 0, cursor = null,
            scrollBounds = ScrollBounds(offset, 20, generation, origin),
        )

    private val history = HistoryScroll({ frame }) { expected, lines, allowed ->
        beforeMove()
        if (expected !== frame || !allowed()) null else {
            requests.add(lines)
            val from = requireNotNull(expected.scrollBounds)
            frame = page(from.offset + lines, from.origin, from.generation)
            frame
        }
    }

    private fun attach(mode: ScrollOnInput) {
        position.attach(history, mode) {
            live++
            frame = page(20)
        }
        position.display(frame)
    }

    @Test fun stayKeepsNativeHistoryAcrossOutputAndDefersKeyboardResizeUntilLive() {
        attach(ScrollOnInput.Stay)
        assertTrue(position.deferResize(frame))
        position.input()
        frame = page(2, origin = 3, generation = 2)
        assertSame(frame, position.display(frame))
        position.input()
        assertEquals(Action.Live, position.action(frame))
        assertEquals(0, live)
        position.live()
        assertEquals(1, live)
        assertFalse(position.deferResize(frame))
        assertNull(position.action(frame))
    }

    @Test fun backSurvivesRepeatedWritesAndRetriesAStreamingGeneration() {
        attach(ScrollOnInput.Back)
        position.input()
        position.display(frame)
        position.input()
        assertEquals(1, live)
        assertEquals(Action.Back, position.action(frame))
        beforeMove = {
            beforeMove = {}
            frame = page(20, origin = 3, generation = 2)
        }
        position.restore(scope, Dispatchers.Unconfined)
        assertEquals(listOf(-18), requests)
        assertSame(frame, position.display(frame))
        assertEquals(5L, frame.scrollBounds?.position)
        assertEquals(Action.Live, position.action(frame))
    }

    @Test fun backAfterReflowUsesOriginalScreenWithoutScrollingAnUnrelatedRow() {
        val previous = frame
        attach(ScrollOnInput.Back)
        position.input()
        frame = page(20, origin = 100)
        position.restore(scope, Dispatchers.Unconfined)
        assertTrue(requests.isEmpty())
        assertEquals(previous.rows, position.display(frame).rows)
        assertEquals(Action.Snapshot, position.action(frame))
        position.live()
        assertSame(frame, position.display(frame))
    }

    @Test fun backStaysLiveWhenATallerScreenAlreadyShowsTheRow() {
        frame = page(15)
        attach(ScrollOnInput.Back)
        position.input()
        // Closing the keyboard pulls rows out of history: row 15 is now below the last offset.
        frame = page(10).let { it.copy(scrollBounds = ScrollBounds(10, 10, 2, 0)) }
        position.restore(scope, Dispatchers.Unconfined)
        assertTrue(requests.isEmpty())
        assertSame(frame, position.display(frame))
        assertNull(position.action(frame))
    }

    @Test fun rewrittenTopIsHeldUntilTheUserAsksForLive() {
        val previous = frame
        attach(ScrollOnInput.Stay)
        position.input()
        frame = page(5, generation = 2, top = "rewritten")
        assertEquals(previous.rows, position.display(frame).rows)
        assertNull(position.display(frame).scrollBounds)
        position.live()
        assertSame(frame, position.display(frame))
    }

    @Test fun manualDragRevokesThePendingMoveAtTheCommitBoundary() {
        attach(ScrollOnInput.Back)
        position.input()
        beforeMove = { position.release() }
        position.restore(scope, Dispatchers.Unconfined)
        assertTrue(requests.isEmpty())
        assertNull(position.action(frame))
    }

    @Test fun detachCancelsQueuedRestorationAndIgnoresLateInput() {
        attach(ScrollOnInput.Back)
        position.input()
        lateinit var pending: Runnable
        val worker = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { pending = block }
        }
        position.restore(scope, worker)
        position.detach(history)
        pending.run()
        position.input()
        assertTrue(requests.isEmpty())
        assertEquals(1, live)
        attach(ScrollOnInput.Follow)
        assertNull(position.action(frame))
    }

    @Test fun followJumpsOnInputAndLeavesApplicationOwnedScrollAlone() {
        attach(ScrollOnInput.Follow)
        assertFalse(position.deferResize(frame))
        position.input()
        assertEquals(1, live)
        frame = frame.copy(scrollBounds = null, mouseTracking = true)
        position.display(frame)
        position.applicationScroll(-4)
        position.input()
        assertEquals(1, live)
        assertNull(position.action(frame))
    }

    @Test fun stayTracksApplicationScrollButHoldsOnlyTheLastScreenBeforeInput() {
        frame = frame.copy(scrollBounds = null, mouseTracking = true)
        attach(ScrollOnInput.Stay)
        position.applicationScroll(-2)
        position.applicationScroll(1)
        assertTrue(position.deferResize(frame))
        val visible = page(4).copy(scrollBounds = null, mouseTracking = true)
        position.display(visible)
        position.input()
        frame = page(20).copy(scrollBounds = null, mouseTracking = true)
        position.input()
        assertEquals(visible.rows, position.display(frame).rows)
        assertEquals(Action.Snapshot, position.action(frame))
        position.live()
        assertSame(frame, position.display(frame))
        assertFalse(position.deferResize(frame))
        assertEquals(0, live)
        assertTrue(requests.isEmpty())
    }

    @Test fun applicationBackDoesNotInjectReverseScrollAndDownCancelsIntent() {
        frame = frame.copy(scrollBounds = null, mouseTracking = true)
        val visible = frame
        attach(ScrollOnInput.Back)
        position.applicationScroll(-1)
        position.applicationScroll(1)
        position.input()
        assertNull(position.action(frame))
        position.applicationScroll(-1)
        position.input()
        frame = page(20).copy(scrollBounds = null, mouseTracking = true)
        assertSame(frame, position.display(frame))
        assertEquals(Action.Back, position.action(frame))
        position.restore(scope, Dispatchers.Unconfined)
        assertEquals(visible.rows, position.display(frame).rows)
        assertEquals(0, live)
        assertTrue(requests.isEmpty())
    }

    @Test fun alternateScreenWithoutMouseTrackingDoesNotClaimApplicationHistory() {
        frame = frame.copy(scrollBounds = null)
        attach(ScrollOnInput.Stay)
        position.applicationScroll(-1)
        position.input()
        assertNull(position.action(frame))
        assertFalse(position.deferResize(frame))
    }

    @Test fun exitingMouseTrackingDropsTheApplicationSnapshot() {
        frame = frame.copy(scrollBounds = null, mouseTracking = true)
        attach(ScrollOnInput.Stay)
        position.applicationScroll(-1)
        position.input()
        frame = page(20)
        assertSame(frame, position.display(frame))
        assertNull(position.action(frame))
    }

    @Test fun detachedDisplayAndMismatchedDetachDoNotCorruptBinding() {
        val mouseFrame = frame.copy(scrollBounds = null, mouseTracking = true)
        // Display while detached must not seed applicationScroll.
        assertSame(mouseFrame, position.display(mouseFrame))
        position.applicationScroll(-3)
        assertNull(position.action(mouseFrame))

        val other = HistoryScroll({ frame }) { _, _, _ -> null }
        attach(ScrollOnInput.Stay)
        // Detaching a different history leaves the active binding intact.
        position.detach(other)
        position.input()
        assertEquals(Action.Live, position.action(frame))

        // Re-attaching with a different history clears stale displayed frame while preserving policy bookmark.
        position.attach(other, ScrollOnInput.Stay) {}
        position.applicationScroll(-2)
        assertEquals(Action.Live, position.action(frame))
    }
}
