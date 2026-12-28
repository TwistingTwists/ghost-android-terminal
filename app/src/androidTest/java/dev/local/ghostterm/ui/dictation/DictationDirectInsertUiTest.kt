package dev.local.ghostterm.ui.dictation

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import dev.local.ghostterm.core.dictation.Dictation
import dev.local.ghostterm.core.dictation.DictationDraft
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.ReviewTail
import dev.local.ghostterm.ui.terminal.DictationAction
import dev.local.ghostterm.ui.terminal.DictationDock
import dev.local.ghostterm.ui.theme.ObsidianTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Drives the real mic key and dock through a take that inserts straight from the key: what each
 * state puts on screen, and which controller command each tap sends.
 */
class DictationDirectInsertUiTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private val dictation = RecordedDictation()
    private val draft = DictationDraft("git status", "git status", "rec-1")
    private var keyTaps = 0
    private val keys = mutableIntStateOf(1)

    @Before fun showKeyAndDock() {
        // The recording wave and the glass rim animate for as long as a take is listening.
        ui.mainClock.autoAdvance = false
        val action = DictationAction(
            trigger = {},
            covered = false,
            fallbackEngineLabel = "Phonon 2.5",
            fallbackEngineOptional = false,
            phononInstalled = true,
            onUsePhonon = {},
        )
        ui.setContent {
            ObsidianTheme {
                val state = dictation.state.collectAsState()
                Box(Modifier.fillMaxSize()) {
                    // A bar can draw the mic key in its pinned row, in its expanded row, in both or not at all.
                    Row(Modifier.align(Alignment.TopCenter)) {
                        repeat(keys.intValue) {
                            DictationButton(state, label = null, description = null) { keyTaps += 1 }
                        }
                    }
                    DictationDock(dictation, state, action, backEnabled = true, Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }

    private fun show(state: DictationState) {
        dictation.state.value = state
        ui.mainClock.advanceTimeBy(600)
        ui.waitForIdle()
    }

    private fun spoken(state: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state)

    @Test fun theCapsuleListensFromTheTapAndWidensWithTheFirstWords() {
        show(DictationState.Starting)
        ui.onNodeWithContentDescription("Listening").assertExists()

        // Once recording, the capsule is one tappable node, so its bounds are the circle's.
        show(DictationState.Recording(""))
        val circle = ui.onNodeWithContentDescription("Listening").getUnclippedBoundsInRoot().width
        assertTrue("listening circle was $circle", circle > 40.dp && circle <= 64.dp)

        show(DictationState.Recording("git status"))
        ui.onNodeWithContentDescription("Listening").assertDoesNotExist()
        val capsule = ui.onNodeWithText("git status").getUnclippedBoundsInRoot().width
        assertTrue("open capsule was $capsule", capsule > 200.dp)
    }

    @Test fun theKeyTurnsRedOnTheTapAndOnlyAcceptsATapOnceRecording() {
        ui.onNodeWithContentDescription("Dictate").assertIsEnabled()

        show(DictationState.Starting)
        ui.onNodeWithContentDescription("Insert dictation").assert(spoken("Recording")).assertIsNotEnabled()

        show(DictationState.Recording("git status"))
        ui.onNodeWithContentDescription("Insert dictation").assertIsEnabled().performClick()
        assertEquals(1, keyTaps)
    }

    @Test fun tappingTheCapsuleStopsForReviewAndNeverInserts() {
        show(DictationState.Recording("git status"))
        ui.onNodeWithText("git status").performClick()
        assertEquals(listOf("stop"), dictation.commands)
    }

    @Test fun aTapWhoseFingerWobblesStillStopsForReview() {
        show(DictationState.Recording("git status"))
        ui.onNodeWithText("git status").performTouchInput {
            down(center)
            moveBy(Offset(1f, 1f))
            up()
        }
        assertEquals(listOf("stop"), dictation.commands)
    }

    @Test fun theInsertIsAnnouncedOnceHoweverManyKeysTheBarDraws() {
        for (count in listOf(2, 0)) {
            keys.intValue = count
            show(DictationState.Recording("git status"))
            show(DictationState.Inserted("rec-$count", "git status"))
            ui.onAllNodesWithContentDescription("Transcript inserted").assertCountEquals(1)
            show(DictationState.Idle)
            ui.onAllNodesWithContentDescription("Transcript inserted").assertCountEquals(0)
        }
    }

    @Test fun aPendingInsertClearsTheDockAndTheInsertIsAnnouncedOnce() {
        show(DictationState.Recording("git status"))
        show(DictationState.Review(draft, tail = ReviewTail.ArmedInsert))
        ui.onNodeWithText("git status").assertDoesNotExist()
        ui.onNodeWithText("Insert").assertDoesNotExist()
        ui.onNodeWithContentDescription("Dictate").assert(spoken("Inserting")).assertIsNotEnabled()

        show(DictationState.Inserted("rec-1", "git status"))
        ui.onNodeWithContentDescription("Transcript inserted").assertExists()
        ui.onNodeWithText("git status").assertDoesNotExist()
        ui.onNodeWithContentDescription("Dictate").assert(spoken("Inserted")).assertIsEnabled()

        show(DictationState.Idle)
        ui.onNodeWithContentDescription("Transcript inserted").assertDoesNotExist()
        assertEquals(emptyList<String>(), dictation.commands)
    }

    @Test fun theReviewSheetStillInsertsAndDiscards() {
        show(DictationState.Review(draft, tail = ReviewTail.Ready))
        ui.onNodeWithContentDescription("Dictate").assertIsNotEnabled()
        ui.onNodeWithText("Insert").performClick()
        ui.onNodeWithText("Discard").performClick()
        assertEquals(listOf("confirm", "cancel"), dictation.commands)
    }
}

private class RecordedDictation : Dictation {
    override val state = MutableStateFlow<DictationState>(DictationState.Idle)
    val commands = mutableListOf<String>()

    override fun start(granted: Boolean) { commands += "start" }
    override fun stop() { commands += "stop" }
    override fun edit(text: String) { commands += "edit" }
    override fun confirm() { commands += "confirm" }
    override fun cancel() { commands += "cancel" }
}
