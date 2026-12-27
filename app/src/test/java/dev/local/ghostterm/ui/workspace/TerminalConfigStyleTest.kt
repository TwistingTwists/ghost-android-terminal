package dev.local.ghostterm.ui.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

/** The Terminal config screen's pure face decisions. */
class TerminalConfigStyleTest {
    @Test
    fun keepsTheReloadGlassFaceBrightWhenEnabled() {
        assertEquals(1f, configButtonFaceAlpha(enabled = true), 0.0001f)
    }

    @Test
    fun dimsTheReloadGlassFaceWhenBusy() {
        assertEquals(0.55f, configButtonFaceAlpha(enabled = false), 0.0001f)
    }
}
