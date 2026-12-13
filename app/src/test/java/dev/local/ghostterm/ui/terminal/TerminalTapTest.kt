package dev.local.ghostterm.ui.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `reveal_on_tap` is what makes a keyboard-only bar reachable from the terminal. The shipped
 * default is true and must keep showing the keyboard on a plain tap; a tap a mouse-mode program
 * consumed is not a plain terminal tap.
 */
class TerminalTapTest {
    @Test
    fun theShippedDefaultRevealsTheKeyboardOnAPlainTap() {
        assertTrue(tapShowsKeyboard(revealOnTap = true, consumed = false))
    }

    @Test
    fun turningRevealOffLeavesAPlainTapAlone() {
        assertFalse(tapShowsKeyboard(revealOnTap = false, consumed = false))
    }

    @Test
    fun aRemoteMouseClickCanAlsoRevealTheKeyboard() {
        assertTrue(tapShowsKeyboard(revealOnTap = true, consumed = true, remote = true))
        assertFalse(tapShowsKeyboard(revealOnTap = false, consumed = true, remote = true))
    }

    @Test
    fun aConsumedLocalTapKeepsItsShippedBehaviourEitherWay() {
        assertFalse(tapShowsKeyboard(revealOnTap = true, consumed = true))
        assertFalse(tapShowsKeyboard(revealOnTap = false, consumed = true))
    }
}
