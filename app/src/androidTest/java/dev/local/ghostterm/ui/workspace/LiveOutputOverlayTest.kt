package dev.local.ghostterm.ui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.ScrollBounds
import dev.local.ghostterm.core.config.ScrollOnInput
import dev.local.ghostterm.ui.terminal.scroll.HistoryScroll
import dev.local.ghostterm.ui.terminal.scroll.ReadingPosition
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LiveOutputOverlayTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private var jumps = 0
    private fun session(): ReadingPosition {
        val frame = Frame(emptyList(), 0, null, scrollBounds = ScrollBounds(1, 10, 1, 0))
        val history = HistoryScroll({ frame }) { _, _, _ -> error("Unexpected history move") }
        return ReadingPosition().apply { attach(history, ScrollOnInput.Stay) { jumps++ } }
    }

    @Test fun collapseSurvivesSnapshotTransitionAndBothSizesReturnLive() {
        val snapshot = mutableStateOf(false)
        val position = session()
        ui.mainClock.autoAdvance = false
        ui.setContent { LiveOutputOverlay(position, snapshot.value) }
        ui.mainClock.advanceTimeBy(2000)
        ui.onNodeWithText("Live output").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(1, jumps); snapshot.value = true }
        ui.mainClock.advanceTimeBy(900)
        ui.onNodeWithText("Live output").assertIsDisplayed()
        ui.mainClock.advanceTimeBy(500)
        ui.onNodeWithText("Live output").assertDoesNotExist()
        ui.onNodeWithContentDescription("Live output").assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        ui.runOnIdle { assertEquals(2, jumps) }
    }

    @Test fun replacementSessionGetsItsOwnThreeSeconds() {
        val position = mutableStateOf(session())
        ui.mainClock.autoAdvance = false
        ui.setContent { LiveOutputOverlay(position.value, false) }
        ui.mainClock.advanceTimeBy(2600)
        ui.runOnIdle { position.value = session() }
        ui.mainClock.advanceTimeBy(1000)
        ui.onNodeWithText("Live output").assertIsDisplayed()
        ui.mainClock.advanceTimeBy(2400)
        ui.onNodeWithContentDescription("Live output").assertIsDisplayed()
    }
}
