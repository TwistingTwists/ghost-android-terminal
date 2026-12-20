package dev.local.ghostterm.ui.terminal.selection

import dev.local.ghostterm.core.SelectionEdit
import org.junit.Assert.*
import org.junit.Test

class SelectionSessionTest {
    private var ends = 0
    private var clears = 0
    private var edits = 0
    private val written = mutableListOf<String>()
    private val session = SelectionSession { ends++ }
    private fun attempt(
        text: String?,
        accepts: Boolean = true,
        active: () -> Boolean = { true },
        adjusts: (Int, Int) -> Boolean = { _, _ -> false },
    ) = SelectionAttempt(
        edit = { _, _, _ -> edits++; accepts },
        text = { text },
        clear = { clears++ },
        copy = { written.add(it) },
        isActive = active,
        adjustBounds = { left, right -> adjusts(left, right) },
    )

    @Test fun lateDismissMoveAndCopyCannotAffectNextAttempt() {
        val first = attempt("one")
        val second = attempt("two")
        session.begin { first }
        assertTrue(session.startDrag(first))
        assertTrue(session.dragging)
        session.begin { second }
        assertFalse(session.dragging)
        session.clear(first)
        assertFalse(session.move(first, 0, 1, SelectionEdit.MoveStart))
        session.copy(first)
        assertSame(second, session.current)
        assertEquals(0, edits)
        assertEquals(1, ends)
        session.copy(second)
        session.copy(second)
        assertEquals(listOf("two"), written)
        // The superseded attempt's source clear never runs, only the copied attempt clears.
        assertEquals(1, clears)
    }

    @Test fun lostAnchorsAndStalePreviewFailClosed() {
        val invalid = attempt(null, false)
        session.begin { invalid }
        assertTrue(session.startDrag(invalid))
        assertFalse(session.move(invalid, 0, 1, SelectionEdit.MoveEnd))
        assertNull(session.current)
        val updated = attempt("updated")
        session.begin { updated }
        assertEquals(SelectionCopy.Stale, session.copy(updated, "previous", "joined"))
        assertTrue(written.isEmpty())
        assertNull(session.current)
        assertEquals(2, ends)
    }

    @Test fun cancelledDragKeepsValidSelectionAndExplicitJoinCopiesOnce() {
        val current = attempt("a\nb")
        session.begin { current }
        assertTrue(session.startDrag(current))
        session.endDrag(current)
        assertFalse(session.dragging)
        assertSame(current, session.current)
        assertEquals(SelectionCopy.Copied, session.copy(current, "a\nb", "ab"))
        assertEquals(listOf("ab"), written)
        assertEquals(1, ends)
    }

    @Test fun failedBeginLeavesOldAttemptAndItsUiAlone() {
        val old = attempt("old")
        assertTrue(session.begin { old })
        assertFalse(session.begin { null })
        assertSame(old, session.current)
        assertEquals(0, ends)
        assertEquals(0, clears)
    }

    @Test fun replacingAttemptReleasesOldUiWithoutClearingNewReaderSelection() {
        val reader = mutableListOf("first")
        val first = SelectionAttempt(
            edit = { _, _, _ -> true },
            text = { reader.joinToString("") },
            clear = { clears++; reader.clear() },
            copy = { written.add(it) },
        )
        val second = SelectionAttempt(
            edit = { _, _, _ -> true },
            text = { reader.joinToString("") },
            clear = { reader.clear() },
            copy = { written.add(it) },
        )
        session.begin { first }
        assertTrue(session.begin {
            reader.clear()
            reader.add("second")
            second
        })
        assertSame(second, session.current)
        assertEquals(1, ends)
        assertEquals(0, clears)
        assertTrue(reader.contains("second"))
        assertEquals(SelectionCopy.Copied, session.copy(second))
        assertEquals(listOf("second"), written)
    }

    @Test fun reconcileEndsOnlyInactiveAttempt() {
        var live = true
        val current = attempt("text", active = { live })
        session.begin { current }
        session.reconcile()
        assertSame(current, session.current)
        live = false
        session.reconcile()
        assertNull(session.current)
        assertEquals(1, clears)
        assertEquals(1, ends)
    }

    @Test fun adjustBoundsUsesNewCallbackAndFailsClosed() {
        var bounds: Pair<Int, Int>? = null
        val adjusted = attempt("x", adjusts = { left, right -> bounds = left to right; true })
        session.begin { adjusted }
        assertTrue(session.adjustBounds(adjusted, 1, 4))
        assertEquals(1 to 4, bounds)
        assertSame(adjusted, session.current)
        val rejected = attempt("x", adjusts = { _, _ -> false })
        session.begin { rejected }
        assertFalse(session.adjustBounds(rejected, 0, 2))
        assertNull(session.current)
    }
}
