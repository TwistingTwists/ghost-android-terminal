package dev.local.ghostterm.runtime

import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictationStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun databaseUpgradesFromVersionsOneTwoAndThreeCreatePartialAudioIndex() {
        val from1 = dictationUpgradeStatements(1, DICTATION_DB_VERSION)
        assertTrue(from1.any { it.contains("RENAME TO previous_feedback") })
        assertTrue(from1.any { it.contains("DROP TABLE previous_feedback") })
        assertEquals(FEEDBACK_AUDIO_INDEX_SQL, from1.last())

        val from2 = dictationUpgradeStatements(2, DICTATION_DB_VERSION)
        assertEquals(4, from2.size)
        assertTrue(from2.any { it.contains("ADD COLUMN audio_file") })
        assertEquals(FEEDBACK_AUDIO_INDEX_SQL, from2.last())

        val from3 = dictationUpgradeStatements(3, DICTATION_DB_VERSION)
        assertEquals(listOf(FEEDBACK_AUDIO_INDEX_SQL), from3)
    }

    @Test
    fun unsupportedDatabaseUpgradeVersionsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { dictationUpgradeStatements(0, DICTATION_DB_VERSION) }
        assertThrows(IllegalArgumentException::class.java) { dictationUpgradeStatements(4, DICTATION_DB_VERSION) }
        assertThrows(IllegalArgumentException::class.java) { dictationUpgradeStatements(3, 3) }
        assertThrows(IllegalArgumentException::class.java) { dictationUpgradeStatements(3, 5) }
    }

    @Test
    fun wavHeaderEncodesMonoPcm16MetadataInLittleEndian() {
        val header = wavHeader(pcmBytes = 32_000L, sampleRate = 16_000)
        assertEquals(44, header.size)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals(32_036, bb.getInt(4))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(header, 12, 4, Charsets.US_ASCII))
        assertEquals(16, bb.getInt(16))
        assertEquals(1.toShort(), bb.getShort(20))
        assertEquals(1.toShort(), bb.getShort(22))
        assertEquals(16_000, bb.getInt(24))
        assertEquals(32_000, bb.getInt(28))
        assertEquals(2.toShort(), bb.getShort(32))
        assertEquals(16.toShort(), bb.getShort(34))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        assertEquals(32_000, bb.getInt(40))
    }

    @Test
    fun exportWritesStoredWavEntriesAndDeflatedManifestAcrossEdgeSizes() {
        val emptyPcm = File(temp.root, "empty.pcm").apply { writeBytes(ByteArray(0)) }
        val tinyPcm = File(temp.root, "tiny.pcm").apply { writeBytes(byteArrayOf(0x11, 0x22)) }
        val largePcm = File(temp.root, "large.pcm").apply {
            writeBytes(ByteArray(512 * 1024 + 13) { i -> ((i * 31) xor (i ushr 7)).toByte() })
        }
        val manifestBytes = "{\"schema_version\":2,\"recording_id\":\"large\"}\n".repeat(40).toByteArray(Charsets.UTF_8)
        val zipFile = File(temp.root, "export.zip")
        val buffer = ByteArray(64 * 1024)

        ZipOutputStream(BufferedOutputStream(zipFile.outputStream(), buffer.size)).use { zip ->
            zip.writeStoredWav("empty.wav", emptyPcm, 16_000, buffer)
            zip.writeStoredWav("tiny.wav", tinyPcm, 48_000, buffer)
            zip.writeStoredWav("large.wav", largePcm, 16_000, buffer)
            zip.putNextEntry(ZipEntry("manifest.jsonl"))
            zip.write(manifestBytes)
            zip.closeEntry()
        }

        ZipFile(zipFile).use { zf ->
            verifyStoredWav(zf, "empty.wav", emptyPcm.readBytes(), 16_000)
            verifyStoredWav(zf, "tiny.wav", tinyPcm.readBytes(), 48_000)
            verifyStoredWav(zf, "large.wav", largePcm.readBytes(), 16_000)

            val manifest = requireNotNull(zf.getEntry("manifest.jsonl"))
            assertEquals(ZipEntry.DEFLATED, manifest.method)
            assertTrue(manifest.compressedSize < manifest.size)
            assertArrayEquals(manifestBytes, zf.getInputStream(manifest).use { it.readBytes() })
        }
    }

    @Test
    fun exportReusesBufferAcross250RecordingsWithValidCrcs() {
        val pcmBytes = ByteArray(16_000) { i -> ((i * 73) xor 0x5A).toByte() }
        val pcmFile = File(temp.root, "sample.pcm").apply { writeBytes(pcmBytes) }
        val zipFile = File(temp.root, "batch250.zip")
        val sharedBuffer = ByteArray(64 * 1024)

        ZipOutputStream(BufferedOutputStream(zipFile.outputStream(), sharedBuffer.size)).use { zip ->
            repeat(250) { index ->
                zip.writeStoredWav("rec-$index.wav", pcmFile, 16_000, sharedBuffer)
            }
        }

        ZipFile(zipFile).use { zf ->
            assertEquals(250, zf.size())
            for (index in listOf(0, 1, 124, 249)) {
                verifyStoredWav(zf, "rec-$index.wav", pcmBytes, 16_000)
            }
        }
    }

    @Test
    fun writeStoredWavHandlesConcurrentGrowthShrinkAndMissingFile() {
        val fullPayload = ByteArray(1024) { it.toByte() }
        val backing = File(temp.root, "growing.pcm").apply { writeBytes(fullPayload) }

        // Simulate file that grew after length() snapshot: length() reports 512, disk has 1024.
        val grewFile = object : File(backing.path) {
            override fun length(): Long = 512L
        }
        val zipGrew = File(temp.root, "grew.zip")
        ZipOutputStream(zipGrew.outputStream()).use { zip ->
            zip.writeStoredWav("grew.wav", grewFile, 16_000)
        }
        ZipFile(zipGrew).use { zf ->
            verifyStoredWav(zf, "grew.wav", fullPayload.copyOf(512), 16_000)
        }

        // Simulate file that shrank before CRC read: length() reports 2048, disk has 1024.
        val shrankFile = object : File(backing.path) {
            override fun length(): Long = 2048L
        }
        val zipShrank = File(temp.root, "shrank.zip")
        ZipOutputStream(zipShrank.outputStream()).use { zip ->
            zip.writeStoredWav("shrank.wav", shrankFile, 16_000)
        }
        ZipFile(zipShrank).use { zf ->
            verifyStoredWav(zf, "shrank.wav", fullPayload, 16_000)
        }

        val missing = File(temp.root, "missing.pcm")
        val zipMissing = File(temp.root, "missing.zip")
        assertThrows(IOException::class.java) {
            ZipOutputStream(zipMissing.outputStream()).use { zip ->
                zip.writeStoredWav("missing.wav", missing, 16_000)
            }
        }
    }

    private fun verifyStoredWav(zf: ZipFile, name: String, expectedPcm: ByteArray, sampleRate: Int) {
        val entry = requireNotNull(zf.getEntry(name))
        val expectedHeader = wavHeader(expectedPcm.size.toLong(), sampleRate)
        val expectedFull = expectedHeader + expectedPcm
        assertEquals(ZipEntry.STORED, entry.method)
        assertEquals(expectedFull.size.toLong(), entry.size)
        assertEquals(expectedFull.size.toLong(), entry.compressedSize)
        val actual = zf.getInputStream(entry).use { it.readBytes() }
        assertArrayEquals(expectedFull, actual)
        val crc = CRC32().apply { update(actual) }
        assertEquals(crc.value, entry.crc)
    }

    @Test
    fun manifestJsonLineMatchesJsonObjectAcrossEscapesUnicodeAndNullables() {
        data class Row(
            val id: String,
            val ts: Long,
            val action: String,
            val heard: String,
            val draft: String,
            val inserted: String?,
            val audioFile: String?,
            val rate: Int?,
            val audioMs: Long?,
        )

        val allControls = buildString {
            for (code in 0x00..0x1F) append(code.toChar())
        }
        val rows = listOf(
            Row(
                id = "rec-1",
                ts = 1_750_000_000_123L,
                action = "insert",
                heard = "hello \"world\" \\ path/to/file",
                draft = "line1\nline2\r\n\tindented\b\u000C",
                inserted = "controls:$allControls",
                audioFile = "rec-1.wav",
                rate = 16_000,
                audioMs = 2_450L,
            ),
            Row(
                id = "rec-2",
                ts = 0L,
                action = "discard",
                heard = "café 日本語 مرحبا 👨‍👩‍👧‍👦",
                draft = "",
                inserted = null,
                audioFile = null,
                rate = null,
                audioMs = null,
            ),
            Row(
                id = "rec-\"quoted\"\\3",
                ts = -1L,
                action = "insert",
                heard = "</script> <tag> & 'single'",
                draft = "plain text without escapes",
                inserted = "plain text without escapes",
                audioFile = null,
                rate = 48_000,
                audioMs = 0L,
            ),
        )

        val reusable = StringBuilder(512)
        for (row in rows) {
            reusable.setLength(0)
            appendManifestJsonLine(
                out = reusable,
                schemaVersion = 2,
                recordingId = row.id,
                recordedAtMs = row.ts,
                action = row.action,
                heard = row.heard,
                draft = row.draft,
                inserted = row.inserted,
                audioFile = row.audioFile,
                audioSampleRate = row.rate,
                audioMs = row.audioMs,
            )
            val line = reusable.toString()
            assertTrue("JSONL line must not contain raw newlines: $line", !line.contains('\n') && !line.contains('\r'))

            val parsed = JSONObject(line)
            val expected = JSONObject(
                JSONObject()
                    .put("schema_version", 2)
                    .put("recording_id", row.id)
                    .put("recorded_at_ms", row.ts)
                    .put("action", row.action)
                    .put("heard", row.heard)
                    .put("draft", row.draft)
                    .put("inserted", row.inserted ?: JSONObject.NULL)
                    .put("audio_file", row.audioFile ?: JSONObject.NULL)
                    .put("audio_sample_rate", row.rate ?: JSONObject.NULL)
                    .put("audio_ms", row.audioMs ?: JSONObject.NULL)
                    .toString(),
            )

            assertEquals(expected.length(), parsed.length())
            for (key in expected.keys()) {
                assertTrue("Missing key $key", parsed.has(key))
                assertEquals("Value mismatch for key $key in row ${row.id}", expected.get(key), parsed.get(key))
            }
        }
    }
}
