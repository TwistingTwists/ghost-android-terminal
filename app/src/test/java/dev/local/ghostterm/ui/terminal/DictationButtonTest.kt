package dev.local.ghostterm.ui.terminal

import dev.local.ghostterm.core.dictation.DictationCorrection
import dev.local.ghostterm.core.dictation.DictationDraft
import dev.local.ghostterm.core.dictation.DictationEngineTag
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.InsertFailure
import dev.local.ghostterm.core.dictation.ReviewTail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin checks for the dictation dock: visibility, slot freezing, setup prompt and review actions.
 */
class DictationButtonTest {
    @Test
    fun dockVisibilityCoversDockedDictationStatesOnly() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val correction = DictationCorrection(draft, "ls")

        assertFalse(isDictationDockVisible(DictationState.Idle))
        assertFalse(isDictationDockVisible(DictationState.PermissionDenied))
        // The capsule is there from the tap, before the microphone opens or a word is decoded.
        assertTrue(isDictationDockVisible(DictationState.Starting))
        assertTrue(isDictationDockVisible(DictationState.Recording("")))
        assertTrue(isDictationDockVisible(DictationState.Recording("   ")))
        assertTrue(isDictationDockVisible(DictationState.Recording("ls")))
        assertTrue(isDictationDockVisible(DictationState.Review(draft, tail = ReviewTail.Decoding)))
        assertTrue(isDictationDockVisible(DictationState.Review(draft, tail = ReviewTail.Ready)))
        // An armed insert and a finished one report on the mic key and leave the terminal clear.
        assertFalse(isDictationDockVisible(DictationState.Review(draft, tail = ReviewTail.ArmedInsert)))
        assertFalse(isDictationDockVisible(DictationState.Inserted("rec-1", "ls")))
        assertTrue(isDictationDockVisible(DictationState.Failure.NoSpeech()))
        assertTrue(isDictationDockVisible(DictationState.Failure.Transcription("boom")))
        assertFalse(isDictationDockVisible(DictationState.Saving(correction, failed = false)))
        assertTrue(isDictationDockVisible(DictationState.Saving(correction, failed = true)))
    }

    @Test
    fun setupPromptReducerCoversAllTransitions() {
        val closed = SetupPromptState.Closed
        val offeredPhonon = SetupPromptState.Offered("phonon")
        val offeredWhistle = SetupPromptState.Offered("whistle")
        val pickingPhonon = SetupPromptState.PickingArchive("phonon")

        assertEquals(offeredPhonon, reduceSetupPrompt(closed, SetupPromptEvent.Open("phonon")))
        assertEquals(offeredWhistle, reduceSetupPrompt(offeredPhonon, SetupPromptEvent.Open("whistle")))
        assertEquals(pickingPhonon, reduceSetupPrompt(pickingPhonon, SetupPromptEvent.Open("whistle")))

        assertEquals(closed, reduceSetupPrompt(closed, SetupPromptEvent.StartImport))
        assertEquals(pickingPhonon, reduceSetupPrompt(offeredPhonon, SetupPromptEvent.StartImport))
        assertEquals(pickingPhonon, reduceSetupPrompt(pickingPhonon, SetupPromptEvent.StartImport))

        assertEquals(closed, reduceSetupPrompt(closed, SetupPromptEvent.ArchiveResult("phonon")))
        assertEquals(offeredPhonon, reduceSetupPrompt(offeredPhonon, SetupPromptEvent.ArchiveResult("whistle")))
        assertEquals(offeredPhonon, reduceSetupPrompt(pickingPhonon, SetupPromptEvent.ArchiveResult("phonon")))
        assertEquals(closed, reduceSetupPrompt(pickingPhonon, SetupPromptEvent.ArchiveResult("whistle")))

        assertEquals(closed, reduceSetupPrompt(closed, SetupPromptEvent.Dismiss))
        assertEquals(closed, reduceSetupPrompt(offeredPhonon, SetupPromptEvent.Dismiss))
        assertEquals(pickingPhonon, reduceSetupPrompt(pickingPhonon, SetupPromptEvent.Dismiss))

        assertEquals(closed, reduceSetupPrompt(closed, SetupPromptEvent.Installed("phonon")))
        assertEquals(closed, reduceSetupPrompt(offeredPhonon, SetupPromptEvent.Installed("phonon")))
        assertEquals(offeredPhonon, reduceSetupPrompt(offeredPhonon, SetupPromptEvent.Installed("whistle")))
        assertEquals(pickingPhonon, reduceSetupPrompt(pickingPhonon, SetupPromptEvent.Installed("phonon")))

        assertEquals(closed, reduceSetupPrompt(closed, SetupPromptEvent.ActiveEngineChanged("whistle")))
        assertEquals(offeredPhonon, reduceSetupPrompt(offeredPhonon, SetupPromptEvent.ActiveEngineChanged("phonon")))
        assertEquals(closed, reduceSetupPrompt(offeredPhonon, SetupPromptEvent.ActiveEngineChanged("whistle")))
        assertEquals(pickingPhonon, reduceSetupPrompt(pickingPhonon, SetupPromptEvent.ActiveEngineChanged("whistle")))
    }

    @Test
    fun setupPromptEncodingRoundTripsAndRejectsMalformedInput() {
        assertEquals(emptyList<String>(), encodeSetupPrompt(SetupPromptState.Closed))
        assertEquals(listOf("o", "phonon"), encodeSetupPrompt(SetupPromptState.Offered("phonon")))
        assertEquals(listOf("p", "whistle"), encodeSetupPrompt(SetupPromptState.PickingArchive("whistle")))

        assertEquals(SetupPromptState.Closed, decodeSetupPrompt(encodeSetupPrompt(SetupPromptState.Closed)))
        assertEquals(SetupPromptState.Offered("phonon"), decodeSetupPrompt(encodeSetupPrompt(SetupPromptState.Offered("phonon"))))
        assertEquals(SetupPromptState.PickingArchive("whistle"), decodeSetupPrompt(encodeSetupPrompt(SetupPromptState.PickingArchive("whistle"))))

        assertEquals(SetupPromptState.Closed, decodeSetupPrompt(emptyList()))
        assertEquals(SetupPromptState.Closed, decodeSetupPrompt(listOf("o")))
        assertEquals(SetupPromptState.Closed, decodeSetupPrompt(listOf("o", "")))
        assertEquals(SetupPromptState.Closed, decodeSetupPrompt(listOf("p", "")))
        assertEquals(SetupPromptState.Closed, decodeSetupPrompt(listOf("x", "phonon")))
        assertEquals(SetupPromptState.Closed, decodeSetupPrompt(listOf("o", "phonon", "extra")))
    }

    @Test
    fun dockSlotFreezesCardAcrossInvisibleTransitionsAndSupportsInterruption() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val correction = DictationCorrection(draft, "ls")
        val review = DictationState.Review(draft, tail = ReviewTail.Ready)
        val inserted = DictationState.Inserted("rec-1", "ls")
        val savingSilent = DictationState.Saving(correction, failed = false)
        val recording = DictationState.Recording("hello")

        var slot: DockSlot = DockSlot.Hidden
        assertEquals(DockSlot.Hidden, advanceDockSlot(slot, DictationState.Idle))

        slot = advanceDockSlot(slot, review)
        assertEquals(DockSlot.Active(review), slot)

        // Inserting from the sheet makes it leave at once; no card reports the insert.
        slot = advanceDockSlot(slot, inserted)
        assertEquals(DockSlot.Exiting(review), slot)

        // Multiple consecutive invisible states preserve the frozen card without flickering.
        slot = advanceDockSlot(slot, savingSilent)
        assertEquals(DockSlot.Exiting(review), slot)
        slot = advanceDockSlot(slot, DictationState.Idle)
        assertEquals(DockSlot.Exiting(review), slot)

        // Exit completes cleanly.
        assertEquals(DockSlot.Hidden, finishDockExit(slot))
        assertEquals(DockSlot.Hidden, finishDockExit(DockSlot.Hidden))

        // Exit interrupted by a new visible state resumes Active, and stale finishDockExit is ignored.
        val interrupted = advanceDockSlot(slot, recording)
        assertEquals(DockSlot.Active(recording), interrupted)
        assertEquals(DockSlot.Active(recording), finishDockExit(interrupted))
    }

    @Test
    fun directInsertShowsTheCapsuleThenLeavesTheTerminalClear() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val listening = DictationState.Recording("")
        val heard = DictationState.Recording("ls")
        val armed = DictationState.Review(draft, tail = ReviewTail.ArmedInsert)
        val inserted = DictationState.Inserted("rec-1", "ls")

        var slot = advanceDockSlot(DockSlot.Hidden, DictationState.Starting)
        assertEquals(DockSlot.Active(DictationState.Starting), slot)
        slot = advanceDockSlot(slot, listening)
        assertEquals(DockSlot.Active(listening), slot)
        slot = advanceDockSlot(slot, heard)
        assertEquals(DockSlot.Active(heard), slot)

        // The mic tap arms the insert: the capsule leaves frozen on its last words.
        slot = advanceDockSlot(slot, armed)
        assertEquals(DockSlot.Exiting(heard), slot)
        slot = advanceDockSlot(slot, inserted)
        assertEquals(DockSlot.Exiting(heard), slot)
        slot = advanceDockSlot(slot, DictationState.Idle)
        assertEquals(DockSlot.Exiting(heard), slot)
        assertEquals(DockSlot.Hidden, finishDockExit(slot))

        // A paste that fails brings the take back as a sheet, even mid exit.
        val failed = DictationState.Review(draft, tail = ReviewTail.Ready, error = InsertFailure("Terminal busy"))
        assertEquals(DockSlot.Active(failed), advanceDockSlot(DockSlot.Exiting(heard), failed))
        assertEquals(DockSlot.Active(failed), advanceDockSlot(DockSlot.Hidden, failed))

        // So does leaving the app during the armed tail, which disarms it.
        val disarmed = DictationState.Review(draft, tail = ReviewTail.Decoding)
        assertEquals(DockSlot.Active(disarmed), advanceDockSlot(DockSlot.Exiting(heard), disarmed))

        // A new take inside the exit reuses the card as the listening capsule.
        assertEquals(
            DockSlot.Active(DictationState.Starting),
            advanceDockSlot(DockSlot.Exiting(heard), DictationState.Starting),
        )
    }

    @Test
    fun armingFromTheReviewSheetClosesTheSheet() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val decoding = DictationState.Review(draft, tail = ReviewTail.Decoding)
        val armed = DictationState.Review(draft, tail = ReviewTail.ArmedInsert)

        val sheet = advanceDockSlot(DockSlot.Hidden, decoding)
        assertEquals(DockSlot.Active(decoding), sheet)
        assertEquals(DockSlot.Exiting(decoding), advanceDockSlot(sheet, armed))
    }

    @Test
    fun insertButtonUiCoversTailErrorBlankAndInteractiveMatrix() {
        val blankDraft = DictationDraft("", "", "rec-1")
        val textDraft = DictationDraft("ls", "ls", "rec-1")
        val failure = InsertFailure("Terminal busy")

        // Decoding allows arming Insert even while text is blank, unless non-interactive.
        assertEquals(
            InsertButtonUi.Insert(enabled = true),
            insertButtonUi(DictationState.Review(blankDraft, text = "", tail = ReviewTail.Decoding)),
        )
        assertEquals(
            InsertButtonUi.Insert(enabled = false),
            insertButtonUi(DictationState.Review(blankDraft, text = "", tail = ReviewTail.Decoding), interactive = false),
        )
        assertEquals(
            InsertButtonUi.Insert(enabled = true),
            insertButtonUi(DictationState.Review(textDraft, text = "ls", tail = ReviewTail.Decoding)),
        )

        // An armed take has left the sheet, so a leaving sheet never offers the insert again.
        assertEquals(
            InsertButtonUi.Insert(enabled = false),
            insertButtonUi(DictationState.Review(textDraft, text = "ls", tail = ReviewTail.ArmedInsert)),
        )
        assertEquals(
            InsertButtonUi.Insert(enabled = false),
            insertButtonUi(DictationState.Review(blankDraft, text = "", tail = ReviewTail.ArmedInsert)),
        )

        // Ready without error requires non-blank text and interactivity.
        assertEquals(
            InsertButtonUi.Insert(enabled = false),
            insertButtonUi(DictationState.Review(blankDraft, text = "   ", tail = ReviewTail.Ready)),
        )
        assertEquals(
            InsertButtonUi.Insert(enabled = true),
            insertButtonUi(DictationState.Review(textDraft, text = "ls", tail = ReviewTail.Ready)),
        )
        assertEquals(
            InsertButtonUi.Insert(enabled = false),
            insertButtonUi(DictationState.Review(textDraft, text = "ls", tail = ReviewTail.Ready), interactive = false),
        )

        // Ready with error renders Retry, enabled iff interactive and non-blank.
        assertEquals(
            InsertButtonUi.Retry(enabled = true),
            insertButtonUi(DictationState.Review(textDraft, text = "ls", tail = ReviewTail.Ready, error = failure)),
        )
        assertEquals(
            InsertButtonUi.Retry(enabled = false),
            insertButtonUi(DictationState.Review(blankDraft, text = "", tail = ReviewTail.Ready, error = failure)),
        )
        assertEquals(
            InsertButtonUi.Retry(enabled = false),
            insertButtonUi(DictationState.Review(textDraft, text = "ls", tail = ReviewTail.Ready, error = failure), interactive = false),
        )
    }

    @Test
    fun resolveDockEnginePrefersLatchedTagAndFallsBackCleanly() {
        val whistle = DictationEngineTag(id = "whistle", label = "Whistle", optional = true)
        val phonon = DictationEngineTag(id = "phonon", label = "Phonon 2.5", optional = false)

        // Latched optional engine wins over active fallback, and phononInstalled gates fallback action.
        assertEquals(
            DockEngineDisplay("Whistle", canFallBackToPhonon = true),
            resolveDockEngine(
                state = DictationState.Failure.NoSpeech(whistle),
                fallbackLabel = "Phonon 2.5",
                fallbackOptional = false,
                phononInstalled = true,
            ),
        )
        assertEquals(
            DockEngineDisplay("Whistle", canFallBackToPhonon = false),
            resolveDockEngine(
                state = DictationState.Failure.NoSpeech(whistle),
                fallbackLabel = "Phonon 2.5",
                fallbackOptional = false,
                phononInstalled = false,
            ),
        )

        // Latched non-optional engine disables fallback even if active engine is optional.
        assertEquals(
            DockEngineDisplay("Phonon 2.5", canFallBackToPhonon = false),
            resolveDockEngine(
                state = DictationState.Failure.Transcription("err", phonon),
                fallbackLabel = "Whistle",
                fallbackOptional = true,
                phononInstalled = true,
            ),
        )

        // Blank default tag falls back to active engine label and optionality.
        assertEquals(
            DockEngineDisplay("Whistle", canFallBackToPhonon = true),
            resolveDockEngine(
                state = DictationState.Failure.NoSpeech(),
                fallbackLabel = "Whistle",
                fallbackOptional = true,
                phononInstalled = true,
            ),
        )
        assertEquals(
            DockEngineDisplay("Whistle", canFallBackToPhonon = false),
            resolveDockEngine(
                state = DictationState.Failure.NoSpeech(),
                fallbackLabel = "Whistle",
                fallbackOptional = true,
                phononInstalled = false,
            ),
        )
    }
}
