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
    private val guard = GuardedSelection(
        lock = Any(),
        onScreen = { flow.value },
        apply = { _, _, edit -> edits.add(edit) },
        applyRange = { error("Unexpected range") },
        readText = { "ab" },
        publish = {},
    )

    @Test fun equalRepaintAfterIntermediateFrameAcceptsFirstHold() {
        flow.value = displayed.copy(background = 1)
        flow.value = displayed.copy()
        assertNotSame(displayed, flow.value)
        assertNotNull(guard.beginDisplayed(displayed, flow.value, 0, 0, null))
        assertEquals(listOf(SelectionEdit.Begin), edits)
    }

    @Test fun cursorPaintDoesNotInvalidateTheDisplayedCells() {
        flow.value = displayed.copy(cursor = 1 to 0, cursorStyle = CursorStyle.Block, cursorBlinking = false)
        assertNotNull(guard.beginDisplayed(displayed, flow.value, 0, 0, null))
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
        )
        for (changed in changes) {
            flow.value = changed
            assertNull(guard.beginDisplayed(displayed, flow.value, 0, 0, null))
        }
        assertEquals(emptyList<SelectionEdit>(), edits)
    }

    @Test fun runtimeRejectsAReplacementAfterCaptureEvenIfRepaintedIdentically() {
        val captured = flow.value
        flow.value = displayed.copy(background = 1)
        flow.value = displayed.copy()
        assertNull(guard.beginDisplayed(displayed, captured, 0, 0, null))
        assertEquals(emptyList<SelectionEdit>(), edits)
    }
}
