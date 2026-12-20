package dev.local.ghostterm.ui.terminal

import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.SelectionEdit
import org.junit.Assert.*
import org.junit.Test

class SelectionHandlesTest {
    private val area = HandleArea(130, 60, 310, 240)
    private val frame = Frame(emptyList(), 0, null, selectionStart = 10 to 1, selectionEnd = 32 to 13)

    @Test fun visibleEdgesIncludePanAndGestureInsets() {
        assertEquals(HandlePoint(137f, 67f), area.position(frame, SelectionEdit.MoveStart, 10, 20, 7f))
        assertEquals(HandlePoint(303f, 233f), area.position(frame, SelectionEdit.MoveEnd, 10, 20, 7f))
        assertEquals(SelectionEdit.MoveEnd, touchedHandle(frame, true, 303f, 233f, 10, 20, area, 7f))
        assertNull(touchedHandle(frame, true, 339f, 265f, 10, 20, area, 7f))
    }

    @Test fun bothEndsRemainReachableAtTheSameInset() {
        val short = frame.copy(selectionEnd = frame.selectionStart)
        val a = requireNotNull(area.position(short, SelectionEdit.MoveStart, 10, 20, 7f))
        val b = requireNotNull(area.position(short, SelectionEdit.MoveEnd, 10, 20, 7f))
        assertEquals(14f, b.y - a.y, 0.01f)
        assertEquals(SelectionEdit.MoveStart, touchedHandle(short, true, a.x, a.y, 10, 20, area, 7f))
        assertEquals(SelectionEdit.MoveEnd, touchedHandle(short, true, b.x, b.y, 10, 20, area, 7f))
    }
}
