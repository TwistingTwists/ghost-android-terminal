package dev.local.ghostterm.runtime

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.vt.LiveVt
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PaneSelectionTest {
    @Test fun tmuxStatusLineOutsideUnframedSplit() = screen(
        "alpha   │right",
        "beta    │neighbor",
        "gamma   │more",
        "        │",
        "        │",
        "        │",
        "last    │end",
        "[probe] 0:shell",
    ) {
        assertTrue(selectCell(2, 0, SelectionEdit.Begin))
        assertTrue(selectCell(14, 1, SelectionEdit.MoveEnd))
        assertEquals("alpha\nbeta", selectionText())
        assertTrue(selectCell(10, 1, SelectionEdit.Begin))
        assertEquals("neighbor", selectionText())
    }

    private fun screen(vararg lines: String, test: LiveVt.() -> Unit) {
        ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_WRITE_ONLY).use { fd ->
            LiveVt.open(fd.fd, Grid(17, 8), NativeVtBackend).use { vt ->
                vt.feed(lines.joinToString("\r\n").encodeToByteArray())
                vt.test()
            }
        }
    }

    private fun nativeScreen(vararg lines: String, test: (Long) -> Unit) {
        val handle = Native.create(-1, 17, 8)
        try {
            HistoryNative.feed(handle, lines.joinToString("\r\n").encodeToByteArray())
            test(handle)
        } finally {
            Native.destroy(handle)
        }
    }

    private fun Long.text(): String? = Native.selectionText(this)?.decodeToString()

    @Test fun nestedSplitClipsHighlightHandlesAndTextToTheTouchedPane() = screen(
        "┌───────┬───────┐",
        "│alpha  │first  │",
        "│bravo  │second │",
        "│charlie├───────┤",
        "│delta  │third  │",
        "│echo   │fourth │",
        "└───────┴───────┘",
    ) {
        assertTrue(selectCell(2, 1, SelectionEdit.Begin))
        assertEquals("alpha", selectionText())
        assertTrue(selectCell(13, 7, SelectionEdit.MoveEnd))
        assertEquals("alpha\nbravo\ncharlie\ndelta\necho", selectionText())
        val frame = requireNotNull(frame())
        assertEquals(1 to 1, frame.selectionStart)
        assertEquals(7 to 5, frame.selectionEnd)
        assertEquals(frame.rows[1][1].background, frame.rows[3][7].background)
        assertNotEquals(frame.rows[3][7].background, frame.rows[3][8].background)
        assertNotEquals(frame.rows[3][7].background, frame.rows[2][9].background)
        assertTrue(selectCell(10, 2, SelectionEdit.Begin))
        assertTrue(selectCell(1, 0, SelectionEdit.MoveStart))
        assertTrue(selectCell(16, 7, SelectionEdit.MoveEnd))
        assertEquals("first\nsecond", selectionText())
        assertTrue(selectCell(10, 5, SelectionEdit.Begin))
        assertTrue(selectCell(0, 0, SelectionEdit.MoveStart))
        assertEquals("third\nfourth", selectionText())
    }

    @Test fun unframedDividerUsesCellWidthsAndAllowsPartialRows() = screen(
        "界面  │right",
        "middle│other",
        "finish│last",
        "──────┴──────────",
        "next",
    ) {
        assertTrue(selectCell(2, 0, SelectionEdit.Begin))
        assertEquals("界面", selectionText())
        assertTrue(selectCell(2, 0, SelectionEdit.MoveStart))
        assertTrue(selectCell(2, 2, SelectionEdit.MoveEnd))
        assertEquals("面\nmiddle\nfin", selectionText())
        assertTrue(selectRange(CellRange(7 to 0, 11 to 0)))
        assertEquals("right", selectionText())
        assertTrue(selectCell(1, 1, SelectionEdit.Begin))
        resize(Grid(22, 8, 8, 16))
        assertNull(requireNotNull(frame()).selectionStart)
        assertTrue(selectionText().isNullOrEmpty())
    }

    @Test fun horizontalRuleBoundsTheDragButAnIsolatedBarIsOrdinaryText() = screen(
        "a │ b",
        "top",
        "─────────────────",
        "bottom",
        "$ echo hello",
    ) {
        assertTrue(selectCell(0, 0, SelectionEdit.Begin))
        assertEquals("a │ b", selectionText())
        assertTrue(selectCell(16, 4, SelectionEdit.MoveEnd))
        assertEquals("a │ b\ntop", selectionText())
        assertTrue(selectCell(4, 4, SelectionEdit.Begin))
        assertEquals("echo hello", selectionText())
    }

    @Test fun linkSelectionAndHandleDragRespectTheNewPane() = screen(
        "┌───────────┬───┐",
        "│https://a.b│one│",
        "│next       │two│",
        "├───────────┤x  │",
        "│lower      │end│",
        "└───────────┴───┘",
    ) {
        assertTrue(selectCell(13, 1, SelectionEdit.Begin))
        assertTrue(selectRange(CellRange(1 to 1, 11 to 1)))
        assertEquals("https://a.b", selectionText())
        assertTrue(selectCell(16, 7, SelectionEdit.MoveEnd))
        assertEquals("https://a.b\nnext", selectionText())
        assertEquals(11 to 2, requireNotNull(frame()).selectionEnd)
        assertTrue(selectRange(CellRange(1 to 4, 15 to 5)))
        assertEquals("lower", selectionText())
        assertEquals(11 to 4, requireNotNull(frame()).selectionEnd)
    }

    @Test fun ambiguousBarsPreserveShellCommandSelection() = screen(
        "a │ b",
        "c │ d",
        "$ echo hello",
    ) {
        assertTrue(selectCell(0, 0, SelectionEdit.Begin))
        assertEquals("a │ b", selectionText())
        assertTrue(selectCell(3, 2, SelectionEdit.Begin))
        assertEquals("echo hello", selectionText())
    }

    @Test fun alignedTableBarsWithoutAnchoredEndsStayOrdinaryText() = screen(
        "item1 │ price1",
        "item2 │ price2",
        "item3 │ price3",
    ) {
        assertTrue(selectCell(2, 1, SelectionEdit.Begin))
        assertEquals("item2 │ price2", selectionText())
        assertTrue(selectCell(13, 2, SelectionEdit.MoveEnd))
        assertEquals("item2 │ price2\nitem3 │ price3", selectionText())
        val frame = requireNotNull(frame())
        assertEquals(13 to 2, frame.selectionEnd)
        assertNotEquals(frame.rows[0][10].background, frame.rows[1][10].background)
        assertEquals(frame.rows[1][10].background, frame.rows[2][10].background)
    }

    @Test fun searchPastTableBarFindsEnclosingWallAndClipsBothAxes() = screen(
        "┌───────┬───────┐",
        "│a │ b  │right  │",
        "│c │ d  │more   │",
        "│e │ f  │last   │",
        "└───────┴───────┘",
    ) {
        assertTrue(selectCell(1, 1, SelectionEdit.Begin))
        assertTrue(selectCell(10, 3, SelectionEdit.MoveEnd))
        assertEquals("a │ b\nc │ d\ne │ f", selectionText())
        val frame = requireNotNull(frame())
        assertEquals(7 to 3, frame.selectionEnd)
        assertEquals(frame.rows[1][3].background, frame.rows[2][3].background)
        assertNotEquals(frame.rows[1][7].background, frame.rows[1][9].background)
    }

    @Test fun shortWallAnchoredAtBothJunctionsStillSplits() = screen(
        "┌───┬───┐",
        "│ab │cd │",
        "└───┴───┘",
    ) {
        assertTrue(selectCell(1, 1, SelectionEdit.Begin))
        assertEquals("ab", selectionText())
        assertTrue(selectCell(6, 1, SelectionEdit.MoveEnd))
        assertEquals("ab", selectionText())
        assertEquals(3 to 1, requireNotNull(frame()).selectionEnd)
        assertTrue(selectCell(5, 1, SelectionEdit.Begin))
        assertEquals("cd", selectionText())
    }

    @Test fun manualColumnBoundsAreInclusiveReversibleAndClip() = nativeScreen(
        "head │ tail",
        "left │ right",
        "more │ other",
        "$ ",
    ) { handle ->
        assertTrue(Native.selectCell(handle, 1, 1, SelectionEdit.Begin.ordinal))
        assertEquals("left │ right", handle.text())
        assertTrue(Native.selectCell(handle, 0, 4, 4))
        assertEquals("left", handle.text())
        assertFalse(Native.selectCell(handle, 5, 3, 4))
        assertFalse(Native.selectCell(handle, 0, 17, 4))
        assertTrue(Native.selectCell(handle, 10, 2, SelectionEdit.MoveEnd.ordinal))
        assertEquals("left\nmore", handle.text())
        // Widening is explicit and does not silently grow the existing selection.
        assertTrue(Native.selectCell(handle, 0, 16, 4))
        assertTrue(Native.selectCell(handle, 10, 2, SelectionEdit.MoveEnd.ordinal))
        assertEquals("left │ right\nmore │ othe", handle.text())
    }
}
