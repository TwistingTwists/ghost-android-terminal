package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CursorStyle
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.GuardedSelection
import dev.local.ghostterm.core.ScrollBounds
import dev.local.ghostterm.core.SelectionEdit
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test

class SelectionBeginTest {
    private val displayed = Frame(
        listOf(listOf(Cell("a", 0, 0, 0), Cell("b", 0, 0, 0))), 0, null,
        scrollBounds = ScrollBounds(0, 0, 1L, 0L),
    )
    private val flow = MutableStateFlow(displayed)
    private val edits = mutableListOf<SelectionEdit>()
    private val lock = Any()
    private val guard = GuardedSelection(
        lock = lock,
        onScreen = { check(Thread.holdsLock(lock)); flow.value },
        apply = { _, _, edit -> check(Thread.holdsLock(lock)); edits.add(edit) },
        applyRange = { error("Unexpected range") },
        readText = { "ab" },
        publish = {},
    )

    @Test fun equalRepaintAfterIntermediateFrameAcceptsFirstHold() {
        flow.value = displayed.copy(background = 1)
        flow.value = displayed.copy(scrollBounds = ScrollBounds(0, 0, 3L, 0L))
        assertNotSame(displayed, flow.value)
        assertNotNull(guard.begin(displayed, 0, 0, null))
        assertEquals(listOf(SelectionEdit.Begin), edits)
    }

    @Test fun cursorPaintDoesNotInvalidateTheDisplayedCells() {
        flow.value = displayed.copy(cursor = 1 to 0, cursorStyle = CursorStyle.Block, cursorBlinking = false)
        assertNotNull(guard.begin(displayed, 0, 0, null))
        assertEquals(listOf(SelectionEdit.Begin), edits)
    }

    @Test fun changedContentBoundsSelectionOrHistoryIsRejectedWithoutRetry() {
        val changes = listOf(
            displayed.copy(rows = listOf(displayed.rows.single().reversed())),
            displayed.copy(background = 1),
            displayed.copy(selectionStart = 0 to 0, selectionEnd = 0 to 0, hasSelection = true),
            displayed.copy(selectionColumns = 0..0),
            displayed.copy(continuedRows = setOf(0)),
            displayed.copy(lastRowWraps = true),
            displayed.copy(scrollBounds = ScrollBounds(1, 2, 3L, 4L)),
            displayed.copy(scrollBounds = ScrollBounds(0, 0, 3L, 1L)),
            displayed.copy(scrollBounds = ScrollBounds(0, 2, 3L, 0L)),
            displayed.copy(scrollBounds = null),
        )
        for (changed in changes) {
            flow.value = changed
            assertNull(guard.begin(displayed, 0, 0, null))
        }
        assertEquals(emptyList<SelectionEdit>(), edits)
    }

    @Test fun alternateScreenRepaintAcceptsCursorChangeButRejectsScreenSwitch() {
        val alternate = displayed.copy(scrollBounds = null)
        flow.value = alternate.copy(cursor = 1 to 0)
        assertNotNull(guard.begin(alternate, 0, 0, null))
        flow.value = displayed
        assertNull(guard.begin(alternate, 0, 0, null))
        assertEquals(listOf(SelectionEdit.Begin), edits)
    }
}
