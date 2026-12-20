package dev.local.ghostterm.ui.terminal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.SelectionEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FrozenScreenTest {
    @Test fun manualColumnsClipReverseDragAndResetOnNewSelection() {
        val source = Frame(listOf(row("one  first"), row("two second")), Color.BLACK, null)
        val screen = FrozenScreen(source, renderer, false)
        screen.select(9, 1, SelectionEdit.Begin)
        screen.select(0, 0, SelectionEdit.MoveEnd)
        screen.select(0, 2, SelectionEdit.AdjustBounds)
        assertEquals("one\ntwo", screen.copy())
        assertEquals(2 to 1, screen.frame.selectionStart)
        assertEquals(false, screen.select(8, 3, SelectionEdit.AdjustBounds))
        assertEquals("one\ntwo", screen.copy())
        screen.select(4, 1, SelectionEdit.Begin)
        screen.select(9, 1, SelectionEdit.MoveEnd)
        assertEquals("second", screen.copy())
    }

    private val renderer = TerminalRenderer(InstrumentationRegistry.getInstrumentation().targetContext, 13f)
    private fun row(text: String) = text.map {
        Cell(it.toString(), Color.WHITE, Color.BLACK, 0)
    }

    @Test fun frozenDragAndLinkUseTheSamePaneForHandlesHighlightAndCopy() {
        val wide = listOf(Cell("界", Color.WHITE, Color.BLACK, 0, 2), Cell("", Color.WHITE, Color.BLACK, 0, 0))
        val source = Frame(
            listOf(wide + row(" │one"), row("abc│two"), row("def│end"), row("───┴───"), row("outside")),
            Color.BLACK, null, continuedRows = setOf(1),
        )
        val screen = FrozenScreen(source, renderer, false)
        val (width, height) = screen.cellSize()
        fun render() = Bitmap.createBitmap(7 * width, 5 * height, Bitmap.Config.ARGB_8888).also {
            screen.draw(Canvas(it))
        }
        val before = render()
        assertEquals(source.text(), screen.copy())
        screen.select(1, 0, SelectionEdit.Begin)
        screen.select(6, 4, SelectionEdit.MoveEnd)
        assertEquals(0 to 0, screen.frame.selectionStart)
        assertEquals(2 to 2, screen.frame.selectionEnd)
        assertEquals("界\nabc\ndef", screen.copy())
        val after = render()
        assertNotEquals(before.getPixel(width, height), after.getPixel(width, height))
        assertEquals(before.getPixel(width * 5, height), after.getPixel(width * 5, height))
        screen.select(CellRange(4 to 0, 6 to 0))
        screen.select(0, 4, SelectionEdit.MoveEnd)
        assertEquals("one\ntwo\ne", screen.copy())
        screen.select(0, 0, SelectionEdit.Clear)
        assertEquals(source.text(), screen.copy())
    }

    @Test fun ordinaryFrozenSelectionKeepsTheTouchedCellAndSoftWraps() {
        val source = Frame(listOf(row("abc"), row("def")), Color.BLACK, null, continuedRows = setOf(1))
        val screen = FrozenScreen(source, renderer, false)
        screen.select(1, 0, SelectionEdit.Begin)
        assertEquals("b", screen.copy())
        screen.select(1, 1, SelectionEdit.MoveEnd)
        assertEquals("bcde", screen.copy())
    }
}
