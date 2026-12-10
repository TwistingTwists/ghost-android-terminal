package dev.local.ghostterm.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EffectiveBarTest {
    /** The documented truth table, one row per line of `docs/config.md`. */
    private val truthTable = listOf(
        TruthRow(BarVisibility.Always, FullscreenBar.Follow, inFullscreen = false, keyboard = false, true),
        TruthRow(BarVisibility.Always, FullscreenBar.Follow, inFullscreen = false, keyboard = true, true),
        TruthRow(BarVisibility.Always, FullscreenBar.Follow, inFullscreen = true, keyboard = false, true),
        TruthRow(BarVisibility.Always, FullscreenBar.Follow, inFullscreen = true, keyboard = true, true),
        TruthRow(BarVisibility.Always, FullscreenBar.Always, inFullscreen = true, keyboard = false, true),
        TruthRow(BarVisibility.Always, FullscreenBar.Always, inFullscreen = true, keyboard = true, true),
        TruthRow(BarVisibility.Always, FullscreenBar.Hidden, inFullscreen = true, keyboard = false, false),
        TruthRow(BarVisibility.Always, FullscreenBar.Hidden, inFullscreen = true, keyboard = true, false),
        TruthRow(BarVisibility.Keyboard, FullscreenBar.Follow, inFullscreen = false, keyboard = false, false),
        TruthRow(BarVisibility.Keyboard, FullscreenBar.Follow, inFullscreen = false, keyboard = true, true),
        TruthRow(BarVisibility.Keyboard, FullscreenBar.Follow, inFullscreen = true, keyboard = false, false),
        TruthRow(BarVisibility.Keyboard, FullscreenBar.Follow, inFullscreen = true, keyboard = true, true),
        TruthRow(BarVisibility.Keyboard, FullscreenBar.Always, inFullscreen = true, keyboard = false, true),
        TruthRow(BarVisibility.Keyboard, FullscreenBar.Always, inFullscreen = true, keyboard = true, true),
        TruthRow(BarVisibility.Keyboard, FullscreenBar.Hidden, inFullscreen = true, keyboard = false, false),
        TruthRow(BarVisibility.Keyboard, FullscreenBar.Hidden, inFullscreen = true, keyboard = true, false),
        TruthRow(BarVisibility.Hidden, FullscreenBar.Follow, inFullscreen = false, keyboard = false, false),
        TruthRow(BarVisibility.Hidden, FullscreenBar.Follow, inFullscreen = false, keyboard = true, false),
        TruthRow(BarVisibility.Hidden, FullscreenBar.Follow, inFullscreen = true, keyboard = false, false),
        TruthRow(BarVisibility.Hidden, FullscreenBar.Follow, inFullscreen = true, keyboard = true, false),
        TruthRow(BarVisibility.Hidden, FullscreenBar.Always, inFullscreen = true, keyboard = false, true),
        TruthRow(BarVisibility.Hidden, FullscreenBar.Always, inFullscreen = true, keyboard = true, true),
        TruthRow(BarVisibility.Hidden, FullscreenBar.Hidden, inFullscreen = true, keyboard = false, false),
        TruthRow(BarVisibility.Hidden, FullscreenBar.Hidden, inFullscreen = true, keyboard = true, false),
    )

    @Test
    fun theDocumentedTruthTableHolds() {
        for (row in truthTable) {
            assertEquals(
                "visible=${row.visible} fullscreen=${row.fullscreen} " +
                    "inFullscreen=${row.inFullscreen} keyboard=${row.keyboard}",
                row.shown,
                effectiveBar(config(row.visible, row.fullscreen), row.inFullscreen, row.keyboard).visible,
            )
        }
    }

    @Test
    fun outsideFullscreenEveryFullscreenModeStillObeysTheVisibleRule() {
        // (visible, keyboard) -> shown; the fullscreen setting cannot change any of these.
        val expected = mapOf(
            (BarVisibility.Always to false) to true,
            (BarVisibility.Always to true) to true,
            (BarVisibility.Keyboard to false) to false,
            (BarVisibility.Keyboard to true) to true,
            (BarVisibility.Hidden to false) to false,
            (BarVisibility.Hidden to true) to false,
        )
        for (visible in BarVisibility.entries) {
            for (mode in FullscreenBar.entries) {
                for (keyboard in listOf(false, true)) {
                    val bar = effectiveBar(config(visible = visible, fullscreen = mode), false, keyboard)
                    assertEquals(
                        "visible=$visible fullscreen=$mode keyboard=$keyboard",
                        expected[visible to keyboard],
                        bar.visible,
                    )
                }
            }
        }
    }

    @Test
    fun insideFullscreenAlwaysAndHiddenAreStrict() {
        for (visible in BarVisibility.entries) {
            for (keyboard in listOf(false, true)) {
                assertTrue(
                    effectiveBar(config(visible, FullscreenBar.Always), true, keyboard).visible,
                )
                assertFalse(
                    effectiveBar(config(visible, FullscreenBar.Hidden), true, keyboard).visible,
                )
            }
        }
    }

    @Test
    fun insideFullscreenFollowReusesTheVisibleRule() {
        for (visible in BarVisibility.entries) {
            for (keyboard in listOf(false, true)) {
                assertEquals(
                    "visible=$visible keyboard=$keyboard",
                    effectiveBar(config(visible, FullscreenBar.Follow), false, keyboard).visible,
                    effectiveBar(config(visible, FullscreenBar.Follow), true, keyboard).visible,
                )
            }
        }
    }

    @Test
    fun fullscreenKeyboardIsAKeyboardOnlyAccessoryInFullscreen() {
        for (visible in BarVisibility.entries) {
            for (keyboard in listOf(false, true)) {
                val inFullscreen =
                    effectiveBar(config(visible, FullscreenBar.Keyboard), true, keyboard)
                assertEquals(keyboard, inFullscreen.visible)
                assertTrue(inFullscreen.keyboardAccessoryOnly)
                // Outside fullscreen it is not a mode at all: `visible` still governs.
                assertEquals(
                    effectiveBar(config(visible, FullscreenBar.Follow), false, keyboard).visible,
                    effectiveBar(config(visible, FullscreenBar.Keyboard), false, keyboard).visible,
                )
            }
        }
    }

    @Test
    fun exitFullscreenIsDroppedOutsideFullscreenAndKeptWithinIt() {
        val config = TerminalConfig(
            bar = BarConfig(keys = listOf(BarKey.Escape, BarKey.ExitFullscreen, BarKey.Tab)),
        )

        assertEquals(
            listOf(BarKey.Escape, BarKey.ExitFullscreen, BarKey.Tab),
            effectiveBar(config, fullscreen = true, keyboardVisible = false).keys,
        )
        assertEquals(
            listOf(BarKey.Escape, BarKey.Tab),
            effectiveBar(config, fullscreen = false, keyboardVisible = false).keys,
        )
    }

    @Test
    fun noKeyIsAddedOnTheAppsBehalf() {
        val config = TerminalConfig(bar = BarConfig(keys = listOf(BarKey.Escape)))

        assertEquals(listOf(BarKey.Escape), effectiveBar(config, true, true).keys)
    }

    @Test
    fun anEmptyExpandedKeyListClosesTheSecondRow() {
        val config = TerminalConfig(bar = BarConfig(expandedRow = true, expandedKeys = emptyList()))

        assertFalse(effectiveBar(config, false, false).expandedRow)
    }

    @Test
    fun theExpandedRowSettingIsPassedThrough() {
        val open = TerminalConfig(bar = BarConfig(expandedRow = true))
        val closed = TerminalConfig(bar = BarConfig(expandedRow = false))

        assertTrue(effectiveBar(open, false, false).expandedRow)
        assertFalse(effectiveBar(closed, false, false).expandedRow)
    }

    @Test
    fun everyOtherSettingReachesTheBar() {
        val config = TerminalConfig(
            bar = BarConfig(
                visible = BarVisibility.Keyboard,
                revealOnTap = false,
                keys = listOf(BarKey.Escape, BarKey.Arrows),
                expandedKeys = listOf(BarKey.PageDown, BarKey.PageUp),
                pinModifiers = ModifierPinning.Never,
                labels = mapOf(BarKey.Escape to "Esc!"),
                custom = listOf(CustomKey(label = "Clr", send = "clear\n")),
            ),
        )

        val bar = effectiveBar(config, fullscreen = false, keyboardVisible = true)

        assertTrue(bar.visible)
        assertFalse(bar.revealOnTap)
        assertEquals(listOf(BarKey.Escape, BarKey.Arrows), bar.keys)
        assertEquals(listOf(BarKey.PageDown, BarKey.PageUp), bar.expandedKeys)
        assertEquals(ModifierPinning.Never, bar.pinModifiers)
        assertEquals(mapOf(BarKey.Escape to "Esc!"), bar.labels)
        assertEquals(listOf(CustomKey(label = "Clr", send = "clear\n")), bar.custom)
        assertFalse(bar.keyboardAccessoryOnly)
    }

    @Test
    fun aHiddenBarStillResolvesWhatItWouldShow() {
        val bar = effectiveBar(TerminalConfig(bar = BarConfig(visible = BarVisibility.Hidden)), false, false)

        assertFalse(bar.visible)
        assertEquals(defaultBarKeys().filterNot { it == BarKey.ExitFullscreen }, bar.keys)
        assertEquals(defaultExpandedKeys(), bar.expandedKeys)
    }

    private fun config(
        visible: BarVisibility = BarVisibility.Always,
        fullscreen: FullscreenBar = FullscreenBar.Follow,
    ): TerminalConfig = TerminalConfig(bar = BarConfig(visible = visible, fullscreen = fullscreen))

    private data class TruthRow(
        val visible: BarVisibility,
        val fullscreen: FullscreenBar,
        val inFullscreen: Boolean,
        val keyboard: Boolean,
        val shown: Boolean,
    )
}
