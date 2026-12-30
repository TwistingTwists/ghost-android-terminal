package dev.local.ghostterm.vt

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import org.junit.Assert.*
import org.junit.Test

class VtEngineTest {
    private class FakeVtBackend : VtBackend {
        private var next = 100L
        val eventsLog = mutableListOf<String>()
        var failNextAttach = false
        var failNextFrame = false
        val fedChunks = mutableListOf<ByteArray>()
        var above = listOf("old-1", "old-2")
        var below = listOf("below-1")

        override fun create(fd: Int, columns: Int, rows: Int): Long {
            val h = ++next
            eventsLog += "create:$h:fd=$fd:${columns}x$rows"
            return h
        }
        override fun destroy(handle: Long) { eventsLog += "destroy:$handle" }
        override fun attach(handle: Long, fd: Int) {
            eventsLog += "attach:$handle:fd=$fd"
            if (failNextAttach) {
                failNextAttach = false
                error("attach failed")
            }
        }
        override fun consume(handle: Long): Int = 0
        override fun feed(handle: Long, bytes: ByteArray) {
            fedChunks += bytes.copyOf()
            eventsLog += "feed:$handle:${bytes.size}"
        }
        override fun send(handle: Long, bytes: ByteArray) { eventsLog += "send:$handle:${bytes.size}" }
        override fun key(handle: Long, key: TerminalKey, modifiers: KeyModifiers) {}
        override fun bracketedPaste(handle: Long): Boolean = true
        override fun resize(handle: Long, grid: Grid) { eventsLog += "resize:$handle:${grid.columns}x${grid.rows}" }
        override fun scroll(handle: Long, lines: Int) { eventsLog += "scroll:$handle:$lines" }
        override fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean = false
        override fun tapInput(handle: Long, x: Float, y: Float, modifiers: KeyModifiers): Boolean = false
        override fun selectCell(handle: Long, column: Int, row: Int, edit: SelectionEdit): Boolean {
            eventsLog += "select:$handle:$edit"
            return false
        }
        override fun selectRange(handle: Long, range: CellRange): Boolean = false
        override fun selectionText(handle: Long): String? = null
        override fun frame(handle: Long): Frame? {
            eventsLog += "frame:$handle"
            if (failNextFrame) {
                failNextFrame = false
                return null
            }
            return Frame(listOf(listOf(Cell("ok", 0, 0, 0, 1))), 0, null)
        }
        override fun frame(handle: Long, previous: Frame?): Frame? {
            eventsLog += "frame:$handle:prev=${previous != null}"
            if (failNextFrame) {
                failNextFrame = false
                return null
            }
            return Frame(listOf(listOf(Cell("ok", 0, 0, 0, 1))), 0, null)
        }
        override fun events(handle: Long): Int = 0
        override fun resync(handle: Long): Int = 0
        override fun counters(handle: Long): LongArray = longArrayOf(1, 2)
        override fun primary(handle: Long): Boolean = true
        override fun history(handle: Long, before: Boolean): List<String> = if (before) above else below
        override fun redraw(handle: Long) { eventsLog += "redraw:$handle" }
    }

    @Test fun attachAndParkTransferOwnershipWithoutDoubleDestroy() {
        val backend = FakeVtBackend()
        val detached = DetachedVt.create(80, 24, backend)
        detached.feed("hello".encodeToByteArray())
        val live = detached.attach(fd = 9)
        assertFalse(detached.isOpen)
        assertTrue(live.isOpen)
        // Consumed detached handle must reject use and treat close() as a no-op.
        assertThrows(IllegalStateException::class.java) { detached.feed(byteArrayOf(1)) }
        detached.close()
        assertFalse(backend.eventsLog.any { it.startsWith("destroy:") })

        // Parking transfers back to DetachedVt and consumes LiveVt.
        val parked = live.park()
        assertFalse(live.isOpen)
        assertTrue(parked.isOpen)
        assertThrows(IllegalStateException::class.java) { live.send(byteArrayOf(1)) }
        live.close()
        assertFalse(backend.eventsLog.any { it.startsWith("destroy:") })

        // Closing parked destroys the underlying handle exactly once.
        parked.close()
        parked.close()
        assertEquals(1, backend.eventsLog.count { it == "destroy:101" })
        assertTrue("attach:101:fd=-1" in backend.eventsLog)
    }

