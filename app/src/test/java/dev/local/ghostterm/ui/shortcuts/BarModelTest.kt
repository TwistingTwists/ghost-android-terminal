package dev.local.ghostterm.ui.shortcuts

import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.config.BarKey
import dev.local.ghostterm.core.config.CustomKey
import dev.local.ghostterm.core.config.EffectiveBar
import dev.local.ghostterm.core.config.ModifierPinning
import dev.local.ghostterm.core.config.defaultBarKeys
import dev.local.ghostterm.core.config.defaultExpandedKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bar the config file asks for, resolved without Compose. The shipped defaults are the bar
 * that existed before the file, so the default assertions here are the regression test for it.
 */
class BarModelTest {
    private fun bar(
        keys: List<BarKey> = defaultBarKeys(),
        expandedKeys: List<BarKey> = defaultExpandedKeys(),
        labels: Map<BarKey, String> = emptyMap(),
        custom: List<CustomKey> = emptyList(),
        expandedRow: Boolean = true,
        pinModifiers: ModifierPinning = ModifierPinning.Auto,
        visible: Boolean = true,
    ) = EffectiveBar(
        visible = visible,
        keys = keys,
        custom = custom,
        labels = labels,
        expandedRow = expandedRow,
        expandedKeys = expandedKeys,
        pinModifiers = pinModifiers,
    )

    private fun model(
        bar: EffectiveBar = bar(),
        fullscreen: Boolean = false,
        keyboardVisible: Boolean = false,
    ) = barModel(bar, fullscreen = fullscreen, keyboardVisible = keyboardVisible)

    private fun BarEntry.text(): String = when (this) {
        is BarEntry.Key -> label
        is BarEntry.Dictation -> label ?: "dictation"
    }

    @Test
    fun theShippedDefaultsKeepTheThreeModifiersPinned() {
        val model = model(fullscreen = true)
        assertEquals(listOf("Esc", "Ctrl", "Tab"), model.pinned.map { it.text() })
        assertEquals(
            listOf("Esc", "Ctrl", "Tab", "^C", "←", "↓", "↑", "→", "PgUp", "PgDn"),
            model.rail.map { it.text() },
        )
        assertEquals(listOf("dictation", "⌨", "Exit"), model.trailing.map { it.text() })
        assertEquals(ModifierPinning.Auto, model.pinModifiers)
    }

    @Test
    fun theDefaultExpandedRowIsTheSixArrowAndPageKeys() {
        val model = model()
        assertEquals(listOf("←", "↓", "↑", "→", "PgUp", "PgDn"), model.expanded.map { it.text() })
        assertTrue(model.expandedVisible)

        val withKeyboard = model(keyboardVisible = true)
        assertFalse("The second row is for when the keyboard is down", withKeyboard.expandedVisible)
    }

    @Test
    fun expandedRowCanBeTurnedOffWithoutLosingTheKeys() {
        val model = model(bar(expandedRow = false))
        assertFalse(model.expandedVisible)
        assertEquals(6, model.expanded.size)
    }

    @Test
    fun exitFullscreenIsOnlyRenderedInFullscreen() {
        assertEquals(listOf("dictation", "⌨"), model(fullscreen = false).trailing.map { it.text() })
        assertEquals(listOf("dictation", "⌨", "Exit"), model(fullscreen = true).trailing.map { it.text() })
    }

    @Test
    fun theArrowsGroupExpandsWhereTheFilePutsIt() {
        val model = model(bar(keys = listOf(BarKey.Left, BarKey.Arrows, BarKey.PageDown)))
        assertEquals(
            listOf("←", "←", "↓", "↑", "→", "PgUp", "PgDn", "PgDn"),
            model.rail.map { it.text() },
        )
    }

    @Test
    fun expandedKeysKeepTheirOwnOrderAndExpandGroups() {
        val model = model(bar(expandedKeys = listOf(BarKey.Right, BarKey.Arrows)))
        assertEquals(
            listOf("→", "←", "↓", "↑", "→", "PgUp", "PgDn"),
            model.expanded.map { it.text() },
        )
    }

    @Test
    fun aLabelOverrideWinsEvenForTheKeyboardKey() {
        val model = model(
            bar(
                keys = listOf(BarKey.Interrupt, BarKey.Keyboard),
                labels = mapOf(BarKey.Interrupt to "Kill", BarKey.Keyboard to "Keys"),
            ),
            keyboardVisible = true,
        )
        assertEquals("Kill", model.rail.single().text())
        assertEquals("Keys", model.trailing.last().text())
    }

    @Test
    fun reorderingKeysKeepsTheirOrderAndOnlyBuiltInModifiersPin() {
        val model = model(bar(keys = listOf(BarKey.Interrupt, BarKey.Escape, BarKey.Arrows)))
        assertEquals(listOf("Esc"), model.pinned.map { it.text() })
        assertEquals(
            listOf("^C", "Esc", "←", "↓", "↑", "→", "PgUp", "PgDn"),
            model.rail.map { it.text() },
        )
    }

