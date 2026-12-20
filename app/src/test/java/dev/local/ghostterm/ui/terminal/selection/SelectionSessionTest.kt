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
    private fun attempt(text: String?, accepts: Boolean = true) = SelectionAttempt(
        edit = { _, _, _ -> edits++; accepts },
        text = { text },
        clear = { clears++ },
        copy = { written.add(it) },
    )

    @Test fun lateDismissMoveAndCopyCannotAffectNextAttempt() {
        val first = attempt("one")
        val second = attempt("two")
        session.begin { first }
        session.dragging = true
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
        assertEquals(2, clears)
    }

    @Test fun lostAnchorsAndStalePreviewFailClosed() {
        val invalid = attempt(null, false)
        session.begin { invalid }
        session.dragging = true
        assertFalse(session.move(invalid, 0, 1, SelectionEdit.MoveEnd))
        assertNull(session.current)
        val updated = attempt("updated")
        session.begin { updated }
        session.copy(updated, "previous", "joined")
        assertTrue(written.isEmpty())
        assertNull(session.current)
        assertEquals(2, ends)
    }

    @Test fun cancelledDragKeepsValidSelectionAndExplicitJoinCopiesOnce() {
        val current = attempt("a\nb")
        session.begin { current }
        session.dragging = true
        session.dragging = false
        assertSame(current, session.current)
        session.copy(current, "a\nb", "ab")
        assertEquals(listOf("ab"), written)
        assertEquals(1, ends)
    }
}