    @Test fun failedAttachOrParkDestroysHandleImmediately() {
        val backend = FakeVtBackend()
        val detached = DetachedVt.create(80, 24, backend)
        backend.failNextAttach = true
        assertThrows(IllegalStateException::class.java) { detached.attach(fd = 5) }
        assertFalse(detached.isOpen)
        assertEquals(1, backend.eventsLog.count { it == "destroy:101" })

        val live = LiveVt.open(fd = 5, grid = Grid(80, 24), backend = backend)
        backend.failNextAttach = true
        assertThrows(IllegalStateException::class.java) { live.park() }
        assertFalse(live.isOpen)
        assertEquals(1, backend.eventsLog.count { it == "destroy:102" })
    }

    @Test fun captureHistoryCombinesAboveVisibleAndBelowWithAnchor() {
        val backend = FakeVtBackend()
        val live = LiveVt.open(fd = 5, grid = Grid(80, 24), backend = backend)
        val captured = live.captureHistory(requireNotNull(live.frame()))
        assertEquals(listOf("old-1", "old-2", "ok", "below-1"), captured.page.lines)
        assertEquals(2, captured.page.row)
        assertTrue(captured.scrolled)

        // Empty above/below produces only the visible frame with scrolled = false.
        backend.above = emptyList()
        backend.below = emptyList()
        val minimal = live.captureHistory(requireNotNull(live.frame()))
        assertEquals(listOf("ok"), minimal.page.lines)
        assertEquals(0, minimal.page.row)
        assertFalse(minimal.scrolled)

        // Live descriptors must be non-negative.
        assertThrows(IllegalArgumentException::class.java) { live.reattach(-1) }
        assertThrows(IllegalArgumentException::class.java) { LiveVt.open(-1, Grid(80, 24), backend) }
        val detached = live.park()
        assertThrows(IllegalArgumentException::class.java) { detached.attach(-1) }
        detached.close()
    }

    @Test fun resetForSnapshotDetachesClearsSelectionFeedsCanRisAndReattachesOnFailure() {
        val backend = FakeVtBackend()
        val live = LiveVt.open(fd = 9, grid = Grid(80, 24), backend = backend)
        assertNotNull(live.frame())
        backend.eventsLog.clear()
        backend.fedChunks.clear()

        val payload = "\u001b[?1049hALT".encodeToByteArray()
        val frame = live.resetForSnapshot(fd = 9, payload = payload)
        assertNotNull(frame)
        assertEquals(
            listOf(
                "select:101:Clear",
                "attach:101:fd=-1",
                "feed:101:3",
                "feed:101:${payload.size}",
                "scroll:101:0",
                "frame:101:prev=false",
                "attach:101:fd=9",
            ),
            backend.eventsLog,
        )
        assertArrayEquals(byteArrayOf(0x18, 0x1b, 'c'.code.toByte()), backend.fedChunks[0])
        assertArrayEquals(payload, backend.fedChunks[1])
        assertFalse(backend.eventsLog.any { it.startsWith("destroy:") })

        // Even when frame() fails, fd is always reattached in finally and LiveVt stays open.
        backend.eventsLog.clear()
        backend.failNextFrame = true
        assertNull(live.resetForSnapshot(fd = 9, payload = byteArrayOf()))
        assertEquals("attach:101:fd=9", backend.eventsLog.last())
        assertTrue(live.isOpen)

        // Negative fd is rejected before mutating the handle.
        backend.eventsLog.clear()
        assertThrows(IllegalArgumentException::class.java) { live.resetForSnapshot(fd = -1, payload = byteArrayOf()) }
        assertTrue(backend.eventsLog.isEmpty())

        live.close()
        assertThrows(IllegalStateException::class.java) { live.resetForSnapshot(fd = 9, payload = byteArrayOf()) }
    }
}
