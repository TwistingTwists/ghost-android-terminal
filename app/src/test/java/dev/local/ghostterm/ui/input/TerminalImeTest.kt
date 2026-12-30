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
    fun aTapAfterTheFirstRepeatGraceStartsAFreshHold() {
        val ime = TerminalIme()
        ime.committed("alpha ".repeat(20))
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = 0))

        // 700 ms later is past the initial long-press grace, so this is a fresh press.
        val fresh = BackspaceHold.FIRST_REPEAT_GRACE_MS + 50L
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = fresh))
        var now = fresh
        while (now + 50L < fresh + BackspaceHold.HOLD_TO_WORD_MS) {
            now += 50L
            assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = now))
        }
        // Word time counts from the fresh press, not the earlier tap.
        assertEquals(
            listOf(wordBackspace),
            ime.delete(before = 1, after = 0, now = fresh + BackspaceHold.HOLD_TO_WORD_MS),
        )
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
    fun aLongPressDelayBeforeFastRepeatsReachesWordsAtThreeSeconds() {
        val ime = TerminalIme()
        ime.committed("alpha ".repeat(20))
        val press = 2_000L

        // The press, then the first repeat after Android's ~500 ms long-press delay.
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = press))
        var now = press + 500L
        assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = now))

        while (now + 50L < press + BackspaceHold.HOLD_TO_WORD_MS) {
            now += 50L
            assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = now))
        }
        assertEquals(
            listOf(wordBackspace),
            ime.delete(before = 1, after = 0, now = press + BackspaceHold.HOLD_TO_WORD_MS),
        )
    }

    @Test
    fun aQuickTapAfterAWordHoldDeletesOneCharacter() {
        for (retapDelay in listOf(100L, 250L)) {
            val ime = TerminalIme()
            ime.committed("alpha ".repeat(20))
            val start = 1_000L
            for (elapsed in 0L until BackspaceHold.HOLD_TO_WORD_MS step 50L) {
                assertEquals(listOf(backspace), ime.delete(before = 1, after = 0, now = start + elapsed))
            }
            val wordAt = start + BackspaceHold.HOLD_TO_WORD_MS
            assertEquals(listOf(wordBackspace), ime.delete(before = 1, after = 0, now = wordAt))
            val afterWord = "alpha ".repeat(9)
            assertEquals(afterWord, ime.beforeCursor(400))

            val tap = ime.delete(before = 1, after = 0, now = wordAt + retapDelay)
            assertEquals("re-tap after $retapDelay ms must be a character", listOf(backspace), tap)
            assertEquals(afterWord.dropLast(1), ime.beforeCursor(400))
        }
    }

    @Test
    fun releasingBackspaceStopsImmediatelyAndALaterTapIsOneCharacter() {
        val ime = TerminalIme()
        ime.committed("alpha ".repeat(20))
        val start = 10_000L
        var last = start

        for (elapsed in 0L..3_200L step 50L) {
            val expected = if (elapsed < BackspaceHold.HOLD_TO_WORD_MS) listOf(backspace) else listOf(wordBackspace)
            assertEquals(expected, ime.delete(before = 1, after = 0, now = start + elapsed))
            last = start + elapsed
        }

        // Release produces no trailing action: the mirror only changes when the keyboard asks.
        val afterRelease = "alpha ".repeat(5)
        assertEquals(afterRelease, ime.beforeCursor(400))
        assertEquals(afterRelease, ime.beforeCursor(400))

        // A release gap ends the hold, so the next request is a fresh single-character tap.
        val tap = ime.delete(before = 1, after = 0, now = last + 250L)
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
    fun enterAndResetLineClearTheMirroredLineAndTheHold() {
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

        ime.resetLine()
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

    @Test
    fun suspendingInputPreservesTheMirrorAndResetsCompositionAndHold() {
        val compositionIme = TerminalIme()
        compositionIme.composing("hel")
        compositionIme.resetInput()
        assertEquals("hel", compositionIme.beforeCursor(100))
        assertEquals(listOf(ImeOutput.Text("lo")), compositionIme.composing("lo"))
        assertEquals("hello", compositionIme.beforeCursor(100))

        val holdIme = TerminalIme()
        holdIme.committed("alpha ".repeat(20))
        for (elapsed in 0L..3_000L step 50L) {
            holdIme.delete(before = 1, after = 0, now = elapsed)
        }
        holdIme.resetInput()
        assertEquals("alpha ".repeat(9), holdIme.beforeCursor(400))
        assertEquals(listOf(backspace), holdIme.delete(before = 1, after = 0, now = 3_050L))
        assertEquals("alpha ".repeat(9).dropLast(1), holdIme.beforeCursor(400))
    }

    @Test
    fun wordDeletionDropsTheStagedCompositionToo() {
        val ime = TerminalIme()
        val staged = "alpha ".repeat(20)
        ime.composing(staged)
        for (elapsed in 0L until BackspaceHold.HOLD_TO_WORD_MS step 50L) {
            ime.delete(before = 1, after = 0, now = elapsed)
        }
        assertEquals(listOf(wordBackspace), ime.delete(before = 1, after = 0, now = BackspaceHold.HOLD_TO_WORD_MS))
        assertEquals("alpha ".repeat(9), ime.beforeCursor(200))

        // The keyboard still has the surviving line staged; typing must not resend backspaces for
        // the word the shell already deleted.
        assertEquals(listOf(ImeOutput.Text("ha")), ime.composing("alpha ".repeat(9) + "ha"))
        assertEquals("alpha ".repeat(9) + "ha", ime.beforeCursor(200))
    }

    @Test
    fun hardwareEditingUpdatesTheMirroredLine() {
        val ime = TerminalIme()
        ime.committed("abc")
        ime.hardwareText("def")
        assertEquals("abcdef", ime.beforeCursor(100))
        ime.hardwareBackspace()
        assertEquals("abcde", ime.beforeCursor(100))
        ime.hardwareBackspace(word = true)
        assertEquals("", ime.beforeCursor(100))
        ime.hardwareText("one\ntwo")
        assertEquals("two", ime.beforeCursor(100))
        ime.hardwareEnter()
        assertEquals("", ime.beforeCursor(100))
    }

    @Test
    fun hardwareBackspaceKeepsStagedTextInSync() {
        val ime = TerminalIme()
        ime.composing("ab")
        ime.hardwareBackspace()
        assertEquals("a", ime.beforeCursor(100))
        assertEquals(listOf(ImeOutput.Text("c")), ime.composing("ac"))
        assertEquals("ac", ime.beforeCursor(100))

        val wordIme = TerminalIme()
        wordIme.composing("hello world")
        wordIme.hardwareBackspace(word = true)
        assertEquals("hello ", wordIme.beforeCursor(100))
        assertEquals(listOf(ImeOutput.Text("again")), wordIme.composing("hello again"))
        assertEquals("hello again", wordIme.beforeCursor(100))
    }
}
