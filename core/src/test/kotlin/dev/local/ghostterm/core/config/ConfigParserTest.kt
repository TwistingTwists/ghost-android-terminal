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
        assertEquals(TerminalConfig(), result.config)
        assertEquals(defaultBarKeys(), result.config.bar.keys)
        assertEquals(defaultExpandedKeys(), result.config.bar.expandedKeys)
    }

    @Test
    fun defaultTextParsesToTheShippedDefaults() {
        val text = defaultConfigText()
        val result = parseConfig(text)

        assertEquals(emptyList<ConfigProblem>(), result.problems)
        assertEquals(TerminalConfig(), result.config)
        assertTrue(text.startsWith("# Ghost Terminal configuration"))
        assertTrue(text.contains("version = 1"))
        // The shipped order is spelled out, so the file documents itself.
        assertTrue(text.contains("\"esc\", \"ctrl\", \"tab\", \"interrupt\", \"arrows\""))
        // Omitted settings keep their documented default instead of being written out.
        assertFalse(text.contains("expanded_keys"))
    }

    @Test
    fun shippedVersionOneFixtureResolvesEverySetting() {
        val result = loadConfig(fixture("version-1.toml"))

        assertEquals(emptyList<ConfigProblem>(), result.problems)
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
        assertEquals(2, bar.custom.size)
        assertEquals(CustomKey(label = "Clr", send = "clear\n"), bar.custom[0])
        assertEquals(
            CustomKey(label = "Left", key = BarKey.Left, description = "Go left one column"),
            bar.custom[1],
        )
    }

    @Test
    fun aFileWithoutAVersionIsFatalAndFallsBackToDefaults() {
        val result = parseConfig("[bar]\nvisible = \"hidden\"\n")

        assertEquals(TerminalConfig(), result.config)
        assertEquals(1, result.problems.size)
        assertTrue(result.problems.single().fatal)
        assertTrue(result.problems.single().message.contains("version"))
        assertEquals(0, result.problems.single().line)
    }

    @Test
    fun aVersionThatIsNotAnIntegerIsFatalOnItsLine() {
        val result = parseConfig("# hi\nversion = \"1\"\n[bar]\nvisible = \"hidden\"\n")

        val problem = result.problems.single()
        assertTrue(problem.fatal)
        assertEquals(2, problem.line)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun aNewerVersionIsRefusedPlainly() {
        val result = loadConfig("version = 2\n[bar]\nvisible = \"hidden\"\n")

        val problem = result.problems.single()
        assertTrue(problem.fatal)
        assertEquals(1, problem.line)
        assertTrue(problem.message.contains("newer"))
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun aVersionOlderThanTheFirstSchemaIsFatallyUnmigratable() {
        val result = loadConfig("version = 0\n")

        val problem = result.problems.single()
        assertTrue(problem.fatal)
        assertTrue(problem.message.contains("predates"))
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun theMigrationLadderRefusesAVersionItCannotStepFrom() {
        val result = migrateConfig(ConfigResult(TerminalConfig(version = 0)))

        val problem = result.problems.single()
        assertTrue(problem.fatal)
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
    fun unknownSettingsAndSectionsWarnWithoutFailing() {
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
        assertTrue(result.problems.none { it.fatal })
        assertEquals(listOf(2, 6, 8), result.problems.map { it.line })
        assertTrue(result.problems.all { it.message.contains("unknown") })
        // The parts this release understands still load.
        assertEquals(BarVisibility.Hidden, result.config.bar.visible)
    }

    @Test
    fun aBadValueWarnsAndFallsBackForThatSettingOnly() {
        val text = """
            version = 1
            [bar]
            visible = "sometimes"
            pin_modifiers = "always"
        """.trimIndent()

        val result = parseConfig(text)

        val problem = result.problems.single()
        assertFalse(problem.fatal)
        assertEquals(3, problem.line)
        assertTrue(problem.message.contains("bar.visible"))
        assertEquals(BarVisibility.Always, result.config.bar.visible)
        assertEquals(ModifierPinning.Always, result.config.bar.pinModifiers)
    }

    @Test
    fun aBadBooleanFallsBackToItsDocumentedDefault() {
        val result = parseConfig("version = 1\n[bar]\nreveal_on_tap = \"yes\"\nexpanded_row = 0\n")

        assertEquals(2, result.problems.size)
        assertTrue(result.config.bar.revealOnTap)
        assertTrue(result.config.bar.expandedRow)
    }

    @Test
    fun keysAreReadInOrderAndUnknownNamesAreDropped() {
        val result = parseConfig(
            """
                version = 1
                [bar]
                keys = ["tab", "nope", "esc", "dictation"]
            """.trimIndent(),
        )

        assertEquals(listOf(BarKey.Tab, BarKey.Escape, BarKey.Dictation), result.config.bar.keys)
        val problem = result.problems.single()
        assertFalse(problem.fatal)
        assertEquals(3, problem.line)
        assertTrue(problem.message.contains("nope"))
    }

    @Test
    fun anEmptyKeyListMeansNoKeysRatherThanTheDefault() {
        val result = parseConfig("version = 1\n[bar]\nkeys = []\n")

        assertEquals(emptyList<BarKey>(), result.config.bar.keys)
        assertEquals(emptyList<ConfigProblem>(), result.problems)
    }

    @Test
    fun aKeyListThatIsNotAnArrayKeepsTheDefault() {
        val result = parseConfig("version = 1\n[bar]\nkeys = \"esc\"\n")

        assertEquals(defaultBarKeys(), result.config.bar.keys)
        assertEquals(1, result.problems.size)
        assertFalse(result.problems.single().fatal)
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
    }

    @Test
    fun anExplicitArrowsGroupResolvesToTheDefaultSecondRowWithoutAWarning() {
        val result = parseConfig("version = 1\n[bar]\nexpanded_keys = [\"arrows\"]\n")

        assertEquals(defaultExpandedKeys(), result.config.bar.expandedKeys)
        assertEquals(emptyList<ConfigProblem>(), result.problems)
    }

    @Test
    fun anExplicitArrowsGroupIsStillAnArrayOfNames() {
        val result = parseConfig("version = 1\n[bar]\nexpanded_keys = \"arrows\"\n")

        assertEquals(defaultExpandedKeys(), result.config.bar.expandedKeys)
        assertEquals(1, result.problems.size)
        assertFalse(result.problems.single().fatal)
    }

    @Test
    fun expandedKeysKeepTheNativeDefaultWhenTheFileSaysNothing() {
        val result = parseConfig("version = 1\n[bar]\nvisible = \"keyboard\"\n")

        assertEquals(defaultExpandedKeys(), result.config.bar.expandedKeys)
        assertEquals(emptyList<ConfigProblem>(), result.problems)
    }

    @Test
    fun labelsNeedAKeyNameTheFileKnows() {
        val result = parseConfig("version = 1\n[bar.labels]\ninterrupt = \"Kill\"\nlaser = \"Zap\"\n")

        assertEquals(mapOf(BarKey.Interrupt to "Kill"), result.config.bar.labels)
        val problem = result.problems.single()
        assertEquals(4, problem.line)
        assertTrue(problem.message.contains("laser"))
    }

    @Test
    fun aLabelMustBeAString() {
        val result = parseConfig("version = 1\n[bar.labels]\ntab = 3\n")

        assertEquals(emptyMap<BarKey, String>(), result.config.bar.labels)
        assertEquals(1, result.problems.size)
        assertFalse(result.problems.single().fatal)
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
            assertTrue(problem.fatal)
            assertEquals(2, problem.line)
            assertTrue(problem.message.contains("nest"))
            assertEquals(TerminalConfig(), result.config)
        }
    }

    @Test
    fun reasonableNestingStillParses() {
        val text = "version = 1\ndeep = " + "[".repeat(8) + "]".repeat(8) + "\n"

        val result = parseConfig(text)

        assertEquals(1, result.problems.size)
        assertFalse(result.problems.single().fatal)
        assertTrue(result.problems.single().message.contains("deep"))
    }

    @Test
    fun aBrokenCustomKeyIsReportedAndDropped() {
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

        assertEquals(listOf(CustomKey(label = "Fine", send = "ok")), result.config.bar.custom)
        assertEquals(5, result.problems.size)
        assertTrue(result.problems.none { it.fatal })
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

        assertTrue(result.problems.none { it.fatal })
        assertEquals(1, result.problems.size)
        assertTrue(result.problems.single().message.contains("note"))
        assertEquals(BarVisibility.Hidden, result.config.bar.visible)
        assertEquals(listOf(BarKey.Escape, BarKey.Tab, BarKey.Interrupt), result.config.bar.keys)
    }

    @Test
    fun syntaxErrorsAreFatalWithTheLineTheyFailedOn() {
        val result = parseConfig("version = 1\n[bar\nvisible = \"always\"\n")

        val problem = result.problems.single()
        assertTrue(problem.fatal)
        assertEquals(2, problem.line)
        assertEquals(TerminalConfig(), result.config)
    }

    @Test
    fun aValueOutsideTheSubsetIsAFatalSyntaxError() {
        val result = parseConfig("version = 1\nday = 2026-12-10\n")

        val problem = result.problems.single()
        assertTrue(problem.fatal)
        assertEquals(2, problem.line)
        assertTrue(problem.message.contains("unsupported value"))
    }

    @Test
    fun anUnterminatedStringIsFatal() {
        val result = parseConfig("version = 1\n[bar]\nvisible = \"always\n")

        assertTrue(result.problems.single().fatal)
        assertTrue(result.problems.single().message.contains("unterminated"))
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
        assertTrue(result.problems.single().fatal)
        assertEquals(TerminalConfig(), result.config)
    }

    private fun fixture(name: String): String {
        val stream = javaClass.classLoader?.getResourceAsStream("config/$name")
        assertNotNull("missing fixture $name", stream)
        return stream!!.bufferedReader().use { it.readText() }
    }
}
