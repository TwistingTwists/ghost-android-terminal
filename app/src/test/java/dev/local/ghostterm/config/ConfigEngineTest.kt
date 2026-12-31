package dev.local.ghostterm.config

import dev.local.ghostterm.core.config.BarVisibility
import dev.local.ghostterm.core.config.ConfigSeverity
import dev.local.ghostterm.core.config.ScrollOnInput
import dev.local.ghostterm.core.config.TerminalTheme
import dev.local.ghostterm.core.config.TerminalConfig
import dev.local.ghostterm.core.config.TerminalLayoutConfig
import dev.local.ghostterm.core.config.defaultConfigText
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Validate-before-activate at the persistence boundary: a rejected file never replaces the active
 * settings, the malformed bytes stay on disk, and a restart recovers the newest accepted snapshot.
 */
class ConfigEngineTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val custom = "version = 1\n[bar]\nvisible = \"hidden\"\n"
    private val malformed = "version = 1\n[bar]\nvisible = \"sometimes\"\n"

    private fun engine(
        file: File = File(temporary.newFolder("config"), "terminal.toml"),
        history: ConfigHistory = ConfigHistory(temporary.newFolder("history")),
        files: ConfigFiles = ConfigFiles(file),
    ): ConfigEngine = ConfigEngine(files, CoreConfigCodec, history)

    @Test
    fun aValidFileIsWhatTheAppUsesAndIsRecorded() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val state = engine(file, history).start()

        assertTrue(state.activation is ConfigActivation.Active)
        assertTrue(state.valid)
        assertEquals(BarVisibility.Hidden, state.config.bar.visible)
        assertEquals(custom, state.text)
        assertEquals(listOf(custom), state.history.map { it.text })
    }

    @Test
    fun aMalformedLiveEditKeepsTheLastAcceptedSettingsAndTheEditedBytes() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        val before = engine.start()

        file.writeText(malformed)
        val after = engine.reload()

        assertTrue(after.activation is ConfigActivation.Retained)
        assertEquals(before.config, after.config)
        assertEquals(BarVisibility.Hidden, after.config.bar.visible)
        assertEquals(malformed, after.text)
        assertEquals(malformed, file.readText())
        assertFalse(after.valid)
        assertEquals(1, after.errors.size)
        assertEquals(ConfigSeverity.Error, after.errors.single().severity)
        assertEquals(3, after.errors.single().line)
        assertEquals(1, after.history.size)
    }

    @Test
    fun aMalformedFileBeforeAnythingWasAcceptedUsesTheDefaults() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(malformed) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val state = engine(file, history).start()

        assertTrue(state.activation is ConfigActivation.Defaults)
        assertEquals(TerminalConfig(), state.config)
        assertFalse(state.valid)
        assertTrue(state.warnings.isEmpty())
        assertTrue(state.history.isEmpty())
    }

    @Test
    fun aRestartRecoversTheNewestAcceptedSnapshotRatherThanDefaults() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        engine(file, history).start()

        file.writeText(malformed)
        val restarted = engine(file, history).start()

        assertTrue(restarted.activation is ConfigActivation.Retained)
        assertEquals(BarVisibility.Hidden, restarted.config.bar.visible)
        assertEquals(malformed, restarted.text)
        assertFalse(restarted.valid)
        assertEquals(1, restarted.history.size)
    }

    @Test
    fun defaultsRecreatedAfterDeletionAreWhatARestartRecoversFromAMalformedEdit() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        engine.start()

        file.delete()
        val rebuilt = engine.reload()
        assertTrue(rebuilt.activation is ConfigActivation.Active)
        assertEquals(TerminalConfig(), rebuilt.config)
        assertEquals(defaultConfigText(), file.readText())
        assertEquals(defaultConfigText(), rebuilt.history.first().text)

        file.writeText(malformed)
        val restarted = engine(file, history).start()

        assertTrue(restarted.activation is ConfigActivation.Retained)
        assertEquals(TerminalConfig(), restarted.config)
        assertEquals(defaultConfigText(), restarted.activation.text)
    }

    @Test
    fun aFailedDefaultRecreationKeepsTheOldActivationAndReportsTheWrite() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val files = FlakyFiles(file)
        val engine = engine(file, history, files)
        val before = engine.start()

        file.delete()
        files.failWrites = true
        val after = engine.reload()

        assertEquals(before.activation, after.activation)
        assertEquals(BarVisibility.Hidden, after.config.bar.visible)
        assertFalse(after.valid)
        assertEquals(1, after.errors.size)
        assertTrue(after.errors.single().message.contains("Could not create"))
        assertTrue(after.errors.single().message.contains(file.name))
        assertEquals(1, after.history.size)
    }

    @Test
    fun aFailedDefaultRecreationAtStartupKeepsDefaultsRatherThanAnOlderCustomization() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        engine(file, history).start()

        file.delete()
        val files = FlakyFiles(file).apply { failWrites = true }
        val restarted = engine(file, history, files).start()

        assertTrue(restarted.activation is ConfigActivation.Defaults)
        assertFalse(restarted.valid)
        assertTrue(restarted.errors.single().message.contains("Could not create"))
    }

    @Test
    fun aReadFailureKeepsTheActiveSettingsAndReportsTheRead() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val files = FlakyFiles(file)
        val engine = engine(file, history, files)
        val before = engine.start()

        files.failReads = true
        val after = engine.reload()

        assertEquals(before.activation, after.activation)
        assertEquals(BarVisibility.Hidden, after.config.bar.visible)
        assertEquals(1, after.errors.size)
        assertTrue(after.errors.single().message.contains("Could not read"))
    }

    @Test
    fun aStagedValidationDoesNotTouchTheFileActiveStateOrHistory() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        val before = engine.start()

        val rejected = engine.validate(malformed)
        assertFalse(rejected.valid)
        assertEquals(3, rejected.problems.single().line)
        assertEquals(before, engine.state())
        assertEquals(custom, file.readText())
        assertEquals(before.history, engine.state().history)

        val accepted = engine.validate("version = 1\n[bar]\nvisible = \"keyboard\"\n")
        assertTrue(accepted.valid)
        assertEquals(before, engine.state())
        assertEquals(custom, file.readText())
    }

    @Test
    fun validateWithoutTextReportsTheCurrentFileWithoutActivatingIt() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        val before = engine.start()

        file.writeText(malformed)
        val validation = engine.validate()

        assertFalse(validation.valid)
        assertEquals(3, validation.problems.single().line)
        assertEquals(before.activation, validation.active)
        assertEquals(before, engine.state())
        assertEquals(malformed, file.readText())
    }

    @Test
    fun warningsStillActivateTheSupportedSettings() {
        val text = "version = 1\nmystery = true\n[bar]\nvisible = \"hidden\"\n"
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(text) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val state = engine(file, history).start()

        assertTrue(state.valid)
        assertEquals(1, state.warnings.size)
        assertEquals(ConfigSeverity.Warning, state.warnings.single().severity)
        assertEquals(BarVisibility.Hidden, state.config.bar.visible)
        assertEquals(listOf(text), state.history.map { it.text })
    }

    @Test
    fun anErrorNextToAWarningStillBlocksTheWholeCandidate() {
        val text = "version = 1\nmystery = true\n[bar]\nvisible = \"sometimes\"\n"
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(text) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val state = engine(file, history).start()

        assertFalse(state.valid)
        assertTrue(state.activation is ConfigActivation.Defaults)
        assertEquals(1, state.warnings.size)
        assertEquals(1, state.errors.size)
        assertTrue(state.history.isEmpty())
    }

    @Test
    fun setRejectsABadValueBeforeWritingAnything() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        val before = engine.start()

        val failure = assertThrows(IllegalArgumentException::class.java) {
            engine.set("bar.visible", "sometimes")
        }
        assertTrue(failure.message.orEmpty().contains("Line 3"))
        assertEquals(before, engine.state())
        assertEquals(custom, file.readText())
        assertEquals(1, history.versions().size)
    }

    @Test
    fun setAcceptsAGoodValueAndWritesIt() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        engine.start()

        val state = engine.set("bar.visible", "keyboard")

        assertTrue(state.valid)
        assertEquals(BarVisibility.Keyboard, state.config.bar.visible)
        assertTrue(file.readText().contains("visible = \"keyboard\""))
        assertEquals(2, history.versions().size)
    }

    @Test
    fun scrollModeEditsSurviveRestartAndRejectedWrites() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        assertEquals(ScrollOnInput.Stay, engine.start().config.terminal.scrollOnInput)
        val key = "terminal.scroll_on_input"
        for (mode in listOf(ScrollOnInput.Follow, ScrollOnInput.Back, ScrollOnInput.Stay)) {
            val accepted = engine.set(key, mode.configName)
            assertEquals(mode, accepted.config.terminal.scrollOnInput)
            val saved = file.readText()
            assertTrue(saved.startsWith(custom))
            assertTrue(saved.contains("scroll_on_input = \"${mode.configName}\""))
            assertThrows(IllegalArgumentException::class.java) { engine.set(key, "invalid") }
            assertEquals(accepted, engine.state())
            assertEquals(saved, file.readText())
            assertEquals(mode, engine(file, history).start().config.terminal.scrollOnInput)
        }
    }

    @Test
    fun themeEditsSurviveRestartAndRejectedWrites() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        assertEquals(TerminalTheme.Dark, engine.start().config.terminal.theme)
        for (theme in listOf(TerminalTheme.Light, TerminalTheme.System, TerminalTheme.Dark)) {
            val accepted = engine.set("terminal.theme", theme.configName)
            assertEquals(theme, accepted.config.terminal.theme)
            assertTrue(file.readText().contains("theme = \"${theme.configName}\""))
            assertThrows(IllegalArgumentException::class.java) { engine.set("terminal.theme", "sepia") }
            assertEquals(accepted, engine.state())
            assertEquals(theme, engine(file, history).start().config.terminal.theme)
        }
    }

    @Test
    fun setWritesATerminalMarginAndCreatesItsSection() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        engine.start()

        val state = engine.set("terminal.margin_left_dp", "12")

        assertTrue(state.valid)
        assertEquals(TerminalLayoutConfig(marginLeftDp = 12), state.config.terminal)
        assertTrue(file.readText().contains("[terminal]\nmargin_left_dp = 12"))
        assertEquals(2, history.versions().size)
    }

    @Test
    fun setRejectsATerminalMarginOutsideTheRangeBeforeWritingAnything() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        val before = engine.start()

        val failure = assertThrows(IllegalArgumentException::class.java) {
            engine.set("terminal.margin_top_dp", "65")
        }

        assertTrue(failure.message.orEmpty().contains("0 to 64"))
        assertEquals(before, engine.state())
        assertEquals(custom, file.readText())
        assertEquals(1, history.versions().size)
    }

    @Test
    fun setRejectsAnUnknownTerminalKey() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        val before = engine.start()

        val failure = assertThrows(IllegalArgumentException::class.java) {
            engine.set("terminal.margin_right_dp", "4")
        }

        assertTrue(failure.message.orEmpty().contains("cannot write"))
        assertEquals(before, engine.state())
        assertEquals(custom, file.readText())
    }

    @Test
    fun importRejectsAnInvalidFileWithoutReplacingTheBytes() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        val before = engine.start()

        assertThrows(IllegalArgumentException::class.java) { engine.importText(malformed) }

        assertEquals(before, engine.state())
        assertEquals(custom, file.readText())
        assertEquals(1, history.versions().size)
    }

    @Test
    fun importAcceptsAValidFileAndActivatesIt() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        engine.start()

        val imported = "version = 1\n[bar]\nvisible = \"keyboard\"\n"
        val state = engine.importText(imported)

        assertEquals(BarVisibility.Keyboard, state.config.bar.visible)
        assertEquals(imported, file.readText())
        assertEquals(imported, state.history.first().text)
    }

    @Test
    fun rollbackRefusesASnapshotThatNoLongerValidates() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        val before = engine.start()

        assertThrows(IllegalArgumentException::class.java) {
            engine.rollback(ConfigVersion("bad", 1_000, malformed))
        }

        assertEquals(before, engine.state())
        assertEquals(custom, file.readText())
    }

    @Test
    fun anUnrecordableAcceptanceStaysActiveAndSaysTheNextStartWillNotSeeIt() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        // A history directory under a regular file cannot be created, so the snapshot write fails.
        val blocked = File(temporary.newFolder("history"), "blocked").apply { writeText("not a directory") }
        val history = ConfigHistory(File(blocked, "versions"))

        val state = engine(file, history).start()

        assertTrue(state.activation is ConfigActivation.Active)
        assertEquals(BarVisibility.Hidden, state.config.bar.visible)
        assertEquals(custom, file.readText())
        assertTrue("an unsaved snapshot does not reject the settings", state.valid)
        assertNull(state.activation.acceptedAt)
        assertTrue(state.warnings.single().message.contains("could not be saved for the next start"))
    }

    @Test
    fun setDeviceNamePersistsQuotesKeywordsClearsAndUpdatesSynchronously() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        engine.start()

        engine.setDeviceName("abcdef012345", "1234")
        assertEquals("1234", engine.observeDeviceNames().value.localName("abcdef012345"))
        engine.setDeviceName("node.ts.net", "true")
        assertEquals("true", engine.observeDeviceNames().value.localName("node.ts.net"))

        // Clearing removes the entry and falls back without disturbing other devices.
        engine.setDeviceName("abcdef012345", null)
        assertNull(engine.observeDeviceNames().value.localName("abcdef012345"))
        assertEquals("true", engine.observeDeviceNames().value.localName("node.ts.net"))

        // Clearing an already-absent device is a no-op that does not churn history.
        val historySize = engine.state().history.size
        engine.setDeviceName("abcdef012345", "   ")
        assertEquals(historySize, engine.state().history.size)

        // Blank, control-character, or overly long names are rejected without changing the file.
        val beforeText = file.readText()
        assertThrows(IllegalArgumentException::class.java) { engine.setDeviceName("node.ts.net", "bad\n") }
        assertThrows(IllegalArgumentException::class.java) { engine.setDeviceName("   ", "Mac") }
        assertThrows(IllegalArgumentException::class.java) { engine.setDeviceName("node.ts.net", "x".repeat(49)) }
        assertEquals(beforeText, file.readText())
    }

    @Test
    fun setDeviceNameRejectsMalformedFileOnBothSetAndClearWithoutOverwriting() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        engine.start()
        engine.setDeviceName("h1", "Work Mac")

        file.writeText(malformed)
        engine.reload()
        assertTrue(engine.state().activation is ConfigActivation.Retained)

        assertThrows(IllegalArgumentException::class.java) { engine.setDeviceName("h1", "New Name") }
        assertThrows(IllegalArgumentException::class.java) { engine.setDeviceName("h1", null) }
        assertEquals(malformed, file.readText())
        assertEquals("Work Mac", engine.observeDeviceNames().value.localName("h1"))
    }

    @Test
    fun configSetSupportsDottedDeviceIdsAndClearingWithEmptyString() {
        val file = File(temporary.newFolder("config"), "terminal.toml").apply { writeText(custom) }
        val history = ConfigHistory(temporary.newFolder("history"))
        val engine = engine(file, history)
        engine.start()

        engine.set("devices.names.node.ts.net", "\"Office Box\"")
        assertEquals("Office Box", engine.observeDeviceNames().value.localName("node.ts.net"))
        assertThrows(IllegalArgumentException::class.java) { engine.set("devices.names.node.ts.net", "123") }
        assertThrows(IllegalArgumentException::class.java) { engine.set("devices.names.", "\"Bad\"") }

        engine.set("devices.names.node.ts.net", "\"\"")
        assertNull(engine.observeDeviceNames().value.localName("node.ts.net"))
    }

    /** A ConfigFiles that can fail a read or a write, so the fallback paths are exercised. */
    private class FlakyFiles(file: File) : ConfigFiles(file) {
        private val delegate = ConfigFiles(file)
        var failReads = false
        var failWrites = false

        override fun read(): ConfigReadResult =
            if (failReads) ConfigReadResult.Failed(IOException("busy")) else delegate.read()

        override fun replace(text: String) {
            if (failWrites) throw IOException("disk full")
            delegate.replace(text)
        }
    }
}
