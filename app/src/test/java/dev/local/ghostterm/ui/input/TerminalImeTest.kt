package dev.local.ghostterm.ui.input

import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.TerminalKey
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Holding Backspace over an SSH session depends on two things the keyboard can observe: the keys
 * reach the shell, and `getTextBeforeCursor` still reports real text while anything is left to
 * delete. A tap deletes one character, a short hold keeps repeating characters, and after three
 * seconds each repeat deletes a word, stopping the moment the keyboard stops asking.
 */
class TerminalImeTest {
    private val backspace = ImeOutput.Key(TerminalKey.Backspace, KeyModifiers())
    private val wordBackspace = ImeOutput.Key(TerminalKey.Backspace, KeyModifiers(alt = true))

    @Test
    fun aTapDeletesOneCharacter() {
        val ime = TerminalIme()
        assertEquals(listOf(ImeOutput.Text("abc")), ime.committed("abc"))

        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 100))
        assertEquals("ab", ime.beforeCursor(100))
    }

    @Test
    fun holdingUnderThreeSecondsRepeatsCharacterDeletes() {
        val line = "x".repeat(100)
        val ime = TerminalIme()
        ime.committed(line)

        var requests = 0
        for (elapsed in 0L..2_900L step 50L) {
            assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 1_000L + elapsed))
            requests++
        }
        assertEquals(59, requests)
        assertEquals(line.dropLast(59), ime.beforeCursor(200))
    }

    @Test
    fun holdingPastThreeSecondsDeletesWholeWords() {
        val ime = TerminalIme()
        ime.committed("one two three four five six seven eight nine ten")
        val start = 5_000L

        // Thirty character deletes at 100 ms intervals leave "one two three four".
        for (step in 0 until 30) {
            assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = start + step * 100L))
        }
        assertEquals("one two three four", ime.beforeCursor(200))

        assertEquals(listOf(wordBackspace), ime.delete(before = 1, after = 0, now = start + 3_000L))
        assertEquals("one two three ", ime.beforeCursor(200))
        assertEquals(listOf(wordBackspace), ime.delete(before = 1, after = 0, now = start + 3_100L))
        assertEquals("one two ", ime.beforeCursor(200))
        assertEquals(listOf(wordBackspace), ime.delete(before = 1, after = 0, now = start + 3_200L))
        assertEquals("one ", ime.beforeCursor(200))
        assertEquals(listOf(wordBackspace), ime.delete(before = 1, after = 0, now = start + 3_300L))
        assertEquals("", ime.beforeCursor(200))
    }

    @Test
    fun releasingBackspaceStopsImmediatelyAndALaterTapIsOneCharacter() {
        val ime = TerminalIme()
        ime.committed("alpha ".repeat(20))
        val start = 10_000L
        var last = start

        for (elapsed in 0L..3_200L step 100L) {
            val expected = if (elapsed < BackspaceHold.HOLD_TO_WORD_MS) listOf(backspace) else listOf(wordBackspace)
            assertEquals(expected, ime.delete(before = 1, after = 0, now = start + elapsed))
            last = start + elapsed
        }

        // Release produces no trailing action: the mirror only changes when the keyboard asks.
        val afterRelease = "alpha ".repeat(12)
        assertEquals(afterRelease, ime.beforeCursor(400))
        assertEquals(afterRelease, ime.beforeCursor(400))

        // A release gap ends the hold, so the next request is a fresh single-character tap.
        val tap = ime.delete(before = 1, after = 0, now = last + BackspaceHold.HOLD_GAP_MS + 1)
        assertEquals(listOf(backspace), tap)
        assertEquals(afterRelease.dropLast(1), ime.beforeCursor(400))
    }

    @Test
    fun multiCharacterAndForwardDeletesKeepTheirBehaviourAndResetTheHold() {
        val ime = TerminalIme()
        ime.committed("abcdefg")
        for (elapsed in 0L..3_000L step 100L) {
            ime.delete(before = 1, after = 0, now = elapsed)
        }

        assertEquals(
            listOf(backspace, backspace, backspace),
            ime.delete(before = 3, after = 0, now = 3_010L),
        )
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 3_020L))

        assertEquals(
            listOf(ImeOutput.Key(TerminalKey.Delete, KeyModifiers())),
            ime.delete(before = 0, after = 1, now = 3_030L),
        )
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 3_040L))
    }

    @Test
    fun textEditsResetTheHold() {
        val ime = TerminalIme()
        ime.committed("abcdef")
        for (elapsed in 0L..3_000L step 100L) {
            ime.delete(before = 1, after = 0, now = elapsed)
        }

        ime.composing("x")
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 3_100L))

        ime.committed("y")
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 3_200L))

        ime.finishComposing()
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 3_300L))
    }

    @Test
    fun enterAndResetClearTheMirroredLineAndTheHold() {
        val ime = TerminalIme()
        ime.committed("echo hi")
        ime.delete(before = 1, after = 0, now = 0)

        assertEquals(
            listOf(ImeOutput.Key(TerminalKey.Enter, KeyModifiers())),
            ime.enter(),
        )
        assertEquals("", ime.beforeCursor(100))

        ime.committed("next")
        assertEquals("next", ime.beforeCursor(100))
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 100))
        assertEquals("nex", ime.beforeCursor(100))

        ime.reset()
        assertEquals("", ime.beforeCursor(100))
    }

    @Test
    fun aCommittedNewlineStartsAFreshMirroredLine() {
        val ime = TerminalIme()
        assertEquals(listOf(ImeOutput.Text("echo hi\r")), ime.committed("echo hi\n"))
        assertEquals("", ime.beforeCursor(100))

        ime.committed("a\nb")
        assertEquals("b", ime.beforeCursor(100))
    }

    @Test
    fun theMirrorTracksComposingWithoutDoubleCounting() {
        val ime = TerminalIme()
        assertEquals(listOf(ImeOutput.Text("hel")), ime.composing("hel"))
        assertEquals(listOf(ImeOutput.Text("lo")), ime.composing("hello"))
        assertEquals("hello", ime.beforeCursor(100))

        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 1))
        assertEquals("hell", ime.beforeCursor(100))

        assertEquals(listOf(ImeOutput.Text("o")), ime.composing("hello"))
        assertEquals("hello", ime.beforeCursor(100))
        assertEquals(emptyList<ImeOutput>(), ime.committed("hello"))
        assertEquals("hello", ime.beforeCursor(100))
    }

    @Test
    fun autocorrectBackspacesAndRetypesInTheMirror() {
        val ime = TerminalIme()
        ime.composing("teh")

        assertEquals(
            listOf(backspace, backspace, ImeOutput.Text("he")),
            ime.committed("the"),
        )
        assertEquals("the", ime.beforeCursor(100))
    }

    @Test
    fun theKeyboardSeesOnlyTextThatIsStillLeftToDelete() {
        val ime = TerminalIme()
        ime.committed("abc")
        assertEquals("abc", ime.beforeCursor(20))
        assertEquals("bc", ime.beforeCursor(2))
        assertEquals("", ime.beforeCursor(0))

        ime.delete(before = 1, after = 0, now = 0)
        ime.delete(before = 1, after = 0, now = 50)
        assertEquals("a", ime.beforeCursor(20))

        ime.delete(before = 1, after = 0, now = 100)
        assertEquals("", ime.beforeCursor(20))
    }

    @Test
    fun emojiCountAsOneCharacterInTheMirror() {
        val ime = TerminalIme()
        ime.committed("a\uD83D\uDE00")
        ime.delete(before = 1, after = 0, now = 0)
        assertEquals("a", ime.beforeCursor(100))
    }
}
