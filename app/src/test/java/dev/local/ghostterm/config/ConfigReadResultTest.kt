package dev.local.ghostterm.config

import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The read policy behind "a failed read cannot overwrite user bytes": a file that still exists but
 * cannot be read is never treated as a missing file, so nobody recreates the defaults over it.
 */
class ConfigReadResultTest {
    @Test
    fun aGoodReadIsTheText() {
        val outcome = readConfigFile(read = { "version = 1\n" }, exists = { true })
        assertEquals(ConfigReadResult.Text("version = 1\n"), outcome)
    }

    @Test
    fun aFailedReadOfAnExistingFileIsAFailureNotAMissingFile() {
        val failure = IllegalStateException("EACCES")
        val outcome = readConfigFile(read = { throw failure }, exists = { true })
        assertTrue(outcome is ConfigReadResult.Failed)
        assertEquals(failure, (outcome as ConfigReadResult.Failed).failure)
    }

    @Test
    fun aReadOfAFileThatIsGoneIsMissing() {
        val outcome = readConfigFile(read = { throw FileNotFoundException("terminal.toml") }, exists = { false })
        assertEquals(ConfigReadResult.Missing, outcome)
    }

    @Test
    fun aReadThatFailsAfterTheFileDisappearsIsMissing() {
        // The exists() probe runs after the exception, so a vanished file recreates the defaults.
        var probes = 0
        val outcome = readConfigFile(read = { throw FileNotFoundException() }, exists = { probes++; false })
        assertEquals(ConfigReadResult.Missing, outcome)
        assertEquals(1, probes)
    }
}
