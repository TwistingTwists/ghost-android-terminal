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

class HistoryMotionPruningTest {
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
    private var onPublish = {}
    private val source = HistoryScroll({ latest }) { expected, lines, allowed ->
        requests.add(lines)
        if (!allowed() || latest !== expected) null else {
            val position = requireNotNull(latest.scrollBounds)
            latest = frame(position.offset + lines, position.generation, position.maxOffset, position.origin)
            onPublish()
            latest
        }
    }
    private val ahead = HistoryScroll({ latest }, { base, lines ->
        val bounds = requireNotNull(base.scrollBounds)
        frame(bounds.offset + lines, bounds.generation, bounds.maxOffset, bounds.origin)
    }, source.move)
    private val motion = HistoryMotion(CoroutineScope(Dispatchers.Unconfined), worker, { visible = it }, {})
    private val displayedPixel get() = requireNotNull(visible.scrollBounds).position * 40 - motion.translationY
    private val topText get() = visible.rows.first().single().text

    /** New output drops [rows] old lines and adds as many: the same rows, lower offsets. */
    private fun prune(rows: Int, version: Long): Frame {
        val bounds = requireNotNull(latest.scrollBounds)
        latest = frame((bounds.offset - rows).coerceAtLeast(0), version, bounds.maxOffset, bounds.origin + rows)
        return latest
    }

    @Test fun pruningDuringADragKeepsThePixelsAndTheEdgeAndContinues() {
        motion.start(source, 40)
        motion.move(-1f)
        worker.next()
        val edge = motion.edge
        assertEquals(399f, displayedPixel, 0f)
        prune(5, 2)
        assertFalse(motion.accept(source, latest))
        assertTrue(motion.active)
        assertSame(edge, motion.edge)
        assertEquals(399f, displayedPixel, 0f)
        motion.move(-40f)
        worker.next()
        assertEquals(listOf(-1, -1), requests)
        assertEquals(359f, displayedPixel, 0f)
        assertEquals("8", topText)
        assertEquals(3, latest.scrollBounds?.offset)
        motion.settle()
        worker.next()
        assertEquals(360f, displayedPixel, 0f)
        assertFalse(motion.active)
    }

    @Test fun pruningWhileHeldKeepsTheWindowAndMovesFromThePrunedFrame() {
        motion.start(source, 40)
        motion.move(-1f)
        worker.next()
        motion.hold()
        prune(5, 2)
        assertFalse(motion.accept(source, latest))
        assertEquals(399f, displayedPixel, 0f)
        motion.move(-80f)
        worker.next()
        assertEquals(listOf(-1, -2), requests)
        assertEquals(319f, displayedPixel, 0f)
        assertEquals("7", topText)
    }

    @Test fun pruningDuringACrossingRetriesOnTheFreshGenerationWithoutCancelling() {
        motion.start(source, 40)
        motion.move(-1f)
        prune(5, 2)
        worker.next()
        assertTrue(motion.active)
        worker.next()
        assertEquals(listOf(-1, -1), requests)
        assertEquals(399f, displayedPixel, 0f)
        assertEquals("9", topText)
        assertEquals(4, latest.scrollBounds?.offset)
    }

    @Test fun pruningWithAPreviewKeepsThePreviewAndTheDisplayedRow() {
        motion.start(ahead, 40)
        motion.move(-61f)
        worker.next()
        val preview = motion.preview
        assertEquals(339f, displayedPixel, 0f)
        prune(5, 2)
        assertFalse(motion.accept(ahead, latest))
        assertSame(preview, motion.preview)
        motion.move(-61f)
        assertEquals(278f, displayedPixel, 0f)
        worker.next()
        assertEquals(278f, displayedPixel, 0f)
        assertEquals(6L, visible.scrollBounds?.position)
        assertEquals(1, visible.scrollBounds?.offset)
    }

    @Test fun interruptedCommitThenAPruneMovesExactlyToTheTarget() {
        motion.start(ahead, 40)
        motion.move(-61f)
        worker.next()
        motion.move(-61f)
        onPublish = { motion.hold() }
        worker.next()
        onPublish = {}
        assertEquals(6L, latest.scrollBounds?.position)
        prune(5, 2)
        assertFalse(motion.accept(ahead, latest))
        assertEquals(278f, displayedPixel, 0f)
        motion.move(4f)
        worker.next()
        assertEquals(1, requests.last())
        assertEquals(7L, latest.scrollBounds?.position)
        assertEquals("7", topText)
        // The outgoing row belongs to the older generation, so the 2 px fraction waits for the next crossing.
        assertNull(motion.edge)
        assertEquals(280f, displayedPixel, 0f)
        motion.move(-40f)
        worker.next()
        assertEquals(-1, requests.last())
        assertEquals(242f, displayedPixel, 0f)
    }

    @Test fun pruningThePinnedTopRowCancels() {
        for (held in listOf(false, true)) {
            latest = frame(10)
            visible = latest
            motion.start(source, 40)
            motion.move(-1f)
            worker.next()
            if (held) motion.hold()
            prune(12, 2)
            assertEquals(0, latest.scrollBounds?.offset)
            assertTrue(motion.accept(source, latest))
            assertFalse(motion.active)
            assertNull(motion.edge)
        }
        latest = frame(10)
        motion.start(source, 40)
        motion.move(-1f)
        worker.next()
        prune(12, 3)
        requests.clear()
        motion.move(-40f)
        assertTrue(requests.isEmpty())
        assertTrue(worker.tasks.isEmpty())
        assertFalse(motion.active)
        assertSame(latest, visible)
    }

    @Test fun displacedWindowCancelsOnceAPruneAtLiveRemovesItsRows() {
        latest = frame(19)
        visible = latest
        motion.start(source, 40)
        motion.move(1f)
        onPublish = { motion.hold() }
        worker.next()
        onPublish = {}
        assertEquals(20, latest.scrollBounds?.offset)
        latest = frame(20, 2, 20, origin = 25)
        assertFalse(motion.accept(source, latest))
        motion.settle()
        assertEquals(listOf(1), requests)
        assertTrue(worker.tasks.isEmpty())
        assertSame(latest, visible)
        assertFalse(motion.active)
    }

    @Test fun anEngineSwapAtTheSameOffsetCancels() {
        motion.start(source, 40)
        motion.move(-1f)
        worker.next()
        latest = frame(9, 7, origin = 1_000)
        assertTrue(motion.accept(source, latest))
        assertFalse(motion.active)
        latest = frame(20, 8, 20, origin = 2_000)
        visible = latest
        motion.start(source, 40)
        motion.hold()
        latest = frame(20, 9, 20, origin = 3_000)
        assertFalse(motion.accept(source, latest))
        motion.move(-1f)
        assertTrue(requests.size == 1)
        assertTrue(worker.tasks.isEmpty())
        assertFalse(motion.active)
        assertSame(latest, visible)
    }

    @Test fun aResizeOrJiggleCancels() {
        motion.start(source, 40)
        motion.move(-1f)
        worker.next()
        val jiggled = frame(9, 2, origin = 500)
        latest = jiggled
        assertTrue(motion.accept(source, jiggled))
        assertFalse(motion.active)
        latest = frame(10)
        motion.start(source, 40)
        motion.move(-1f)
        worker.next()
        latest = latest.copy(rows = latest.rows.take(3))
        assertTrue(motion.accept(source, latest))
        assertFalse(motion.active)
    }
}
