package dev.local.ghostterm.ui.input

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Keyboard input over an SSH session is only as good as the bytes it produces: a keyboard that
 * stages a word and reports deletions against it must still erase a character on the remote shell.
 * Gboard with suggestions off commits one character at a time, which is the path that already
 * worked; the others arrive as composing text and `deleteSurroundingText` variants.
 */
class TerminalCompositionTest {
    private val composition = TerminalComposition()

    @Test
    fun gboardCommitsEachCharacterStraightThrough() {
        assertEquals(CompositionEdit(text = "a"), composition.committed("a"))
        assertEquals(CompositionEdit(text = "b"), composition.committed("b"))
    }

    @Test
    fun aGrowingWordSendsOnlyTheNewTail() {
        assertEquals(CompositionEdit(text = "a"), composition.composing("a"))
        assertEquals(CompositionEdit(text = "b"), composition.composing("ab"))
        assertEquals(CompositionEdit(text = "c"), composition.composing("abc"))
    }

    @Test
    fun backspaceDuringAWordErasesOneCharacterOnTheShell() {
        composition.composing("ab")

        assertEquals(CompositionEdit(backspaces = 1), composition.deleted(before = 1, after = 0))
    }

    @Test
    fun typingAfterBackspaceSendsOnlyWhatTheShellIsMissing() {
        composition.composing("helo")
        composition.deleted(before = 1, after = 0)

        assertEquals(CompositionEdit(text = "lo"), composition.composing("hello"))
    }

    @Test
    fun autocorrectRetypesTheCorrectedTail() {
        composition.composing("teh")

        assertEquals(CompositionEdit(backspaces = 2, text = "he"), composition.committed("the"))
    }

    @Test
    fun aRecomposedWordReplacesTheChangedTail() {
        composition.composing("abcd")

        assertEquals(CompositionEdit(backspaces = 2, text = "XY"), composition.composing("abXY"))
    }

    @Test
    fun aCommitAfterADeletionLeavesNothingStaged() {
        composition.composing("helo")
        composition.deleted(before = 1, after = 0)

        assertEquals(CompositionEdit(text = "lo"), composition.committed("hello"))
        assertEquals(CompositionEdit(text = "x"), composition.committed("x"))
    }

    @Test
    fun endingAWordWithoutACommitSendsNothingTwice() {
        composition.composing("ab")
        composition.reset()

        assertEquals(CompositionEdit(text = "c"), composition.committed("c"))
    }

    @Test
    fun aDeletionLargerThanTheStagedWordSendsEachKeyAndForgetsTheWord() {
        composition.composing("ab")

        assertEquals(CompositionEdit(backspaces = 5), composition.deleted(before = 5, after = 0))
        assertEquals(CompositionEdit(text = "c"), composition.composing("c"))
    }

    @Test
    fun aForwardDeleteDoesNotResendText() {
        composition.composing("ab")

        assertEquals(CompositionEdit(deletes = 1), composition.deleted(before = 0, after = 1))
        assertEquals(CompositionEdit(text = "c"), composition.composing("abc"))
    }

    @Test
    fun aWholeLineDeletionStopsAtTheKeyLimit() {
        composition.composing("ab")

        assertEquals(CompositionEdit(backspaces = 64), composition.deleted(before = 4096, after = 0))
    }

    @Test
    fun anEmojiIsOneCharacterToBackspace() {
        composition.composing("\uD83D\uDE00")

        assertEquals(CompositionEdit(backspaces = 1), composition.deleted(before = 1, after = 0))
        assertEquals(CompositionEdit(text = "\uD83D\uDE00a"), composition.composing("\uD83D\uDE00a"))
    }

    @Test
    fun aDifferentEmojiIsReplacedWhole() {
        composition.composing("a\uD83D\uDE00")

        assertEquals(CompositionEdit(backspaces = 1, text = "\uD83D\uDE01"), composition.composing("a\uD83D\uDE01"))
    }

    @Test
    fun aSharedHighSurrogateIsNotASharedCharacter() {
        composition.composing("\uD83D\uDE00")

        assertEquals(CompositionEdit(backspaces = 1, text = "\uD83D\uDE01"), composition.composing("\uD83D\uDE01"))
    }

    @Test
    fun aNegativeDeletionSendsNothing() {
        composition.composing("ab")

        assertEquals(CompositionEdit(), composition.deleted(before = -1, after = -1))
        assertEquals(CompositionEdit(text = "c"), composition.composing("abc"))
    }

    @Test
    fun aStagedWordDroppedByAResetIsNeverCommittedLater() {
        // A session that goes down drops the half-typed word instead of holding it for the next
        // shell: after the reset the keyboard starts over, so committing "word" sends all of it.
        composition.composing("wor")
        composition.reset()

        assertEquals(CompositionEdit(text = "word"), composition.committed("word"))
    }

    @Test
    fun forgetDropsTrailingCodePointsIncludingSurrogatePairs() {
        composition.composing("ab\uD83D\uDE00c")
        composition.forget(2)

        assertEquals(CompositionEdit(text = "x"), composition.composing("abx"))

        composition.forget(100)
        assertEquals(CompositionEdit(text = "fresh"), composition.composing("fresh"))
    }
}
