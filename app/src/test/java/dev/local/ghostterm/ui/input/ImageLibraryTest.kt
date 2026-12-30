package dev.local.ghostterm.ui.input

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageLibraryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun listsRegularPasteFilesSortedNewestFirstAndExcludesPartNonPasteDirsAndSymlinks() {
        val dir = temp.newFolder("pasted-images")
        val oldest = File(dir, "paste-1.png").apply {
            writeBytes(ByteArray(100))
            setLastModified(1_700_000_001_000L)
        }
        val newest = File(dir, "paste-2.webp").apply {
            writeBytes(ByteArray(250))
            setLastModified(1_700_000_003_000L)
        }
        val middle = File(dir, "paste-3.jpg").apply {
            writeBytes(ByteArray(42))
            setLastModified(1_700_000_002_000L)
        }
        // Excluded entries
        File(dir, "paste-active.png.part").writeBytes(ByteArray(50))
        File(dir, "other-image.png").writeBytes(ByteArray(75))
        File(dir, "paste-subdir").mkdir()
        val externalTarget = temp.newFile("secret.txt").apply { writeText("secret") }
        Files.createSymbolicLink(File(dir, "paste-link.png").toPath(), externalTarget.toPath())
        Files.createSymbolicLink(File(dir, "paste-dangling.png").toPath(), File(dir, "does-not-exist").toPath())

        val listed = listSavedImages(dir)

        assertEquals(listOf(newest.name, middle.name, oldest.name), listed.map { it.file.name })
        assertEquals(listOf(250L, 42L, 100L), listed.map { it.sizeBytes })
        assertEquals(
            listOf(1_700_000_003_000L, 1_700_000_002_000L, 1_700_000_001_000L),
            listed.map { it.lastModifiedMs },
        )
    }

    @Test
    fun returnsEmptyListForMissingDirectoryAndSortsManyFilesDeterministically() {
        val missing = File(temp.root, "nonexistent")
        assertTrue(listSavedImages(missing).isEmpty())

        val dir = temp.newFolder("many-images")
        val baseTime = 1_750_000_000_000L
        for (i in 0 until 200) {
            File(dir, "paste-%03d.png".format(i)).apply {
                writeBytes(ByteArray(i + 1))
                setLastModified(baseTime + i * 1_000L)
            }
        }
        val listed = listSavedImages(dir)
        assertEquals(200, listed.size)
        assertEquals("paste-199.png", listed.first().file.name)
        assertEquals(200L, listed.first().sizeBytes)
        assertEquals("paste-000.png", listed.last().file.name)
        assertEquals(1L, listed.last().sizeBytes)
        assertTrue(listed.zipWithNext().all { it.first.lastModifiedMs >= it.second.lastModifiedMs })
    }
}
