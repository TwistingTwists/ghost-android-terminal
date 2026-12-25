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
 * Pure Kotlin checks for dictation UI state machines, button state, and dock visibility.
 */
class DictationButtonTest {
    @Test
    fun theShippedButtonKeepsItsWords() {
        assertEquals("Dictate", dictationDescription(description = null, recording = false))
        assertEquals("Stop dictation", dictationDescription(description = null, recording = true))
    }

    @Test
    fun theFilesDescriptionWins() {
        assertEquals("Hold to talk", dictationDescription("Hold to talk", recording = false))
        assertEquals("Hold to talk", dictationDescription("Hold to talk", recording = true))
    }

    @Test
    fun dockVisibilityCoversDockedDictationStatesOnly() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val correction = DictationCorrection(draft, "ls")

        assertFalse(isDictationDockVisible(DictationState.Idle))
        assertFalse(isDictationDockVisible(DictationState.Starting))
        assertFalse(isDictationDockVisible(DictationState.PermissionDenied))
        assertFalse(isDictationDockVisible(DictationState.Recording("")))
        assertFalse(isDictationDockVisible(DictationState.Recording("   ")))
        assertTrue(isDictationDockVisible(DictationState.Recording("ls")))
        assertTrue(isDictationDockVisible(DictationState.Review(draft, tail = ReviewTail.Decoding)))
        assertTrue(isDictationDockVisible(DictationState.Review(draft, tail = ReviewTail.ArmedInsert)))
        assertTrue(isDictationDockVisible(DictationState.Review(draft, tail = ReviewTail.Ready)))
        assertTrue(isDictationDockVisible(DictationState.Inserted("rec-1", "ls")))
        assertTrue(isDictationDockVisible(DictationState.Failure.NoSpeech()))
        assertTrue(isDictationDockVisible(DictationState.Failure.Transcription("boom")))
        assertFalse(isDictationDockVisible(DictationState.Saving(correction, failed = false)))
        assertTrue(isDictationDockVisible(DictationState.Saving(correction, failed = true)))
    }

    @Test
    fun buttonIsEnabledInIdleInsertedAndRecordingOnly() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        assertTrue(isDictationButtonEnabled(DictationState.Idle))
        assertTrue(isDictationButtonEnabled(DictationState.Inserted("rec-1", "ls")))
        assertTrue(isDictationButtonEnabled(DictationState.Recording("")))
        assertFalse(isDictationButtonEnabled(DictationState.Starting))
        assertFalse(isDictationButtonEnabled(DictationState.PermissionDenied))
        assertFalse(isDictationButtonEnabled(DictationState.Review(draft, tail = ReviewTail.Decoding)))
        assertFalse(isDictationButtonEnabled(DictationState.Review(draft, tail = ReviewTail.Ready)))
        assertFalse(isDictationButtonEnabled(DictationState.Failure.NoSpeech()))
        assertFalse(isDictationButtonEnabled(DictationState.Saving(DictationCorrection(draft, "ls"), failed = true)))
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

        slot = advanceDockSlot(slot, inserted)
        assertEquals(DockSlot.Active(inserted), slot)

        // Multiple consecutive invisible states preserve the frozen card without flickering.
        slot = advanceDockSlot(slot, savingSilent)
        assertEquals(DockSlot.Exiting(inserted), slot)
        slot = advanceDockSlot(slot, DictationState.Idle)
        assertEquals(DockSlot.Exiting(inserted), slot)

        // Exit completes cleanly.
        assertEquals(DockSlot.Hidden, finishDockExit(slot))
        assertEquals(DockSlot.Hidden, finishDockExit(DockSlot.Hidden))

        // Exit interrupted by a new visible state resumes Active, and stale finishDockExit is ignored.
        val interrupted = advanceDockSlot(slot, recording)
        assertEquals(DockSlot.Active(recording), interrupted)
        assertEquals(DockSlot.Active(recording), finishDockExit(interrupted))
    }

    @Test
    fun decodingCuePhaseTransitionsAcrossTailsAndGraceTimer() {
        assertEquals(DecodingCuePhase.GraceWaiting, decodingCueOnTail(ReviewTail.Decoding))
        assertEquals(DecodingCuePhase.Hidden, decodingCueOnTail(ReviewTail.ArmedInsert))
        assertEquals(DecodingCuePhase.Hidden, decodingCueOnTail(ReviewTail.Ready))

        assertEquals(DecodingCuePhase.Visible, decodingCueOnGraceElapsed(DecodingCuePhase.GraceWaiting))
        assertEquals(DecodingCuePhase.Hidden, decodingCueOnGraceElapsed(DecodingCuePhase.Hidden))
        assertEquals(DecodingCuePhase.Visible, decodingCueOnGraceElapsed(DecodingCuePhase.Visible))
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

        // ArmedInsert always renders ArmedDots (disabled).
        assertEquals(
            InsertButtonUi.ArmedDots,
            insertButtonUi(DictationState.Review(textDraft, text = "ls", tail = ReviewTail.ArmedInsert)),
        )
        assertFalse(InsertButtonUi.ArmedDots.enabled)
        assertEquals(
            InsertButtonUi.ArmedDots,
            insertButtonUi(DictationState.Review(textDraft, text = "ls", tail = ReviewTail.ArmedInsert, error = failure)),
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
