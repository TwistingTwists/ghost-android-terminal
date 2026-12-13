package dev.local.ghostterm.ui.terminal

import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.SelectionEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A selection handle is drawn and dragged against the frame that was on screen when the gesture
 * started. The cell is resolved once from that frame, so a handle a newer frame cleared is an
 * ordinary "nothing to draw" instead of a failed not-null assertion during a repaint.
 */
class SelectionHandleTest {
    private fun frameWithSelection(start: Pair<Int, Int>?, end: Pair<Int, Int>?) =
        Frame(emptyList(), 0, null, selectionStart = start, selectionEnd = end)

    @Test
    fun eachHandleResolvesToItsOwnEndOfTheSelection() {
        val frame = frameWithSelection(start = 2 to 1, end = 7 to 3)

        assertEquals(2 to 1, selectionHandleCell(frame, SelectionEdit.MoveStart))
        assertEquals(7 to 3, selectionHandleCell(frame, SelectionEdit.MoveEnd))
    }

    @Test
    fun aSelectionWithNoEndsHasNoHandlesToDraw() {
        val frame = frameWithSelection(start = null, end = null)

        assertNull(selectionHandleCell(frame, SelectionEdit.MoveStart))
        assertNull(selectionHandleCell(frame, SelectionEdit.MoveEnd))
    }

    @Test
    fun aHalfClearedSelectionDrawsOnlyTheHandleThatSurvived() {
        val frame = frameWithSelection(start = 4 to 2, end = null)

        assertEquals(4 to 2, selectionHandleCell(frame, SelectionEdit.MoveStart))
        assertNull(selectionHandleCell(frame, SelectionEdit.MoveEnd))
    }
}
