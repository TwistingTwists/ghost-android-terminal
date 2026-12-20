package dev.local.ghostterm.ui.terminal.selection

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.vt.SelectionRows
import org.junit.Assert.assertEquals
import org.junit.Test

class SelectionPreviewTest {
    @Test fun onlySelectedBreaksAreRemoved() {
        val raw = "abcdefghijklmnopqrstuvwxyz0\n123456789end\n\n  next \n  line\n"
        val preview = LinePreview(raw)
        assertEquals(raw, preview.text())
        preview.change(0, true)
        assertEquals("abcdefghijklmnopqrstuvwxyz0123456789end\n\n  next \n  line\n", preview.text())
        preview.change(3, true)
        assertEquals("abcdefghijklmnopqrstuvwxyz0123456789end\n\n  next   line\n", preview.text())
        preview.change(0, false)
        preview.change(3, false)
        assertEquals(raw, preview.text())
    }

    @Test fun columnPreviewUsesCellsInEitherDragDirection() {
        val row = listOf(Cell("界", 0, 0, 0, 2), Cell("", 0, 0, 0, 0), Cell("x", 0, 0, 0, 1))
        val preview = requireNotNull(ColumnPreview.create(Frame(listOf(row, row), 0, null,
            selectionStart = 2 to 1, selectionEnd = 0 to 0)))
        assertEquals(0..2, preview.initial)
        assertEquals("界\n界", preview.text(0, 1))
        assertEquals("界x\n界x", preview.text(0, 2))
    }

    @Test fun previewKeepsPartialRowsAndClampsBothDirectionsAtTheWalls() {
        val rows = listOf("abcdef", "ghijkl", "mnopqr").map { row -> row.map { Cell(it.toString(), 0, 0, 0) } }
        val frame = Frame(rows, 0, null, selectionStart = 3 to 0, selectionEnd = 2 to 2,
            selectionColumns = 2..4, continuedRows = setOf(1))
        for (grid in listOf(frame, frame.copy(selectionStart = 2 to 2, selectionEnd = 3 to 0))) {
            val preview = requireNotNull(ColumnPreview.create(grid))
            assertEquals("defghijkl\nmno", preview.text(0, 5))
            assertEquals("b\nh\nn", preview.text(1, 1))
            assertEquals("de\nhijk\nno", preview.text(1, 4))
            assertEquals("ef\nkl\nq", preview.text(4, 5))
        }
        val single = requireNotNull(ColumnPreview.create(frame.copy(selectionEnd = 1 to 0)))
        assertEquals("bcd", single.text(0, 5))
        assertEquals("e", single.text(4, 5))
    }

    @Test fun partialEndpointsDoNotShrinkPaneWalls() {
        val row = List(8) { Cell("x", 0, 0, 0) }
        val frame = Frame(listOf(row), 0, null, selectionStart = 3 to 0, selectionEnd = 4 to 0)
        assertEquals(0..7, ColumnPreview.create(frame)?.initial)
        assertEquals(2..6, ColumnPreview.create(frame.copy(selectionColumns = 2..6))?.initial)
        assertEquals(null, ColumnPreview.create(frame.copy(rows = emptyList())))
        assertEquals(null, ColumnPreview.create(frame.copy(selectionStart = null)))
        assertEquals(null, ColumnPreview.create(frame.copy(selectionColumns = 2..8)))
    }

    @Test fun fullWidthTrailingSpacesTrimOnlyOnUnwrappedRowsAndEmptyRowsReturnBlank() {
        val rows = listOf("a b  ", "c d  ").map { row -> row.map { Cell(it.toString(), 0, 0, 0) } }
        val unwrapped = Frame(rows, 0, null, selectionStart = 0 to 0, selectionEnd = 4 to 1)
        assertEquals("a b\nc d", SelectionRows.preview(unwrapped, 0..4).text())
        val continued = unwrapped.copy(continuedRows = setOf(1))
        assertEquals("a b  c d", SelectionRows.preview(continued, 0..4).text())
        val lastWraps = unwrapped.copy(lastRowWraps = true)
        assertEquals("a b\nc d  ", SelectionRows.preview(lastWraps, 0..4).text())
        assertEquals("", SelectionRows(Frame(emptyList(), 0, null), 0..0, IntArray(0)).text())
    }
}
