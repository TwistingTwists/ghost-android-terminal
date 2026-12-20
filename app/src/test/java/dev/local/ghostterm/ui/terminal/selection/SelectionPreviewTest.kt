package dev.local.ghostterm.ui.terminal.selection

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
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
        val preview = ColumnPreview(Frame(listOf(row, row), 0, null,
            selectionStart = 2 to 1, selectionEnd = 0 to 0))
        assertEquals(0..2, preview.initial)
        assertEquals("界\n界", preview.text(0, 1))
        assertEquals("界x\n界x", preview.text(0, 2))
    }
}
