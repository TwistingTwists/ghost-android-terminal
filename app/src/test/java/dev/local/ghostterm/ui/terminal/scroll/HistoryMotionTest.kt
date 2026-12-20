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
    private fun frame(index: Int, version: Long = 1L, maxOffset: Int = 20, origin: Long = 0L) = Frame(
        rows = List(4) { listOf(Cell((origin + index + it).toString(), 0, 0, 0)) },
        background = 0,
        cursor = null,
        scrollBounds = ScrollBounds(index, maxOffset, version, origin),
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
            latest = frame(position.offset + lines, position.generation, position.maxOffset, position.origin)
            onPublish()
            latest
        }
    }
    private val motion = HistoryMotion(CoroutineScope(Dispatchers.Unconfined), worker, { visible = it }, {})
    private val displayedPixel get() = requireNotNull(visible.scrollBounds).position * 40 - motion.translationY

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

    private val ahead = HistoryScroll({ latest }, { base, lines ->
        val bounds = requireNotNull(base.scrollBounds)
        frame(bounds.offset + lines, bounds.generation, bounds.maxOffset, bounds.origin)
    }, source.move)

    @Test fun nextFrameTracksFasterThanOneRowWithoutWaitingForTheWorker() {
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

    @Test fun repeatedContactKeepsTheCommittedEdgeAndReversesByOnePixel() {
        motion.start(source, 40)
        motion.move(-1f)
        worker.next()
        val edge = motion.edge
        repeat(2) {
            motion.hold()
            assertEquals(399f, displayedPixel, 0f)
            assertSame(edge, motion.edge)
        }
        motion.move(1f)
        assertEquals(400f, displayedPixel, 0f)
        motion.settle()
        worker.next()
        assertFalse(motion.active)
        assertSame(latest, visible)
        assertEquals(400f, displayedPixel, 0f)
    }

    @Test fun contactKeepsPreviewAndAQueuedMoveCannotOvertakeTheReverseDrag() {
        motion.start(ahead, 40)
        motion.move(-61f)
        worker.next()
        val preview = motion.preview
        motion.move(-61f)
        motion.hold()
        assertEquals(278f, displayedPixel, 0f)
        assertSame(preview, motion.preview)
        motion.move(4f)
        assertEquals(282f, displayedPixel, 0f)
        assertEquals(1, worker.tasks.size)
        worker.next()
        assertEquals(8, latest.scrollBounds?.offset)
        assertEquals(282f, displayedPixel, 0f)
        worker.next()
        assertEquals(282f, displayedPixel, 0f)
        assertEquals(7, latest.scrollBounds?.offset)
        assertEquals("11", motion.edge?.single()?.text)
    }

    @Test fun holdAtTheLockDropsAllUndrawnTravel() {
        motion.start(source, 40)
        motion.move(-100f)
        onLock = { motion.hold() }
        worker.next()
        assertSame(visible, latest)
        assertTrue(motion.active)
        assertEquals(0f, motion.alignedTravel(0), 0f)
        motion.settle()
        assertTrue(worker.tasks.isEmpty())
        assertFalse(motion.active)
        assertEquals(400f, displayedPixel, 0f)
    }

    @Test fun alreadyPublishedMoveIsReconciledAfterContactInEitherEmissionOrder() {
        for (early in listOf(true, false)) {
            latest = frame(10)
            visible = latest
            motion.start(ahead, 40)
            motion.move(-61f)
            worker.next()
            motion.move(-61f)
            onPublish = {
                if (early) assertFalse(motion.accept(ahead, latest))
                motion.hold()
            }
            worker.next()
            onPublish = {}
            assertEquals(6, latest.scrollBounds?.offset)
            if (!early) assertFalse(motion.accept(ahead, latest))
            assertEquals(278f, displayedPixel, 0f)
            motion.move(4f)
            assertEquals(282f, displayedPixel, 0f)
            worker.next()
            assertEquals(1, requests.last())
            assertEquals(282f, displayedPixel, 0f)
            assertEquals("11", motion.edge?.single()?.text)
            motion.settle()
            assertSame(visible, latest)
            assertEquals(280f, displayedPixel, 0f)
            assertFalse(motion.active)
        }
    }

    @Test fun unseenCommitToLiveDoesNotLetNewOutputMoveTheHeldRow() {
        latest = frame(19)
        visible = latest
        motion.start(source, 40)
        motion.move(1f)
        onPublish = { motion.hold() }
        worker.next()
        onPublish = {}
        assertEquals(20, latest.scrollBounds?.offset)
        latest = frame(25, 2, 25)
        assertFalse(motion.accept(source, latest))
        assertEquals(760f, displayedPixel, 0f)
        motion.settle()
        worker.next()
        assertEquals(listOf(1, -6), requests)
        assertEquals(760f, displayedPixel, 0f)
        assertSame(latest, visible)
        assertNull(motion.edge)
        assertFalse(motion.active)
        assertTrue(worker.tasks.isEmpty())
    }

    @Test fun catchingAnExposedEdgeAtLiveKeepsItsRowAsOutputGrows() {
        for (outputBeforeRelease in listOf(true, false)) {
            latest = frame(19)
            visible = latest
            motion.start(source, 40)
            motion.move(1f)
            worker.next()
            motion.hold()
            assertEquals(761f, displayedPixel, 0f)
            assertEquals(20, latest.scrollBounds?.offset)
            if (!outputBeforeRelease) motion.settle()
            latest = frame(25, 2, 25)
            assertFalse(motion.accept(source, latest))
            assertEquals(761f, displayedPixel, 0f)
            if (outputBeforeRelease) motion.settle() else worker.next()
            worker.next()
            assertEquals(-6, requests.last())
            assertEquals(760f, displayedPixel, 0f)
            assertSame(latest, visible)
            assertNull(motion.edge)
            assertFalse(motion.active)
            assertTrue(worker.tasks.isEmpty())
        }
    }

    @Test fun aDisplayedLiveWindowStillFollowsOutputOnRelease() {
        latest = frame(20)
        visible = latest
        motion.start(source, 40)
        motion.hold()
        latest = frame(25, 2, 25)
        assertFalse(motion.accept(source, latest))
        motion.settle()
        assertSame(latest, visible)
        assertEquals(1000f, displayedPixel, 0f)
        assertTrue(worker.tasks.isEmpty())
    }

    @Test fun releaseBeforeReplyRestoresTheDisplayedRowAfterAClippedFling() {
        motion.start(ahead, 40)
        motion.move(-61f)
        worker.next()
        motion.move(-160f)
        assertEquals(240f, displayedPixel, 0f)
        onPublish = {
            motion.hold()
            assertEquals(0f, motion.alignedTravel(0), 0f)
            motion.settle()
        }
        worker.next()
        onPublish = {}
        assertEquals(240f, displayedPixel, 0f)
        assertEquals(4, latest.scrollBounds?.offset)
        worker.next()
        assertEquals(240f, displayedPixel, 0f)
        assertSame(visible, latest)
        assertFalse(motion.active)
    }

    @Test fun heldWindowIsDiscardedOnReplacementBeforeTheOldContinuation() {
        motion.start(ahead, 40)
        motion.move(-61f)
        worker.next()
        motion.move(-61f)
        val replacement = frame(20)
        onPublish = {
            motion.hold()
            assertTrue(motion.accept(source, replacement))
            visible = replacement
        }
        worker.next()
        assertSame(replacement, visible)
        assertNull(motion.edge)
        assertNull(motion.preview)
        assertFalse(motion.active)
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
