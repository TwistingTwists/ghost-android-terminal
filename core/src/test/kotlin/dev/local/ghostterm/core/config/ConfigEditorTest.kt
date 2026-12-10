package dev.local.ghostterm.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigEditorTest {
    @Test
    fun replacingAValueKeepsEverythingElseInTheFile() {
        val text = """
            version = 1

            # The bar is what this file is mostly about.
            [bar]
            visible = "always"   # the shipped value
            fullscreen = "hidden"
            later_setting = 42

            [bar.labels]
            interrupt = "Kill"
        """.trimIndent()

        val updated = updateConfigSetting(text, "bar.visible", "\"keyboard\"")

        assertTrue(updated.contains("visible = \"keyboard\"   # the shipped value"))
        assertTrue(updated.contains("# The bar is what this file is mostly about."))
        assertTrue(updated.contains("fullscreen = \"hidden\""))
        assertTrue(updated.contains("later_setting = 42"))
        assertTrue(updated.contains("[bar.labels]\ninterrupt = \"Kill\""))
        val result = parseConfig(updated)
        assertEquals(BarVisibility.Keyboard, result.config.bar.visible)
        assertEquals(FullscreenBar.Hidden, result.config.bar.fullscreen)
        assertTrue(result.problems.single().message.contains("later_setting"))
    }

    @Test
    fun aBareWordIsWrittenAsAString() {
        val updated = updateConfigSetting("version = 1\n[bar]\nvisible = \"always\"\n", "bar.visible", "hidden")

        assertEquals("version = 1\n[bar]\nvisible = \"hidden\"\n", updated)
        assertEquals(BarVisibility.Hidden, parseConfig(updated).config.bar.visible)
    }

    @Test
    fun aValueThatIsAlreadyALiteralIsKeptVerbatim() {
        val updated = updateConfigSetting(
            "version = 1\n[bar]\nkeys = [\"esc\"]\n",
            "bar.keys",
            "[\"esc\", \"tab\", \"dictation\"]",
        )

        assertTrue(updated.contains("keys = [\"esc\", \"tab\", \"dictation\"]"))
        assertEquals(
            listOf(BarKey.Escape, BarKey.Tab, BarKey.Dictation),
            parseConfig(updated).config.bar.keys,
        )
    }

    @Test
    fun aLiteralWithAnUnknownKeyStillMakesTheCandidateInvalid() {
        val updated = updateConfigSetting(
            "version = 1\n[bar]\nkeys = [\"esc\"]\n",
            "bar.keys",
            "[\"esc\", \"arabic\"]",
        )

        val result = parseConfig(updated)
        assertFalse(result.valid)
        assertEquals(ConfigSeverity.Error, result.problems.single().severity)
    }

    @Test
    fun aWhitespaceTriggeringValueIsQuotedAndEscaped() {
        val updated = updateConfigSetting("version = 1\n", "bar.labels.interrupt", "kill -9")

        assertTrue(updated.contains("interrupt = \"kill -9\""))
        assertEquals(mapOf(BarKey.Interrupt to "kill -9"), parseConfig(updated).config.bar.labels)
    }

    @Test
    fun aMissingKeyIsAppendedToItsExistingSection() {
        val text = """
            version = 1
            [bar]
            visible = "always"

            [bar.labels]
            interrupt = "Kill"
        """.trimIndent()

        val updated = updateConfigSetting(text, "bar.expanded_keys", "[\"left\"]")

        assertTrue(updated.contains("visible = \"always\"\nexpanded_keys = [\"left\"]\n"))
        assertTrue(updated.contains("[bar.labels]\ninterrupt = \"Kill\""))
        assertEquals(listOf(BarKey.Left), parseConfig(updated).config.bar.expandedKeys)
    }

    @Test
    fun aMissingKeyInANewSectionGetsItsHeader() {
        val text = "version = 1\n[bar]\nvisible = \"always\"\n"

        val updated = updateConfigSetting(text, "bar.labels.interrupt", "Kill")

        assertEquals(
            "version = 1\n[bar]\nvisible = \"always\"\n\n[bar.labels]\ninterrupt = \"Kill\"\n",
            updated,
        )
        val result = parseConfig(updated)
        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertEquals(mapOf(BarKey.Interrupt to "Kill"), result.config.bar.labels)
    }

    @Test
    fun aMissingTopLevelKeyGoesAboveTheFirstTable() {
        val text = "[bar]\nvisible = \"hidden\"\n"

        val updated = updateConfigSetting(text, "version", "1")

        assertEquals("version = 1\n\n[bar]\nvisible = \"hidden\"\n", updated)
        assertEquals(BarVisibility.Hidden, loadConfig(updated).config.bar.visible)
    }

    @Test
    fun anEmptyFileGetsTheKeyAndNothingElse() {
        val updated = updateConfigSetting("", "version", "1")

        assertEquals("version = 1\n", updated)
        assertEquals(TerminalConfig(), loadConfig(updated).config)
    }

    @Test
    fun changingTheVersionIsWrittenAsAnInteger() {
        val updated = updateConfigSetting("version = 1\n", "version", "1")

        assertEquals("version = 1\n", updated)
        assertTrue(loadConfig(updated).valid)
    }

    @Test
    fun anArrayOfTablesCannotBeAddressedBySettingName() {
        val text = "version = 1\n[[bar.custom]]\nlabel = \"Clr\"\nsend = \"clear\\n\"\n"

        assertEquals(text, updateConfigSetting(text, "bar.custom.label", "Wipe"))
        assertEquals(text, updateConfigSetting(text, "bar.custom", "[]"))
    }

    @Test
    fun aValueThatSmugglesASecondSettingIsRefused() {
        val text = "version = 1\n[bar]\nvisible = \"always\"\nfullscreen = \"follow\"\n"

        assertEquals(text, updateConfigSetting(text, "bar.visible", "true\nfullscreen = \"hidden\""))
        assertEquals(text, updateConfigSetting(text, "bar.visible", "true\n[other]\nx = 1"))
        assertEquals(text, updateConfigSetting(text, "bar.visible", "true\n\nversion = 2"))
        assertEquals(
            text,
            updateConfigSetting(text, "bar.visible", "true\nvisible = \"hidden\""),
        )
    }

    @Test
    fun aMultilineArrayValueIsKeptWhole() {
        val updated = updateConfigSetting(
            "version = 1\n[bar]\nkeys = []\n",
            "bar.keys",
            "[\n  \"left\",\n  \"right\",\n]",
        )

        assertTrue(updated.contains("keys = [\n  \"left\",\n  \"right\",\n]"))
        assertEquals(listOf(BarKey.Left, BarKey.Right), parseConfig(updated).config.bar.keys)
    }

    @Test
    fun aTrailingCommentInTheValueIsNotWrittenBack() {
        val updated = updateConfigSetting(
            "version = 1\n[bar]\nvisible = \"always\"\n",
            "bar.visible",
            "\"hidden\"   # the value is what counts",
        )

        assertEquals("version = 1\n[bar]\nvisible = \"hidden\"\n", updated)
    }

    @Test
    fun aTerminalMarginIsWrittenIntoItsExistingSection() {
        val updated = updateConfigSetting(
            "version = 1\n[terminal]\nmargin_top_dp = 0\n",
            "terminal.margin_left_dp",
            "12",
        )

        assertEquals("version = 1\n[terminal]\nmargin_top_dp = 0\nmargin_left_dp = 12\n", updated)
        assertEquals(
            TerminalLayoutConfig(marginTopDp = 0, marginLeftDp = 12),
            parseConfig(updated).config.terminal,
        )
    }

    @Test
    fun aMissingTerminalMarginGetsTheSectionHeader() {
        val updated = updateConfigSetting(
            "version = 1\n[bar]\nvisible = \"always\"\n",
            "terminal.margin_top_dp",
            "8",
        )

        assertEquals(
            "version = 1\n[bar]\nvisible = \"always\"\n\n[terminal]\nmargin_top_dp = 8\n",
            updated,
        )
        val result = parseConfig(updated)
        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertEquals(TerminalLayoutConfig(marginTopDp = 8), result.config.terminal)
    }

    @Test
    fun anEditedTerminalMarginStillFacesTheParserRange() {
        val updated = updateConfigSetting(
            "version = 1\n[terminal]\nmargin_top_dp = 0\n",
            "terminal.margin_top_dp",
            "65",
        )

        assertTrue(updated.contains("margin_top_dp = 65"))
        val result = parseConfig(updated)
        assertFalse(result.valid)
        assertEquals(ConfigSeverity.Error, result.problems.single().severity)
    }

    @Test
    fun aBrokenFileIsReturnedUntouched() {
        val text = "version = 1\n[bar\nvisible = \"always\"\n"

        assertEquals(text, updateConfigSetting(text, "bar.visible", "hidden"))
    }

    @Test
    fun anEmptyValueChangesNothing() {
        val text = "version = 1\n[bar]\nvisible = \"always\"\n"

        assertEquals(text, updateConfigSetting(text, "bar.visible", "   "))
        assertEquals(text, updateConfigSetting(text, "", "1"))
    }

    @Test
    fun aSettingOnTheLastLineWithoutANewlineStillGetsItsOwnLine() {
        val text = "version = 1\n[bar]\nvisible = \"always\""

        val updated = updateConfigSetting(text, "bar.expanded_row", "false")

        assertEquals("version = 1\n[bar]\nvisible = \"always\"\nexpanded_row = false\n", updated)
        assertFalse(parseConfig(updated).config.bar.expandedRow)
    }

    @Test
    fun settingTheSameKeyTwiceStillLeavesOneLine() {
        val once = updateConfigSetting("version = 1\n[bar]\nvisible = \"always\"\n", "bar.fullscreen", "always")
        val twice = updateConfigSetting(once, "bar.fullscreen", "hidden")

        assertEquals(once.lines().count { it.startsWith("fullscreen = ") }, 1)
        assertEquals(twice.lines().count { it.startsWith("fullscreen = ") }, 1)
        assertTrue(twice.contains("fullscreen = \"hidden\""))
        assertEquals(FullscreenBar.Hidden, parseConfig(twice).config.bar.fullscreen)
    }

    @Test
    fun aWindowsStyleFileKeepsItsLineEndings() {
        val text = "version = 1\r\n[bar]\r\nvisible = \"always\"\r\n"

        val updated = updateConfigSetting(text, "bar.visible", "hidden")

        assertEquals("version = 1\r\n[bar]\r\nvisible = \"hidden\"\r\n", updated)
    }

    @Test
    fun anEditRoundTripsThroughTheParser() {
        var text = defaultConfigText()
        text = updateConfigSetting(text, "bar.visible", "keyboard")
        text = updateConfigSetting(text, "bar.fullscreen", "keyboard")
        text = updateConfigSetting(text, "bar.reveal_on_tap", "false")
        text = updateConfigSetting(text, "bar.expanded_keys", "[\"left\", \"right\"]")
        text = updateConfigSetting(text, "bar.labels.tab", "⇥")
        text = updateConfigSetting(text, "bar.pin_modifiers", "never")
        text = updateConfigSetting(text, "terminal.margin_top_dp", "16")
        text = updateConfigSetting(text, "terminal.margin_left_dp", "4")

        val result = loadConfig(text)

        assertEquals(emptyList<ConfigProblem>(), result.problems)
        val bar = result.config.bar
        assertEquals(BarVisibility.Keyboard, bar.visible)
        assertEquals(FullscreenBar.Keyboard, bar.fullscreen)
        assertFalse(bar.revealOnTap)
        assertEquals(listOf(BarKey.Left, BarKey.Right), bar.expandedKeys)
        assertEquals(mapOf(BarKey.Tab to "⇥"), bar.labels)
        assertEquals(ModifierPinning.Never, bar.pinModifiers)
        assertEquals(TerminalLayoutConfig(marginTopDp = 16, marginLeftDp = 4), result.config.terminal)
    }
}
