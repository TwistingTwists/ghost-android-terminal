package dev.local.ghostterm.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigParserTest {
    @Test
    fun versionAloneIsAValidFileWithEveryDefault() {
        val result = parseConfig("version = 1\n")

        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertTrue(result.valid)
        assertEquals(TerminalConfig(), result.config)
        assertEquals(defaultBarKeys(), result.config.bar.keys)
        assertEquals(defaultExpandedKeys(), result.config.bar.expandedKeys)
    }

    @Test
    fun defaultTextParsesToTheShippedDefaults() {
        val text = defaultConfigText()
        val result = parseConfig(text)

        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertTrue(result.valid)
        assertEquals(TerminalConfig(), result.config)
        assertTrue(text.startsWith("# Ghost Terminal configuration"))
        assertTrue(text.contains("version = 1"))
        // The shipped order is spelled out, so the file documents itself.
        assertTrue(text.contains("\"esc\", \"ctrl\", \"tab\", \"interrupt\", \"arrows\""))
        // Omitted settings keep their documented default instead of being written out.
        assertFalse(text.contains("expanded_keys"))
        // The new terminal margins are spelled out so the range is discoverable.
        assertTrue(text.contains("[terminal]"))
        assertTrue(text.contains("margin_top_dp = $MIN_TERMINAL_MARGIN_DP"))
        assertTrue(text.contains("margin_left_dp = $MIN_TERMINAL_MARGIN_DP"))
        assertEquals(TerminalLayoutConfig(), result.config.terminal)
    }

    @Test
    fun shippedVersionOneFixtureResolvesEverySetting() {
        val result = loadConfig(fixture("version-1.toml"))

        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertTrue(result.valid)
        val bar = result.config.bar
        assertEquals(CURRENT_CONFIG_VERSION, result.config.version)
        assertEquals(BarVisibility.Keyboard, bar.visible)
        assertEquals(FullscreenBar.Keyboard, bar.fullscreen)
        assertFalse(bar.revealOnTap)
        assertEquals(defaultBarKeys(), bar.keys)
        assertFalse(bar.expandedRow)
        assertEquals(listOf(BarKey.Left, BarKey.Right, BarKey.Up, BarKey.Down), bar.expandedKeys)
        assertEquals(ModifierPinning.Never, bar.pinModifiers)
        assertEquals(mapOf(BarKey.Interrupt to "Kill", BarKey.Arrows to "Move"), bar.labels)
        assertEquals(TerminalLayoutConfig(marginTopDp = 8, marginLeftDp = 12), result.config.terminal)
        assertEquals(2, bar.custom.size)
        assertEquals(CustomKey(label = "Clr", send = "clear\n"), bar.custom[0])
        assertEquals(
            CustomKey(label = "Left", key = BarKey.Left, description = "Go left one column"),
            bar.custom[1],
        )
    }

    @Test
    fun aFileWithoutAVersionIsAnErrorAndFallsBackToDefaults() {
        val result = parseConfig("[bar]\nvisible = \"hidden\"\n")

        assertEquals(TerminalConfig(), result.config)
        assertFalse(result.valid)
        assertEquals(1, result.problems.size)
        assertEquals(ConfigSeverity.Error, result.problems.single().severity)
        assertTrue(result.problems.single().message.contains("version"))
        assertEquals(0, result.problems.single().line)
    }

    @Test
    fun aVersionThatIsNotAnIntegerIsAnErrorOnItsLine() {
        val result = parseConfig("# hi\nversion = \"1\"\n[bar]\nvisible = \"hidden\"\n")

        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Error, problem.severity)
        assertEquals(2, problem.line)
        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun aNewerVersionIsRefusedPlainly() {
        val result = loadConfig("version = 2\n[bar]\nvisible = \"hidden\"\n")

        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Error, problem.severity)
        assertEquals(1, problem.line)
        assertTrue(problem.message.contains("newer"))
        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun aVersionOlderThanTheFirstSchemaIsAnError() {
        val result = loadConfig("version = 0\n")

        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Error, problem.severity)
        assertTrue(problem.message.contains("predates"))
        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun theMigrationLadderRefusesAVersionItCannotStepFrom() {
        val result = migrateConfig(ConfigResult(TerminalConfig(version = 0)))

        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Error, problem.severity)
        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun loadingACurrentFileDoesNotMigrateAnything() {
        val text = "version = 1\n[bar]\nvisible = \"hidden\"\n"
        val loaded = loadConfig(text)

        assertEquals(emptyList<ConfigProblem>(), loaded.problems)
        assertEquals(parseConfig(text).config, loaded.config)
        assertEquals(BarVisibility.Hidden, loaded.config.bar.visible)
    }

    @Test
    fun unknownSettingsAndSectionsWarnWithoutBlockingTheFile() {
        val text = """
            version = 1
            mystery = true

            [bar]
            visible = "hidden"
            mystery = 1

            [later.release]
            setting = "value"
        """.trimIndent()

        val result = parseConfig(text)

        assertEquals(3, result.problems.size)
        assertTrue(result.problems.all { it.severity == ConfigSeverity.Warning })
        assertTrue(result.valid)
        assertEquals(listOf(2, 6, 8), result.problems.map { it.line })
        assertTrue(result.problems.all { it.message.contains("unknown") })
        // Warnings cost only the keys they name; the parts this release understands still load.
        assertEquals(BarVisibility.Hidden, result.config.bar.visible)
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

    @Test
    fun aBadValueIsAnErrorThatBlocksTheWholeCandidate() {
        val text = """
            version = 1
            [bar]
            visible = "sometimes"
            pin_modifiers = "always"
        """.trimIndent()

        val result = parseConfig(text)

        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Error, problem.severity)
        assertEquals(3, problem.line)
        assertTrue(problem.message.contains("bar.visible"))
        assertFalse(result.valid)
        // The candidate is rejected as a whole: the valid pin_modifiers does not apply either.
        assertEquals(TerminalConfig(), result.config)
        assertEquals(ModifierPinning.Auto, result.config.bar.pinModifiers)
    }

    @Test
    fun badBooleansAreErrorsAndTheCandidateIsRejected() {
        val result = parseConfig("version = 1\n[bar]\nreveal_on_tap = \"yes\"\nexpanded_row = 0\n")

        assertEquals(2, result.problems.size)
        assertTrue(result.problems.all { it.severity == ConfigSeverity.Error })
        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun multipleSemanticErrorsAreReportedInOnePass() {
        val text = """
            version = 1
            [bar]
            visible = "sometimes"
            pin_modifiers = "sometimes"
            keys = "esc"
            reveal_on_tap = "yes"
        """.trimIndent()

        val result = parseConfig(text)

        assertEquals(listOf(3, 4, 5, 6), result.problems.map { it.line })
        assertEquals(List(4) { ConfigSeverity.Error }, result.problems.map { it.severity })
        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun warningsAndErrorsBothAppearInOnePass() {
        val text = """
            version = 1
            mystery = true

            [bar]
            visible = "sometimes"
            mystery = 1
            keys = ["nope"]
        """.trimIndent()

        val result = parseConfig(text)

        assertEquals(listOf(2, 6), result.problems.filter { it.severity == ConfigSeverity.Warning }.map { it.line })
        assertEquals(listOf(5, 7), result.problems.filter { it.severity == ConfigSeverity.Error }.map { it.line })
        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun anUnknownKeyNameInTheKeyListIsAnError() {
        val result = parseConfig(
            """
                version = 1
                [bar]
                keys = ["tab", "nope", "esc", "dictation"]
            """.trimIndent(),
        )

        assertFalse(result.valid)
        assertEquals(defaultBarKeys(), result.config.bar.keys)
        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Error, problem.severity)
        assertEquals(3, problem.line)
        assertTrue(problem.message.contains("nope"))
    }

    @Test
    fun anEmptyKeyListMeansNoKeysRatherThanTheDefault() {
        val result = parseConfig("version = 1\n[bar]\nkeys = []\n")

        assertEquals(emptyList<BarKey>(), result.config.bar.keys)
        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertTrue(result.valid)
    }

    @Test
    fun aKeyListThatIsNotAnArrayIsAnError() {
        val result = parseConfig("version = 1\n[bar]\nkeys = \"esc\"\n")

        assertFalse(result.valid)
        assertEquals(defaultBarKeys(), result.config.bar.keys)
        assertEquals(1, result.problems.size)
        assertEquals(ConfigSeverity.Error, result.problems.single().severity)
    }

    @Test
    fun expandedKeysAreReadInOrderAndTheGroupMeansItsOwnMembers() {
        val result = parseConfig(
            """
                version = 1
                [bar]
                expanded_keys = ["right", "arrows", "page_down"]
            """.trimIndent(),
        )

        assertEquals(
            listOf(BarKey.Right) + defaultExpandedKeys() + listOf(BarKey.PageDown),
            result.config.bar.expandedKeys,
        )
        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertTrue(result.valid)
    }

    @Test
    fun anExplicitArrowsGroupResolvesToTheDefaultSecondRowWithoutAWarning() {
        val result = parseConfig("version = 1\n[bar]\nexpanded_keys = [\"arrows\"]\n")

        assertEquals(defaultExpandedKeys(), result.config.bar.expandedKeys)
        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertTrue(result.valid)
    }

    @Test
    fun anExplicitArrowsGroupIsStillAnArrayOfNames() {
        val result = parseConfig("version = 1\n[bar]\nexpanded_keys = \"arrows\"\n")

        assertFalse(result.valid)
        assertEquals(defaultExpandedKeys(), result.config.bar.expandedKeys)
        assertEquals(1, result.problems.size)
        assertEquals(ConfigSeverity.Error, result.problems.single().severity)
    }

    @Test
    fun expandedKeysKeepTheNativeDefaultWhenTheFileSaysNothing() {
        val result = parseConfig("version = 1\n[bar]\nvisible = \"keyboard\"\n")

        assertEquals(defaultExpandedKeys(), result.config.bar.expandedKeys)
        assertEquals(emptyList<ConfigProblem>(), result.problems)
    }

    @Test
    fun labelsNeedAKeyNameTheFileKnowsButAnUnknownOneOnlyWarns() {
        val result = parseConfig("version = 1\n[bar.labels]\ninterrupt = \"Kill\"\nlaser = \"Zap\"\n")

        assertEquals(mapOf(BarKey.Interrupt to "Kill"), result.config.bar.labels)
        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Warning, problem.severity)
        assertEquals(4, problem.line)
        assertTrue(problem.message.contains("laser"))
        assertTrue(result.valid)
    }

    @Test
    fun aLabelMustBeAStringAndThatRejectsTheFile() {
        val result = parseConfig("version = 1\n[bar.labels]\ntab = 3\n")

        assertEquals(emptyMap<BarKey, String>(), result.config.bar.labels)
        assertEquals(1, result.problems.size)
        assertEquals(ConfigSeverity.Error, result.problems.single().severity)
        assertFalse(result.valid)
    }

    @Test
    fun customKeysCarryEitherSendOrABuiltInKey() {
        val result = parseConfig(
            """
                version = 1
                [[bar.custom]]
                label = "Clr"
                send = "clear\n"

                [[bar.custom]]
                label = "Home"
                key = "left"
                description = "Go left"
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                CustomKey(label = "Clr", send = "clear\n"),
                CustomKey(label = "Home", key = BarKey.Left, description = "Go left"),
            ),
            result.config.bar.custom,
        )
        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertTrue(result.valid)
    }

    @Test
    fun aByteOrderMarkIsNotPartOfTheFile() {
        val result = parseConfig("\uFEFFversion = 1\n[bar]\nvisible = \"hidden\"\n")

        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertEquals(BarVisibility.Hidden, result.config.bar.visible)
    }

    @Test
    fun deepNestingIsAnErrorRatherThanAStackTrace() {
        val levels = MAX_TOML_NESTING + 8
        val arrays = parseConfig("version = 1\ndeep = " + "[".repeat(levels) + "]".repeat(levels) + "\n")
        val tables = parseConfig("version = 1\ndeep = " + "{ a = ".repeat(levels) + "1" + " }".repeat(levels) + "\n")

        for (result in listOf(arrays, tables)) {
            val problem = result.problems.single()
            assertEquals(ConfigSeverity.Error, problem.severity)
            assertEquals(2, problem.line)
            assertTrue(problem.message.contains("nest"))
            assertFalse(result.valid)
            assertEquals(TerminalConfig(), result.config)
        }
    }

    @Test
    fun reasonableNestingStillParses() {
        val text = "version = 1\ndeep = " + "[".repeat(8) + "]".repeat(8) + "\n"

        val result = parseConfig(text)

        assertEquals(1, result.problems.size)
        assertEquals(ConfigSeverity.Warning, result.problems.single().severity)
        assertTrue(result.problems.single().message.contains("deep"))
        assertTrue(result.valid)
    }

    @Test
    fun aBrokenCustomKeyReportsEveryProblemAndBlocksTheFile() {
        val result = parseConfig(
            """
                version = 1
                [[bar.custom]]
                label = "Both"
                send = "x"
                key = "tab"

                [[bar.custom]]
                label = "Neither"

                [[bar.custom]]
                send = "no label"

                [[bar.custom]]
                label = "Group"
                key = "arrows"

                [[bar.custom]]
                label = "Fine"
                send = "ok"
                colour = "mint"
            """.trimIndent(),
        )

        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
        assertEquals(5, result.problems.size)
        assertEquals(4, result.problems.count { it.severity == ConfigSeverity.Error })
        assertEquals(1, result.problems.count { it.severity == ConfigSeverity.Warning })
        assertTrue(result.problems.any { it.message.contains("not both") })
        assertTrue(result.problems.any { it.message.contains("needs `send` or `key`") })
        assertTrue(result.problems.any { it.message.contains("needs a `label`") })
        assertTrue(result.problems.any { it.message.contains("cannot reuse") })
        assertTrue(result.problems.any { it.message.contains("colour") })
    }

    @Test
    fun theSubsetAcceptsCommentsSingleQuotesMultilineArraysAndInlineTables() {
        val result = parseConfig(
            """
                version = 1
                # a top-level comment
                note = { label = 'Clr', send = "clear\n" }

                [bar]   # trailing comment
                visible = 'hidden'
                keys = [
                    "esc",   # keep this
                    "tab",
                    "interrupt",
                ]
            """.trimIndent(),
        )

        assertTrue(result.valid)
        assertEquals(1, result.problems.size)
        assertEquals(ConfigSeverity.Warning, result.problems.single().severity)
        assertTrue(result.problems.single().message.contains("note"))
        assertEquals(BarVisibility.Hidden, result.config.bar.visible)
        assertEquals(listOf(BarKey.Escape, BarKey.Tab, BarKey.Interrupt), result.config.bar.keys)
    }

    @Test
    fun syntaxErrorsAreErrorsWithTheLineTheyFailedOn() {
        val result = parseConfig("version = 1\n[bar\nvisible = \"always\"\n")

        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Error, problem.severity)
        assertEquals(2, problem.line)
        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun aValueOutsideTheSubsetIsASyntaxError() {
        val result = parseConfig("version = 1\nday = 2026-12-10\n")

        val problem = result.problems.single()
        assertEquals(ConfigSeverity.Error, problem.severity)
        assertEquals(2, problem.line)
        assertTrue(problem.message.contains("unsupported value"))
        assertFalse(result.valid)
    }

    @Test
    fun anUnterminatedStringIsAnError() {
        val result = parseConfig("version = 1\n[bar]\nvisible = \"always\n")

        assertEquals(ConfigSeverity.Error, result.problems.single().severity)
        assertTrue(result.problems.single().message.contains("unterminated"))
        assertFalse(result.valid)
    }

    @Test
    fun aProblemDescribesItsLine() {
        assertEquals(
            "Line 3: bad value",
            ConfigProblem(3, "bad value", ConfigSeverity.Error).describe(),
        )
        assertEquals(
            "bad version",
            ConfigProblem(0, "bad version", ConfigSeverity.Error).describe(),
        )
    }

    @Test
    fun severityIsTheVerdictForEveryProblem() {
        val clean = ConfigResult(TerminalConfig())
        val warned = clean.copy(problems = listOf(ConfigProblem(1, "unknown", ConfigSeverity.Warning)))
        val failed = warned.copy(problems = warned.problems + ConfigProblem(2, "bad", ConfigSeverity.Error))

        assertTrue(clean.valid)
        assertTrue(warned.valid)
        assertEquals(1, warned.warnings.size)
        assertTrue(failed.errors.size == 1)
        assertFalse(failed.valid)
        // `fatal` remains a compatibility view over the enum, not a second source of truth.
        assertEquals(failed.errors.single().fatal, true)
        assertEquals(warned.warnings.single().fatal, false)
    }

    @Test
    fun keyNamesMapBothWays() {
        assertEquals("page_up", BarKey.PageUp.configName)
        assertEquals("exit_fullscreen", BarKey.ExitFullscreen.configName)
        assertEquals(BarKey.Arrows, barKeyFromConfigName("arrows"))
        assertNull(barKeyFromConfigName("Arrows"))
        assertNull(barKeyFromConfigName(""))
        for (key in BarKey.entries) {
            assertEquals(key, barKeyFromConfigName(key.configName))
        }
        assertEquals(BarKey.entries.map { it.configName }.toSet(), barKeyConfigNames.toSet())
    }

    @Test
    fun everyEnumNameInTheDocsParses() {
        assertNotNull(BarVisibility.entries.firstOrNull { it.configName == "keyboard" })
        assertEquals(
            listOf("follow", "always", "hidden", "keyboard"),
            FullscreenBar.entries.map { it.configName },
        )
        assertEquals(listOf("auto", "always", "never"), ModifierPinning.entries.map { it.configName })
    }

    @Test
    fun anEmptyFileIsTheMissingVersionError() {
        val result = parseConfig("")

        assertEquals(1, result.problems.size)
        assertEquals(ConfigSeverity.Error, result.problems.single().severity)
        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
    }

    private fun fixture(name: String): String {
        val stream = javaClass.classLoader?.getResourceAsStream("config/$name")
        assertNotNull("missing fixture $name", stream)
        return stream!!.bufferedReader().use { it.readText() }
    }
}
