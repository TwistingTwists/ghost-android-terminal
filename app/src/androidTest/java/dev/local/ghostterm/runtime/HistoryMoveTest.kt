package dev.local.ghostterm.runtime

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.vt.LiveVt
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryMoveTest {
    private fun withHistory(test: (LiveVt) -> Unit) {
        ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_WRITE_ONLY).use { fd ->
            LiveVt.open(fd.fd, Grid(14, 6), NativeVtBackend).use { vt ->
                val content = buildString {
                    repeat(20) { i ->
                        append("\u001b[31m$i \u001b[0m界🙂 e\u0301 ")
                        append("\u001b]8;;https://test.invalid/$i\u0007link\u001b]8;;\u0007")
                        append(" wrapped text\r\n")
                    }
                }
                vt.feed(content.encodeToByteArray())
                test(vt)
            }
        }
    }

    @Test fun keyboardHeightKeepsRowPositionsButANewWidthDoesNot() = withHistory { vt ->
        fun top() = requireNotNull(vt.frame()).let { requireNotNull(it.scrollBounds) to it.rows.first().joinToString("") { cell -> cell.text } }
        vt.scroll(-20)
        val (reading, text) = top()
        vt.scroll(0)
        for (rows in listOf(3, 6, 4)) {
            vt.resize(Grid(14, rows))
            val live = requireNotNull(vt.frame())
            val bounds = requireNotNull(live.scrollBounds)
            assertEquals(reading.origin, bounds.origin)
            requireNotNull(vt.moveHistory(live, (reading.position - bounds.position).toInt()))
            assertEquals(reading.position to text, top().let { (at, row) -> at.position to row })
            vt.scroll(0)
        }
        vt.resize(Grid(13, 4))
        assertTrue(top().first.origin > reading.position)
    }

    @Test fun oneLineMoveTransfersLessThanFivePercentOfADenseScreen() {
        val handle = Native.create(-1, 80, 40)
        try {
            val content = ("X".repeat(80) + "\r\n").repeat(100)
            HistoryNative.feed(handle, content.encodeToByteArray())
            val frame = requireNotNull(NativeVtBackend.frame(handle))
            val bounds = requireNotNull(frame.scrollBounds)
            val delta = requireNotNull(HistoryNative.move(handle, bounds.generation, bounds.offset, -1))
            val full = requireNotNull(Native.frame(handle))
            assertTrue("Transferred ${delta.size} of ${full.size} bytes", delta.size * 20 < full.size)
            android.util.Log.i("GhostScroll", "80x40 history bytes: one row=${delta.size} full=${full.size}")
        } finally {
            Native.destroy(handle)
        }
    }

    @Test fun overlappingRowsAreSharedAndIdenticalToFullExtraction() = withHistory { vt ->
        var frame = requireNotNull(vt.frame())
        val bottom = requireNotNull(frame.scrollBounds).maxOffset
        assertTrue(bottom > frame.rows.size)
        assertTrue(frame.continuedRows.isNotEmpty())
        assertTrue(frame.rows.any { row -> row.any { it.hyperlink != null } })
        for (delta in listOf(-1, -2, 2, Int.MIN_VALUE, -1, 1, 3, -2, Int.MAX_VALUE, 0)) {
            val oldOffset = requireNotNull(frame.scrollBounds).offset
            val moved = requireNotNull(vt.moveHistory(frame, delta))
            val actual = delta.coerceIn(-oldOffset, bottom - oldOffset)
            assertEquals(oldOffset + actual, requireNotNull(moved.scrollBounds).offset)
            assertEquals(vt.frame(), moved)
            if (actual == 0) assertSame(frame, moved)
            for (row in moved.rows.indices) {
                if (row + actual in frame.rows.indices) assertSame(frame.rows[row + actual], moved.rows[row])
            }
            frame = moved
        }
        assertTrue(vt.selectCell(1, 1, SelectionEdit.Begin))
        val selected = requireNotNull(vt.frame())
        assertNull(vt.moveHistory(frame, -1))
        val moved = requireNotNull(vt.moveHistory(selected, -1))
        assertEquals(vt.frame(), moved)
    }

    @Test fun previewsRestoreTheVtAndMatchTheNextMove() = withHistory { vt ->
        var before = requireNotNull(vt.frame())
        for (lines in listOf(-1, -3, 2, Int.MIN_VALUE, 2, Int.MAX_VALUE)) {
            val preview = requireNotNull(vt.moveHistory(before, lines, commit = false))
            assertEquals(before, vt.frame())
            val moved = requireNotNull(vt.moveHistory(before, lines))
            assertEquals(preview, moved)
            before = moved
        }
        assertNotNull(vt.moveHistory(before, -1, commit = false))
        vt.feed("new output\r\n".encodeToByteArray())
        val live = requireNotNull(vt.frame()?.scrollBounds)
        assertEquals(live.maxOffset, live.offset)
        assertNull(vt.moveHistory(before, -1, commit = false))
    }

    @Test fun outputResizeModeChangesAndAnotherMoveInvalidateStaleRequests() = withHistory { vt ->
        val first = requireNotNull(vt.frame())
        val moved = requireNotNull(vt.moveHistory(first, -1))
        assertNull(vt.moveHistory(first, -1))
        assertEquals(moved, vt.frame())
        vt.feed("more".encodeToByteArray())
        assertNull(vt.moveHistory(moved, -1))
        val updated = requireNotNull(vt.frame())
        vt.resize(Grid(20, 6, 8, 16))
        assertNull(vt.moveHistory(updated, -1))
        val resized = requireNotNull(vt.frame())
        vt.feed("\u001b[?1000h".encodeToByteArray())
        assertNull(vt.moveHistory(resized, -1))
        assertNull(requireNotNull(vt.frame()).scrollBounds)
        vt.feed("\u001b[?1000l\u001b[?1049h".encodeToByteArray())
        assertNull(requireNotNull(vt.frame()).scrollBounds)
        vt.feed("\u001b[?1049l".encodeToByteArray())
        assertNotNull(requireNotNull(vt.frame()).scrollBounds)
    }

    @Test fun sessionPublishesOnlyCurrentUncancelledMoves() = runBlocking {
        val script = "seq 1 40; echo READY; read input"
        val shell = PtyShell.open(SessionCommand(listOf("/system/bin/sh", "-c", script)), Grid(20, 6))
        try {
            shell.start { }
            val frame = withTimeout(8000) { shell.frame.first { "READY" in it.text() } }
            val count = shell.frames
            assertNull(shell.moveHistory(frame, -1) { false })
            assertNull(shell.moveHistory(frame.copy(), -1))
            assertSame(frame, shell.moveHistory(frame, 1))
            assertEquals(count, shell.frames)
            val preview = requireNotNull(shell.previewHistory(frame, -1))
            assertSame(frame, shell.frame.value)
            assertEquals(count, shell.frames)
            val moved = requireNotNull(shell.moveHistory(frame, -1))
            assertEquals(preview, moved)
            assertNull(shell.previewHistory(frame, -1))
            assertSame(moved, shell.frame.value)
            assertSame(frame.rows[0], moved.rows[1])
            assertNull(shell.moveHistory(frame, -1))
            shell.hold()
            assertNull(shell.previewHistory(moved, -1))
            assertNull(shell.moveHistory(moved, -1))
            assertEquals(count + 1, shell.frames)
        } finally {
            shell.close()
        }
        assertNull(shell.moveHistory(shell.frame.value, -1))
        assertNull(shell.previewHistory(shell.frame.value, -1))
    }

    @Test fun pruningKeepsPositionFixedUntilThePinnedRowLeavesOrTheGridResizes() {
        ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_WRITE_ONLY).use { fd ->
            LiveVt.open(fd.fd, Grid(80, 24), NativeVtBackend).use { vt ->
                val initial = buildString { for (i in 1..20_000) append("$i\r\n") }
                vt.feed(initial.encodeToByteArray())
                val live = requireNotNull(vt.frame())
                val pinned = requireNotNull(vt.moveHistory(live, -50))
                val pinnedBounds = requireNotNull(pinned.scrollBounds)
                val pinnedTop = pinned.rows.first().joinToString("") { it.text }.trim()

                var prunedFrame = pinned
                var next = 20_001
                var sawPrune = false
                repeat(400) {
                    if (sawPrune) return@repeat
                    val burst = buildString { repeat(5) { append("${next++}\r\n") } }
                    vt.feed(burst.encodeToByteArray())
                    val now = requireNotNull(vt.frame())
                    val bounds = requireNotNull(now.scrollBounds)
                    val top = now.rows.first().joinToString("") { it.text }.trim()
                    if (bounds.offset < pinnedBounds.offset) {
                        assertEquals(pinnedTop, top)
                        assertTrue("origin should grow on prune", bounds.origin > pinnedBounds.origin)
                        assertEquals(pinnedBounds.position, bounds.position)
                        val moved = requireNotNull(vt.moveHistory(now, -1))
                        assertEquals(vt.frame(), moved)
                        prunedFrame = moved
                        sawPrune = true
                    }
                }
                assertTrue("expected history prune within 2,000 extra lines", sawPrune)

                val movedBounds = requireNotNull(prunedFrame.scrollBounds)
                val movedTop = prunedFrame.rows.first().joinToString("") { it.text }.trim()
                var lostPinned = false
                repeat(400) {
                    if (lostPinned) return@repeat
                    val burst = buildString { repeat(5) { append("${next++}\r\n") } }
                    vt.feed(burst.encodeToByteArray())
                    val now = requireNotNull(vt.frame())
                    val bounds = requireNotNull(now.scrollBounds)
                    val top = now.rows.first().joinToString("") { it.text }.trim()
                    if (top != movedTop) {
                        assertTrue("position should advance once pinned row is pruned", bounds.position > movedBounds.position)
                        lostPinned = true
                    }
                }
                assertTrue("expected pinned row to be pruned", lostPinned)

                val beforeResize = requireNotNull(vt.frame()?.scrollBounds)
                vt.resize(Grid(79, 24, 8, 16))
                vt.resize(Grid(80, 24, 8, 16))
                val afterResize = requireNotNull(vt.frame()?.scrollBounds)
                assertTrue(
                    "resize should start a new epoch strictly above prior position",
                    afterResize.origin > beforeResize.position && afterResize.origin > requireNotNull(prunedFrame.scrollBounds).position,
                )
            }
        }
    }
}
