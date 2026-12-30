package dev.local.ghostterm.ui.terminal

import android.view.KeyEvent
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import org.junit.Assert.*
import org.junit.Test

class TerminalBoundaryTest {
    @Test fun translateKeyDownMapsPasteSpecialCtrlAndAltText() {
        assertEquals(
            HardwareKeyAction.Paste,
            translateKeyDown(KeyEvent.KEYCODE_V, shift = true, ctrl = true, alt = false, unicodeChar = 'V'.code),
        )
        assertEquals(
            HardwareKeyAction.Paste,
            translateKeyDown(KeyEvent.KEYCODE_PASTE, shift = false, ctrl = false, alt = false, unicodeChar = 0),
        )
        assertEquals(
            HardwareKeyAction.Special(TerminalKey.Up, KeyModifiers(shift = true, ctrl = false, alt = true)),
            translateKeyDown(KeyEvent.KEYCODE_DPAD_UP, shift = true, ctrl = false, alt = true, unicodeChar = 0),
        )
        assertEquals(
            HardwareKeyAction.Text("\u0003"),
            translateKeyDown(KeyEvent.KEYCODE_C, shift = false, ctrl = true, alt = false, unicodeChar = 0),
        )
        assertEquals(
            HardwareKeyAction.Text("\u001bx"),
            translateKeyDown(KeyEvent.KEYCODE_X, shift = false, ctrl = false, alt = true, unicodeChar = 'x'.code),
        )
        assertEquals(
            HardwareKeyAction.Text("a"),
            translateKeyDown(KeyEvent.KEYCODE_A, shift = false, ctrl = false, alt = false, unicodeChar = 'a'.code),
        )
        assertNull(translateKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, shift = true, ctrl = false, alt = false, unicodeChar = 0))
    }

    @Test fun hardwareBackspaceStaysAPlainBackspace() {
        assertEquals(
            HardwareKeyAction.Special(TerminalKey.Backspace, KeyModifiers()),
            translateKeyDown(KeyEvent.KEYCODE_DEL, shift = false, ctrl = false, alt = false, unicodeChar = 0),
        )
        assertEquals(
            HardwareKeyAction.Special(TerminalKey.Backspace, KeyModifiers(ctrl = true)),
            translateKeyDown(KeyEvent.KEYCODE_DEL, shift = false, ctrl = true, alt = false, unicodeChar = 0),
        )
        assertEquals(
            HardwareKeyAction.Special(TerminalKey.Backspace, KeyModifiers(alt = true)),
            translateKeyDown(KeyEvent.KEYCODE_DEL, shift = false, ctrl = false, alt = true, unicodeChar = 0),
        )
    }

    @Test fun selectionGeometryClampsHandlesAndSnapsWideChars() {
        val wideRow = listOf(
            Cell("a", 0, 0, 0, 1),
            Cell("中", 0, 0, 0, 2),
            Cell("", 0, 0, 0, 0),
            Cell("b", 0, 0, 0, 1),
        )
        val frame = Frame(
            rows = listOf(wideRow),
            background = 0,
            cursor = null,
            selectionStart = 0 to 0,
            selectionEnd = 1 to 0,
        )
        // Clicking continuation column 2 snaps back to wide-char lead column 1.
        assertEquals(1 to 0, cellAt(frame, x = 25f, y = 5f, cellWidth = 10, cellHeight = 20))
        // Out-of-bounds coordinates clamp cleanly.
        assertEquals(3 to 0, cellAt(frame, x = 999f, y = 999f, cellWidth = 10, cellHeight = 20))
        assertEquals(0 to 0, cellAt(null, x = -10f, y = -10f, cellWidth = 10, cellHeight = 20))

        // Start handle at col 0 clamps to radius; end handle accounts for span=2 at col 1 -> anchorX=30 + radius.
        val start = requireNotNull(HandleArea(0, 0, 200, 100).position(frame, SelectionEdit.MoveStart, 10, 20, 7f))
        val end = requireNotNull(HandleArea(0, 0, 200, 100).position(frame, SelectionEdit.MoveEnd, 10, 20, 7f))
        assertEquals(7f, start.x, 0.01f)
        assertEquals(27f, start.y, 0.01f)
        assertEquals(37f, end.x, 0.01f)
        assertEquals(27f, end.y, 0.01f)

        // Hit-testing finds the nearest handle within 3*radius and returns null when unselected or far.
        assertEquals(SelectionEdit.MoveEnd, touchedHandle(frame, true, 36f, 26f, 10, 20, HandleArea(0, 0, 200, 100), 7f))
        assertNull(touchedHandle(frame, false, 36f, 26f, 10, 20, HandleArea(0, 0, 200, 100), 7f))
        assertNull(touchedHandle(frame, true, 180f, 90f, 10, 20, HandleArea(0, 0, 200, 100), 7f))

        // Drag edit and edge scroll direction.
        assertEquals(SelectionEdit.MoveStart, resolveDragEdit(null, column = 1, row = 0, anchorColumn = 2, anchorRow = 0))
        assertEquals(SelectionEdit.MoveEnd, resolveDragEdit(null, column = 3, row = 0, anchorColumn = 2, anchorRow = 0))
        assertEquals(SelectionEdit.MoveStart, resolveDragEdit(SelectionEdit.MoveStart, column = 5, row = 5, anchorColumn = 2, anchorRow = 0))
        assertEquals(EdgeScrollDirection.Up, edgeScrollDirection(5f, cellHeight = 20, viewHeight = 100))
        assertEquals(EdgeScrollDirection.Down, edgeScrollDirection(85f, cellHeight = 20, viewHeight = 100))
        assertNull(edgeScrollDirection(50f, cellHeight = 20, viewHeight = 100))
    }

    @Test fun handleDragSeparatesPendingSlopFromLockedHandle() {
        val attempt = dev.local.ghostterm.ui.terminal.selection.SelectionAttempt(
            edit = { _, _, _ -> true },
            text = { "hi" },
            clear = {},
            copy = {},
        )
        val pending = HandleDrag.Active(
            attempt = attempt,
            target = DragTarget.Pending(anchorColumn = 4, anchorRow = 2, touchX = 100f, touchY = 200f),
            fromHandle = false,
            offsetX = 0f,
            offsetY = 0f,
            column = 4,
            row = 2,
        )
        assertNull(pending.handle)
        assertTrue(pending.withinSlop(103f, 204f, touchSlop = 10))
        assertFalse(pending.withinSlop(120f, 200f, touchSlop = 10))
        assertEquals(SelectionEdit.MoveStart, pending.resolveEdit(column = 2, row = 2))
        assertEquals(SelectionEdit.MoveEnd, pending.resolveEdit(column = 6, row = 2))

        val locked = pending.copy(target = DragTarget.Handle(SelectionEdit.MoveStart))
        assertEquals(SelectionEdit.MoveStart, locked.handle)
        assertFalse(locked.withinSlop(100f, 200f, touchSlop = 10))
        assertEquals(SelectionEdit.MoveStart, locked.resolveEdit(column = 9, row = 9))
    }
}