    @Test
    fun aCustomKeyThatReusesEscapeIsNotPinned() {
        val model = model(bar(keys = listOf(BarKey.Interrupt), custom = listOf(CustomKey("Esc", key = BarKey.Escape))))
        assertTrue(model.pinned.isEmpty())
        val custom = model.rail.last() as BarEntry.Key
        assertEquals("Esc", custom.label)
        assertFalse(custom.modifier)
    }

    @Test
    fun theKeyboardKeyFollowsTheKeyboardWithoutAnOverride() {
        assertEquals("⌨", model(keyboardVisible = false).trailing.last().text())
        val shown = model(keyboardVisible = true).trailing.last()
        assertEquals("⌄", shown.text())
        assertEquals("Hide keyboard", (shown as BarEntry.Key).description)
    }

    @Test
    fun customSendAndKeyEntriesAppendAfterTheBuiltIns() {
        val model = model(bar(custom = listOf(
            CustomKey(label = "Clr", send = "clear\n"),
            CustomKey(label = "Panic", key = BarKey.Interrupt, description = "Stop everything"),
        )))
        val first = model.rail[model.rail.size - 2] as BarEntry.Key
        val second = model.rail[model.rail.size - 1] as BarEntry.Key
        assertEquals("Clr", first.label)
        assertEquals("Clr", first.description)
        assertEquals(TerminalShortcut.Send("clear\n"), first.shortcut)
        assertEquals("Panic", second.label)
        assertEquals("Stop everything", second.description)
        assertEquals(TerminalShortcut.Interrupt, second.shortcut)
    }

    @Test
    fun aCustomKeyThatReusesDictationRendersTheShippedDictationButton() {
        val model = model(
            bar(custom = listOf(CustomKey(label = "Talk", key = BarKey.Dictation, description = "Hold to talk"))),
        )
        // Never a plain key: the DictationButton owns model setup, permission and cancellation.
        assertEquals(BarEntry.Dictation(label = "Talk", description = "Hold to talk"), model.rail.last())
    }

    @Test
    fun aRelabelledDictationKeyShowsItsLabelInsteadOfTheShippedIcon() {
        val model = model(bar(labels = mapOf(BarKey.Dictation to "Talk")))
        assertEquals(BarEntry.Dictation(label = "Talk"), model.trailing.first())
    }

    @Test
    fun anEmptyDictationLabelKeepsTheShippedIcon() {
        val model = model(
            bar(keys = emptyList(), custom = listOf(CustomKey(label = "", key = BarKey.Dictation))),
        )
        assertEquals(BarEntry.Dictation(), model.rail.single())
    }

    @Test
    fun aDictationKeyInTheExpandedRowAlsoUsesTheShippedButton() {
        val model = model(
            bar(
                labels = mapOf(BarKey.Dictation to "Talk"),
                expandedKeys = listOf(BarKey.Dictation, BarKey.Left),
            ),
        )
        assertEquals(BarEntry.Dictation(label = "Talk"), model.expanded.first())
        assertEquals("←", model.expanded.last().text())
    }

    @Test
    fun aCustomSendKeyCarriesTheLiteralTextForTheTerminalToType() {
        val model = model(bar(keys = emptyList(), custom = listOf(CustomKey(label = "Clr", send = "clear\n"))))
        assertEquals(TerminalShortcut.Send("clear\n"), (model.rail.single() as BarEntry.Key).shortcut)
    }

    @Test
    fun aHiddenBarStillCarriesTheKeysItWouldShow() {
        val model = model(bar(visible = false))
        assertFalse(model.visible)
        assertFalse(model.expandedVisible)
        assertTrue(model.rail.isNotEmpty())
    }

    @Test
    fun thePinningRuleIsCarriedToTheComposable() {
        assertEquals(ModifierPinning.Always, model(bar(pinModifiers = ModifierPinning.Always)).pinModifiers)
        assertEquals(ModifierPinning.Never, model(bar(pinModifiers = ModifierPinning.Never)).pinModifiers)
    }

    @Test
    fun anInterruptKeyKeepsItsControlCodeShortcut() {
        val model = model(bar(keys = listOf(BarKey.Interrupt)))
        assertEquals(TerminalShortcut.Interrupt, (model.rail.single() as BarEntry.Key).shortcut)
    }

    @Test
    fun aCustomKeyWithNoActionIsNotRendered() {
        val model = model(bar(keys = emptyList(), custom = listOf(CustomKey(label = "Empty"))))
        assertTrue(model.rail.isEmpty())
    }

    @Test
    fun aTerminalKeyKeepsTheShippedTerminalKeyMapping() {
        val model = model(bar(keys = listOf(BarKey.PageUp)))
        assertEquals(TerminalShortcut.Key(TerminalKey.PageUp), (model.rail.single() as BarEntry.Key).shortcut)
    }
}
