package dev.local.ghostterm.ui

import dev.local.ghostterm.control.ControlServer
import dev.local.ghostterm.ui.workspace.adbForwardCommand
import dev.local.ghostterm.ui.workspace.downloadBar
import dev.local.ghostterm.ui.workspace.maskedToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The strings and arguments the Control tab and the Distros rows hand to the screen. They are pure
 * functions, so the values the user copies and the bar an install draws are covered here rather
 * than by eye on a device.
 */
class ControlStringsTest {
    @Test
    fun theForwardCommandForwardsTheControlPortOnBothSides() {
        assertEquals("adb forward tcp:4739 tcp:4739", adbForwardCommand(ControlServer.PORT))
    }

    @Test
    fun aHiddenTokenShowsOneBulletPerCharacterGroupedInEights() {
        assertEquals("••••", maskedToken("abcd"))
        assertEquals("64 bullets in 8 groups of 8", 71, maskedToken("a".repeat(64)).length)
        assertEquals("8 groups", 8, maskedToken("a".repeat(64)).split(" ").size)
    }

    @Test
    fun anEmptyTokenStillDrawsOneBullet() {
        assertEquals("•", maskedToken(""))
    }

    @Test
    fun aKnownTotalDrawsTheFractionAndTheAmountOnce() {
        val bar = downloadBar(bytes = 1_000_000_000, total = 2_000_000_000)
        assertEquals(0.5f, bar.progress ?: -1f, 0.0001f)
        assertFalse(bar.indeterminate)
        assertEquals("1.0 GB of 2.0 GB · 50%", bar.footerLabel)
    }

    @Test
    fun anUnknownTotalDrawsTheIndeterminateBarAndNoFooter() {
        listOf(null, 0L, -1L).forEach { total ->
            val bar = downloadBar(bytes = 12_000_000, total = total)
            assertNull("progress for total $total", bar.progress)
            assertTrue("indeterminate for total $total", bar.indeterminate)
            assertNull("footer for total $total", bar.footerLabel)
        }
    }

    @Test
    fun aTransferThatOvershootsItsTotalStopsAtFull() {
        val bar = downloadBar(bytes = 3_000_000_000, total = 2_000_000_000)
        assertEquals(1f, bar.progress ?: 0f, 0.0001f)
        assertEquals("3.0 GB of 2.0 GB · 100%", bar.footerLabel)
    }
}
