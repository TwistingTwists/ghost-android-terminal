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

class HistoryMotionAnticipationTest {
    private class Worker : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }
        fun next() = tasks.removeFirst().run()
    }

    private val worker = Worker()
    private val requests = mutableListOf<Int>()
    private val previews = mutableListOf<Int>()
    private fun frame(index: Int, version: Long = 1L, maxOffset: Int = 20, origin: Long = 0L) = Frame(
        rows = List(4) { listOf(Cell((origin + index + it).toString(), 0, 0, 0)) },
        background = 0,
        cursor = null,
        scrollBounds = ScrollBounds(index, maxOffset, version, origin),
    )
    private var latest = frame(10)
    private var visible = latest
    private val ahead = HistoryScroll(
        current = { latest },
        preview = { base, lines ->
            previews.add(lines)
            val bounds = requireNotNull(base.scrollBounds)
            frame(bounds.offset + lines, bounds.generation, bounds.maxOffset, bounds.origin)
        },
        move = { expected, lines, allowed ->
            requests.add(lines)
            if (!allowed() || latest !== expected) null else {
                val position = requireNotNull(latest.scrollBounds)
                latest = frame(position.offset + lines, position.generation, position.maxOffset, position.origin)
                latest
            }
        },
    )
    private val motion = HistoryMotion(CoroutineScope(Dispatchers.Unconfined), worker, { visible = it }, {})
    private val displayedPixel get() = requireNotNull(visible.scrollBounds).position * 40 - motion.translationY

    @Test fun contactReadsAheadSoTheFirstDraggedFrameMovesBeforeTheCrossingReplies() {
        motion.anticipate(ahead, 40, -1)
        assertTrue(motion.active)
        assertFalse(motion.engaged)
        worker.next()
        assertEquals(listOf(-3), previews)
        assertEquals(7, motion.preview?.scrollBounds?.offset)
        assertEquals(400f, displayedPixel, 0f)
        motion.move(-30f)
        assertTrue(motion.engaged)
        assertEquals(370f, displayedPixel, 0f)
        motion.move(-30f)
        assertEquals(340f, displayedPixel, 0f)
        worker.next()
        assertEquals(340f, displayedPixel, 0f)
        assertEquals(listOf(-1), requests)
    }

    @Test fun anticipationClampsAtBothLimitsAndATapLeavesNoMotion() {
        for ((index, expected) in listOf(0 to 3, 20 to 17, 19 to 20)) {
            latest = frame(index)
            visible = latest
            motion.anticipate(ahead, 40, if (index == 19) 1 else -1)
            worker.next()
            assertEquals(expected, motion.preview?.scrollBounds?.offset)
            motion.settle()
            assertFalse(motion.active)
            assertFalse(motion.engaged)
            assertTrue(worker.tasks.isEmpty())
        }
    }

    @Test fun restingContactFollowsOutputAndPruningAndIgnoresLateReads() {
        // Output while resting at live cancels the pending read and updates the window.
        latest = frame(20, 1, 20, origin = 0)
        visible = latest
        motion.anticipate(ahead, 40, -1)
        latest = frame(20, 2, 25, origin = 0)
        assertTrue(motion.accept(ahead, latest))
        worker.next()
        assertNull(motion.preview)
        assertTrue(worker.tasks.isEmpty())
        motion.cancel()

        // Output after preview completed drops the stale preview.
        latest = frame(20, 1, 20, origin = 0)
        motion.anticipate(ahead, 40, -1)
        worker.next()
        assertNotNull(motion.preview)
        latest = frame(20, 2, 26, origin = 0)
        assertTrue(motion.accept(ahead, latest))
        assertNull(motion.preview)
        motion.cancel()

        // Pruning while resting in history keeps the resting contact and drops the old preview.
        latest = frame(10, 1, 20, origin = 0)
        motion.anticipate(ahead, 40, -1)
        worker.next()
        assertNotNull(motion.preview)
        latest = frame(5, 2, 20, origin = 5)
        assertTrue(motion.accept(ahead, latest))
        assertNull(motion.preview)
        assertTrue(motion.active)
        assertFalse(motion.engaged)
    }

    @Test fun holdOnRestingContactDoesNotEngageAndAnticipateNeverDisturbsACaughtFling() {
        motion.anticipate(ahead, 40, -1)
        motion.hold()
        assertTrue(motion.active)
        assertFalse(motion.engaged)
        motion.settle()
        assertFalse(motion.active)
        while (worker.tasks.isNotEmpty()) worker.next()
        assertTrue(previews.isEmpty())

        motion.start(ahead, 40)
        motion.move(-1f)
        worker.next()
        val edge = motion.edge
        motion.hold()
        assertTrue(motion.engaged)
        val count = previews.size
        motion.anticipate(ahead, 40, -1)
        assertTrue(motion.engaged)
        assertSame(edge, motion.edge)
        assertEquals(count, previews.size)
        assertEquals(399f, displayedPixel, 0f)
    }

    @Test fun reversingAgainstTheAnticipatedPreviewDoesNotMoveBackwardAndRecoversOnCrossing() {
        motion.anticipate(ahead, 40, -1)
        worker.next()
        assertEquals(7, motion.preview?.scrollBounds?.offset)
        motion.move(30f)
        assertEquals(400f, displayedPixel, 0f)
        assertEquals(0f, motion.translationY, 0f)
        worker.next()
        assertEquals(listOf(1), requests)
        assertEquals(430f, displayedPixel, 0f)
    }

    @Test fun clampedDragLeavesRestingReadAliveAndSkipsLaunchWithoutPreview() {
        latest = frame(0)
        visible = latest
        motion.anticipate(ahead, 40, -1)
        assertFalse(motion.move(-20f))
        assertFalse(motion.engaged)
        worker.next()
        assertEquals(3, motion.preview?.scrollBounds?.offset)
        motion.cancel()

        val plain = HistoryScroll({ latest }, null, ahead.move)
        motion.anticipate(plain, 40, -1)
        assertTrue(motion.active)
        assertFalse(motion.engaged)
        assertTrue(worker.tasks.isEmpty())
    }
}
