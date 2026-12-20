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

    @Test fun shortButSeparableAreaStillSplitsCoincidentHandles() {
        // Height 20 with radius 7 leaves 6px between the inset-safe limits: tighter than 4r.
        val narrow = HandleArea(0, 0, 100, 20)
        val short = frame.copy(selectionStart = 0 to 0, selectionEnd = 0 to 0)
        val a = requireNotNull(narrow.position(short, SelectionEdit.MoveStart, 10, 20, 7f))
        val b = requireNotNull(narrow.position(short, SelectionEdit.MoveEnd, 10, 20, 7f))
        assertTrue(a.y >= 7f && a.y <= 13f)
        assertTrue(b.y >= 7f && b.y <= 13f)
        assertTrue("handles must separate", b.y > a.y)
        assertEquals(SelectionEdit.MoveStart, touchedHandle(short, true, a.x, a.y, 10, 20, narrow, 7f))
        assertEquals(SelectionEdit.MoveEnd, touchedHandle(short, true, b.x, b.y, 10, 20, narrow, 7f))
    }

    @Test fun tooNarrowAreaClampsWithoutThrowing() {
        val tiny = HandleArea(5, 5, 6, 6)
        val short = frame.copy(selectionStart = 0 to 0, selectionEnd = 0 to 0)
        val point = tiny.position(short, SelectionEdit.MoveStart, 10, 20, 7f)
        assertEquals(HandlePoint(5.5f, 5.5f), point)
        assertNotNull(tiny.position(short, SelectionEdit.MoveEnd, 10, 20, 7f))
        assertNull(HandleArea(5, 5, 5, 10).position(short, SelectionEdit.MoveStart, 10, 20, 7f))
    }

    @Test fun positionIntoMatchesPositionWithoutAllocatingPerHandle() {
        val out = FloatArray(4)
        assertTrue(area.positionInto(frame, SelectionEdit.MoveStart, 10, 20, 7f, out))
        assertEquals(HandlePoint(out[0], out[1]), area.position(frame, SelectionEdit.MoveStart, 10, 20, 7f))
        assertTrue(area.positionInto(frame, SelectionEdit.MoveEnd, 10, 20, 7f, out))
        assertEquals(HandlePoint(out[0], out[1]), area.position(frame, SelectionEdit.MoveEnd, 10, 20, 7f))
    }

    @Test fun joinIsDisabledForSingleLineSelections() {
        assertFalse(canJoinLines("single line"))
        assertFalse(canJoinLines(""))
        assertFalse(canJoinLines(null))
        assertTrue(canJoinLines("a\nb"))
    }
}
