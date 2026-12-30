package dev.local.ghostterm.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLayoutConfigTest {
    @Test
    fun scrollOnInputRejectsInvalidModesAtTheSettingLine() {
        for (literal in listOf("\"bottom\"", "true", "1")) {
            val result = parseConfig("version = 1\n[terminal]\nscroll_on_input = $literal\n")
            assertFalse(result.valid)
            assertEquals(3, result.errors.single().line)
            assertTrue(result.errors.single().message.contains("terminal.scroll_on_input"))
        }
    }

    @Test
    fun themeIsDarkUnlessTheFileChoosesAnother() {
        assertEquals(TerminalTheme.Dark, parseConfig("version = 1\n").config.terminal.theme)
        assertEquals(TerminalTheme.Dark, loadConfig(defaultConfigText()).config.terminal.theme)
        for (theme in TerminalTheme.entries) {
            val result = parseConfig("version = 1\n[terminal]\ntheme = \"${theme.configName}\"\n")
            assertEquals(emptyList<ConfigProblem>(), result.problems)
            assertEquals(theme, result.config.terminal.theme)
        }
    }

    @Test
    fun themeRejectsUnknownNamesAtTheSettingLine() {
        for (literal in listOf("\"sepia\"", "true", "1")) {
            val result = parseConfig("version = 1\n[terminal]\ntheme = $literal\n")
            assertFalse(result.valid)
            assertEquals(3, result.errors.single().line)
            assertTrue(result.errors.single().message.contains("terminal.theme"))
        }
    }

    @Test
    fun terminalMarginsDefaultToZero() {
        val result = parseConfig("version = 1\n[bar]\nvisible = \"hidden\"\n")

        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertEquals(TerminalLayoutConfig(), result.config.terminal)
        assertEquals(0, result.config.terminal.marginTopDp)
        assertEquals(0, result.config.terminal.marginLeftDp)
    }

    @Test
    fun terminalMarginsAreReadFromTheTerminalSection() {
        val result = parseConfig("version = 1\n[terminal]\nmargin_top_dp = 12\nmargin_left_dp = 4\n")

        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertTrue(result.valid)
        assertEquals(TerminalLayoutConfig(marginTopDp = 12, marginLeftDp = 4), result.config.terminal)
    }

    @Test
    fun terminalMarginsAcceptBothBoundsInclusive() {
        val lowest = parseConfig("version = 1\n[terminal]\nmargin_top_dp = 0\nmargin_left_dp = 0\n")
        val highest = parseConfig(
            "version = 1\n[terminal]\nmargin_top_dp = $MAX_TERMINAL_MARGIN_DP\n" +
                "margin_left_dp = $MAX_TERMINAL_MARGIN_DP\n",
        )

        assertEquals(emptyList<ConfigProblem>(), lowest.problems)
        assertEquals(TerminalLayoutConfig(), lowest.config.terminal)
        assertEquals(emptyList<ConfigProblem>(), highest.problems)
        assertEquals(
            TerminalLayoutConfig(MAX_TERMINAL_MARGIN_DP, MAX_TERMINAL_MARGIN_DP),
            highest.config.terminal,
        )
    }

    @Test
    fun aTerminalMarginOutsideTheRangeRejectsTheFile() {
        val tooLarge = parseConfig("version = 1\n[terminal]\nmargin_top_dp = 65\n")
        val negative = parseConfig("version = 1\n[terminal]\nmargin_left_dp = -1\n")

        for (result in listOf(tooLarge, negative)) {
            assertFalse(result.valid)
            assertEquals(TerminalConfig(), result.config)
            val problem = result.problems.single()
            assertEquals(ConfigSeverity.Error, problem.severity)
            assertEquals(3, problem.line)
            assertTrue(problem.message.contains("0 to 64"))
        }
    }

    @Test
    fun aTerminalMarginMustBeAWholeNumber() {
        val results = listOf(
            parseConfig("version = 1\n[terminal]\nmargin_top_dp = \"8\"\n"),
            parseConfig("version = 1\n[terminal]\nmargin_left_dp = true\n"),
        )

        for (result in results) {
            assertFalse(result.valid)
            assertEquals(TerminalConfig(), result.config)
            val problem = result.problems.single()
            assertEquals(ConfigSeverity.Error, problem.severity)
            assertEquals(3, problem.line)
            assertTrue(problem.message.contains("whole number"))
        }
    }

    @Test
    fun anUnknownTerminalKeyWarnsWithoutBlockingTheFile() {
        val result = parseConfig(
            "version = 1\n[terminal]\nmargin_top_dp = 6\nmargin_right_dp = 2\n",
        )

        assertTrue(result.valid)
        assertEquals(TerminalLayoutConfig(marginTopDp = 6), result.config.terminal)
        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Warning, problem.severity)
        assertEquals(4, problem.line)
        assertTrue(problem.message.contains("terminal.margin_right_dp"))
    }
}
