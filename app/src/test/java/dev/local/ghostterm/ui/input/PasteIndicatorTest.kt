package dev.local.ghostterm.ui.input

import dev.local.ghostterm.core.input.PasteState
import org.junit.Assert.*
import org.junit.Test

class PasteIndicatorTest {
    @Test fun spinnerDoesNotInventProgressOrClaimCompletion() {
        val state = PasteState.Copying(1572864)
        assertEquals("| Copying 1.5 MiB", pasteLabel(state, 0))
        assertEquals("/ Copying 1.5 MiB", pasteLabel(state, 1))
        assertEquals("! Image saved. Path not sent.", pasteLabel(PasteState.SavedOnly, 1))
        assertEquals("+ Path sent", pasteLabel(PasteState.PathSent, 1))
    }
}
