package dev.local.ghostterm.config

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Reset and rollback need a bounded, duplicate-free shelf of good files. */
class ConfigHistoryTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun history(): ConfigHistory = ConfigHistory(temporary.newFolder("history"))

    private fun ConfigHistory.texts(): List<String> = versions().map { it.text }

    @Test
    fun versionsComeBackNewestFirst() {
        val history = history()
        history.record("version = 1\n", at = 1_000)
        history.record("version = 2\n", at = 2_000)
        assertEquals(listOf("version = 2\n", "version = 1\n"), history.texts())
        assertEquals(listOf(2_000L, 1_000L), history.versions().map { it.savedAt })
    }

    @Test
    fun recordingTheNewestVersionAgainIsANoOp() {
        val history = history()
        assertTrue(history.record("version = 1\n", at = 1_000))
        assertFalse(history.record("version = 1\n", at = 2_000))
        assertEquals(listOf("version = 1\n"), history.texts())
    }

    @Test
    fun reRecordingAnOlderVersionRefreshesItInsteadOfDuplicatingIt() {
        val history = history()
        history.record("a\n", at = 1_000)
        history.record("b\n", at = 2_000)
        assertTrue(history.record("a\n", at = 3_000))
        assertEquals(listOf("a\n", "b\n"), history.texts())
        assertEquals(2, history.versions().size)
    }

    @Test
    fun onlyTheLastTenDistinctVersionsAreKept() {
        val history = history()
        repeat(12) { index -> history.record("version $index\n", at = 1_000L + index) }
        val texts = history.texts()
        assertEquals(ConfigHistory.LIMIT, texts.size)
        assertEquals("version 11\n", texts.first())
        assertEquals("version 2\n", texts.last())
        assertFalse(texts.contains("version 0\n"))
        assertFalse(texts.contains("version 1\n"))
    }

    @Test
    fun aVersionIsReadableBackAsTheFileItSaved() {
        val history = history()
        val saved = "[bar]\nvisible = \"keyboard\"\n"
        history.record(saved, at = 5_000)
        val version = history.versions().single()
        assertEquals(saved, version.text)
        assertEquals("5000", version.id.substringBefore('-'))
        assertEquals(5_000, version.savedAt)
    }

    @Test
    fun aClockThatStandsStillStillOrdersTheNewestVersionFirst() {
        val history = history()
        history.record("a\n", at = 1_000)
        history.record("b\n", at = 1_000)

        assertEquals(listOf("b\n", "a\n"), history.texts())
        assertEquals(listOf(1_001L, 1_000L), history.versions().map { it.savedAt })
    }

    @Test
    fun anEmptyDirectoryHasNoVersions() {
        assertEquals(emptyList<ConfigVersion>(), history().versions())
    }

    @Test
    fun nonTomlFilesAreIgnored() {
        val directory = temporary.newFolder("mixed")
        File(directory, "notes.txt").writeText("not a version")
        val history = ConfigHistory(directory)
        assertEquals(emptyList<ConfigVersion>(), history.versions())
    }

    @Test
    fun cacheInvalidatesWhenFilesAreAddedOrDeletedExternally() {
        val directory = temporary.newFolder("external")
        val history = ConfigHistory(directory)
        history.record("version = 1\n", at = 1_000)
        assertEquals(listOf("version = 1\n"), history.texts())

        // Simulate an external writer (e.g. another instance or restore) adding a newer snapshot.
        val externalFile = File(directory, "9999-abcdef0123456789.toml")
        externalFile.writeText("version = 2\n")
        // Bump directory mtime deterministically so coarse filesystems still observe the change.
        directory.setLastModified(directory.lastModified() + 2_000L)
        assertEquals(listOf("version = 2\n", "version = 1\n"), history.texts())

        // External deletion also invalidates the cache.
        assertTrue(externalFile.delete())
        directory.setLastModified(directory.lastModified() + 2_000L)
        assertEquals(listOf("version = 1\n"), history.texts())
    }

    @Test
    fun failedWriteDoesNotCorruptCachedVersions() {
        val blocked = File(temporary.newFolder("blocked"), "regular-file").apply { writeText("x") }
        val history = ConfigHistory(File(blocked, "versions"))
        assertEquals(emptyList<ConfigVersion>(), history.versions())
        var failed = false
        try {
            history.record("version = 1\n", at = 1_000)
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(emptyList<ConfigVersion>(), history.versions())
    }
}
