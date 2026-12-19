package dev.local.ghostterm.ui.terminal.scroll

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.ScrollBounds
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test

class HistoryMotionTest {
    private class Worker : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }
        fun next() = tasks.removeFirst().run()
    }

    private val worker = Worker()
    private val requests = mutableListOf<Int>()
    private fun frame(index: Int, version: Long = 1L) = Frame(
        rows = List(4) { listOf(Cell((index + it).toString(), 0, 0, 0)) },
        background = 0,
        cursor = null,
        scrollBounds = ScrollBounds(index, 20, version),
    )
    private var latest = frame(10)
    private var visible = latest
    private var blocked = false
    private var onLock = {}
    private var onPublish = {}
    private val source = HistoryScroll({ latest }) { expected, lines, allowed ->
        requests.add(lines)
        onLock()
        if (blocked || !allowed() || latest !== expected) null else {
            val position = requireNotNull(latest.scrollBounds)
            latest = frame(position.offset + lines, position.generation)
            onPublish()
            latest
        }
    }
    private val motion = HistoryMotion(CoroutineScope(Dispatchers.Unconfined), worker, { visible = it }, {})
    private val displayedPixel get() = requireNotNull(visible.scrollBounds).offset * 40 - motion.translationY

    @Test fun dragByOnePixelAndReverseWithoutRebuildingTheGrid() {
        motion.start(source, 40)
        motion.move(-1f)
        worker.next()
        assertEquals(399f, displayedPixel, 0f)
        assertEquals("13", motion.edge?.single()?.text)
        repeat(38) { motion.move(-1f) }
        assertEquals(361f, displayedPixel, 0f)
        motion.move(32f)
        assertEquals(393f, displayedPixel, 0f)
        assertTrue(worker.tasks.isEmpty())
        motion.move(9f)
        worker.next()
        assertEquals(402f, displayedPixel, 0f)
        assertEquals("10", motion.edge?.single()?.text)
        motion.settle()
        worker.next()
        assertEquals(400f, displayedPixel, 0f)
        assertNull(motion.edge)
        assertFalse(motion.active)
    }

    @Test fun nextFrameTracksFasterThanOneRowWithoutWaitingForTheWorker() {
        val ahead = HistoryScroll({ latest }, { base, lines ->
            frame(requireNotNull(base.scrollBounds).offset + lines)
        }, source.move)
        motion.start(ahead, 40)
        motion.move(-61f)
        worker.next()
        assertEquals(339f, displayedPixel, 0f)
        assertEquals(6, motion.preview?.scrollBounds?.offset)
        motion.move(-61f)
        assertEquals(278f, displayedPixel, 0f)
        assertEquals(8, latest.scrollBounds?.offset)
        worker.next()
        assertEquals(278f, displayedPixel, 0f)
        motion.cancel()
        assertNull(motion.preview)
    }

    @Test fun naturalFlingAndSlowReleaseEndExactlyOnRowsAcrossPendingWork() {
        motion.start(source, 40)
        motion.move(-13f)
        assertEquals(13f, motion.alignedTravel(0), 0f)
        val travel = motion.alignedTravel(-95)
        assertEquals(-107f, travel, 0f)
        worker.next()
        assertEquals(travel, motion.alignedTravel(-95), 0f)
        motion.move(travel)
        worker.next()
        val before = displayedPixel
        motion.settle()
        assertEquals(280f, before, 0f)
        assertEquals(before, displayedPixel, 0f)
    }

    @Test fun oneRequestAtATimeCoalescesMotionAndRelease() {
        motion.start(source, 40)
        motion.move(-2f)
        repeat(100) { motion.move(-1f) }
        motion.settle()
        assertEquals(1, worker.tasks.size)
        worker.next()
        assertEquals(1, worker.tasks.size)
        worker.next()
        assertEquals(listOf(-1, -2), requests)
        assertEquals(280f, displayedPixel, 0f)
        assertFalse(motion.active)
    }

    @Test fun contactWhileWaitingForLockRejectsTheOldMove() {
        motion.start(source, 40)
        motion.move(-10f)
        onLock = { motion.cancel() }
        worker.next()
        assertSame(visible, latest)
        assertFalse(motion.active)
        assertNull(motion.edge)
    }

    @Test fun publicationBeforeContinuationAndCancelKeepsTheCommittedFrame() {
        motion.start(source, 40)
        motion.move(65f)
        onPublish = {
            assertFalse(motion.accept(source, latest))
            motion.cancel()
        }
        worker.next()
        assertSame(latest, visible)
        assertEquals(480f, displayedPixel, 0f)
        assertNull(motion.edge)
    }

    @Test fun replacementOrModeChangeCannotInheritPendingMotion() {
        motion.start(source, 40)
        motion.move(5f)
        assertTrue(motion.accept(HistoryScroll({ latest }, move = source.move), latest))
        worker.next()
        assertTrue(requests.isEmpty())
        motion.start(source, 40)
        motion.move(10f)
        latest = latest.copy(scrollBounds = null)
        assertTrue(motion.accept(source, latest))
        worker.next()
        assertTrue(requests.isEmpty())
        assertFalse(motion.active)
    }

    @Test fun busyOutputRetainsTheVisibleSnapshotAndCrossesOnTheFreshGeneration() {
        motion.start(source, 40)
        motion.move(-14f)
        latest = frame(10, 2)
        worker.next()
        worker.next()
        assertEquals(listOf(-1, -1), requests)
        assertEquals(386f, displayedPixel, 0f)
        assertNotNull(motion.edge)
        assertFalse(motion.accept(source, frame(9)))
        latest = frame(9, 3)
        assertFalse(motion.accept(source, latest))
        motion.move(-8f)
        assertEquals(378f, displayedPixel, 0f)
        assertNotNull(motion.edge)
        assertTrue(worker.tasks.isEmpty())
        motion.move(-19f)
        worker.next()
        assertEquals(3L, visible.scrollBounds?.generation)
        assertEquals(359f, displayedPixel, 0f)
        latest = frame(8, 4)
        assertFalse(motion.accept(source, latest))
        motion.cancel()
        assertSame(latest, visible)
        assertNull(motion.edge)
    }

    @Test fun rejectedMoveStopsWithoutSchedulingMoreWork() {
        blocked = true
        motion.start(source, 40)
        motion.move(50f)
        worker.next()
        assertTrue(worker.tasks.isEmpty())
        assertFalse(motion.active)
        assertEquals(400f, displayedPixel, 0f)
    }

    @Test fun clampAtTopAndBottomWithoutSendingZeroOrOverflowing() {
        for (index in listOf(0, 20)) {
            val direction = if (index == 0) -1f else 1f
            latest = frame(index)
            motion.start(source, 40)
            assertFalse(motion.move(direction * 100f))
            assertTrue(worker.tasks.isEmpty())
            motion.move(-direction * Float.MAX_VALUE)
            worker.next()
            assertEquals(index * 40 - direction * 160, displayedPixel, 0f)
            motion.cancel()
        }
    }
}
