package dev.local.ghostterm.runtime

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import dev.local.ghostterm.config.DictationConfigState
import dev.local.ghostterm.config.DictationConfigStore
import dev.local.ghostterm.core.dictation.Corrections
import dev.local.ghostterm.core.dictation.DictationAction
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.DictationCorrection
import dev.local.ghostterm.core.dictation.dictationSingleLine
import dev.local.ghostterm.core.dictation.spokenPhrase
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

internal const val DICTATION_DB_VERSION = 4
internal const val DICTATION_FEEDBACK_LIMIT = 50_000
internal const val FEEDBACK_AUDIO_INDEX_SQL =
    "CREATE INDEX IF NOT EXISTS idx_feedback_audio_recorded ON feedback(recorded_at_ms) WHERE audio_file IS NOT NULL"

private const val EXPORT_BUFFER_BYTES = 64 * 1024
private const val WAV_HEADER_BYTES = 44
private const val UNKNOWN_FEEDBACK_COUNT = -1L
private const val MANIFEST_HEX_DIGITS = "0123456789abcdef"

/**
 * Formats one `manifest.jsonl` row directly into [out] without per-row `JSONObject` allocation,
 * matching the canonical export schema and RFC 8259 string escaping.
 */
internal fun appendManifestJsonLine(
    out: StringBuilder,
    schemaVersion: Int,
    recordingId: String,
    recordedAtMs: Long,
    action: String,
    heard: String,
    draft: String,
    inserted: String?,
    audioFile: String?,
    audioSampleRate: Int?,
    audioMs: Long?,
) {
    out.append("{\"schema_version\":").append(schemaVersion)
    out.append(",\"recording_id\":")
    appendJsonString(out, recordingId)
    out.append(",\"recorded_at_ms\":").append(recordedAtMs)
    out.append(",\"action\":")
    appendJsonString(out, action)
    out.append(",\"heard\":")
    appendJsonString(out, heard)
    out.append(",\"draft\":")
    appendJsonString(out, draft)
    out.append(",\"inserted\":")
    appendNullableJsonString(out, inserted)
    out.append(",\"audio_file\":")
    appendNullableJsonString(out, audioFile)
    out.append(",\"audio_sample_rate\":")
    if (audioSampleRate != null) out.append(audioSampleRate) else out.append("null")
    out.append(",\"audio_ms\":")
    if (audioMs != null) out.append(audioMs) else out.append("null")
    out.append('}')
}

private fun appendNullableJsonString(out: StringBuilder, value: String?) {
    if (value == null) out.append("null") else appendJsonString(out, value)
}

private fun appendJsonString(out: StringBuilder, value: String) {
    out.append('"')
    var chunkStart = 0
    val length = value.length
    for (i in 0 until length) {
        val c = value[i]
        val escape = when (c) {
            '"' -> "\\\""
            '\\' -> "\\\\"
            '\b' -> "\\b"
            '\u000C' -> "\\f"
            '\n' -> "\\n"
            '\r' -> "\\r"
            '\t' -> "\\t"
            else -> if (c.code <= 0x1F) null else continue
        }
        if (i > chunkStart) out.append(value, chunkStart, i)
        if (escape != null) {
            out.append(escape)
        } else {
            val code = c.code
            out.append("\\u00")
            out.append(MANIFEST_HEX_DIGITS[(code ushr 4) and 0xF])
            out.append(MANIFEST_HEX_DIGITS[code and 0xF])
        }
        chunkStart = i + 1
    }
    if (chunkStart < length) out.append(value, chunkStart, length)
    out.append('"')
}

/**
 * The audio behind a recording: the file and the rate it was captured at, both or neither.
 *
 * Writing a WAV needs a file and a rate together, and the two used to be kept in step by a derived
 * `wav` boolean whose call sites then asserted `pcm!!` and `rate!!` to get back what the compiler
 * had just been told to forget. Pairing them makes the compiler hold that invariant instead.
 */
internal fun recordedAudio(pcm: File?, rate: Int?): Pair<File, Int>? =
    pcm?.let { file -> rate?.let { file to it } }

internal fun dictationFeedbackTableSql(): String =
    """
    CREATE TABLE feedback (
        id INTEGER PRIMARY KEY,
        recording_id TEXT NOT NULL,
        recorded_at_ms INTEGER NOT NULL,
        action TEXT NOT NULL,
        heard TEXT NOT NULL,
        draft TEXT NOT NULL,
        inserted TEXT,
        edit_base TEXT,
        rejected_from TEXT,
        rejected_to TEXT,
        audio_file TEXT,
        audio_sample_rate INTEGER,
        audio_ms INTEGER,
        UNIQUE(recording_id, action)
    )
    """.trimIndent()

internal fun dictationUpgradeStatements(oldVersion: Int, newVersion: Int): List<String> {
    require(newVersion == DICTATION_DB_VERSION) { "Unsupported dictation database upgrade." }
    require(oldVersion in 1 until DICTATION_DB_VERSION) {
        "Unsupported dictation database upgrade from $oldVersion."
    }
    return buildList {
        when (oldVersion) {
            1 -> {
                add("ALTER TABLE feedback RENAME TO previous_feedback")
                add(dictationFeedbackTableSql())
                add(
                    """
                    INSERT INTO feedback (id, recording_id, recorded_at_ms, action, heard, draft, inserted, edit_base)
                    SELECT id, recording_id, recorded_at_ms, 'insert', heard, draft, inserted, draft
                    FROM previous_feedback
                    """.trimIndent(),
                )
                add("DROP TABLE previous_feedback")
            }
            2 -> {
                add("ALTER TABLE feedback ADD COLUMN audio_file TEXT")
                add("ALTER TABLE feedback ADD COLUMN audio_sample_rate INTEGER")
                add("ALTER TABLE feedback ADD COLUMN audio_ms INTEGER")
            }
            3 -> Unit
        }
        if (oldVersion < 4) add(FEEDBACK_AUDIO_INDEX_SQL)
    }
}

internal fun wavHeader(pcmBytes: Long, sampleRate: Int): ByteArray =
    ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray(Charsets.US_ASCII))
        .putInt((36L + pcmBytes).toInt())
        .put("WAVE".toByteArray(Charsets.US_ASCII))
        .put("fmt ".toByteArray(Charsets.US_ASCII))
        .putInt(16)
        .putShort(1)
        .putShort(1)
        .putInt(sampleRate)
        .putInt(sampleRate * 2)
        .putShort(2)
        .putShort(16)
        .put("data".toByteArray(Charsets.US_ASCII))
        .putInt(pcmBytes.toInt())
        .array()

private class WavCrc(val crc: Long, val readBytes: Long)

private fun computeWavCrc(pcm: File, header: ByteArray, limit: Long, buffer: ByteArray): WavCrc {
    val crc = CRC32()
    crc.update(header)
    var totalRead = 0L
    pcm.inputStream().use { input ->
        while (totalRead < limit) {
            val toRead = minOf(buffer.size.toLong(), limit - totalRead).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read < 0) break
            crc.update(buffer, 0, read)
            totalRead += read
        }
    }
    return WavCrc(crc.value, totalRead)
}

/**
 * Writes a 16-bit mono PCM recording as an uncompressed (`STORED`) WAV zip entry.
 *
 * Raw microphone PCM is nearly incompressible under DEFLATE, so storing it directly with a
 * precomputed CRC32 avoids burning CPU for negligible size savings while preserving zip integrity
 * checks. Reads exactly the snapshotted byte count so concurrent appends cannot mismatch the
 * entry size or CRC.
 */
internal fun ZipOutputStream.writeStoredWav(
    name: String,
    pcm: File,
    sampleRate: Int,
    buffer: ByteArray = ByteArray(EXPORT_BUFFER_BYTES),
) {
    var pcmBytes = pcm.length()
    var header = wavHeader(pcmBytes, sampleRate)
    var digest = computeWavCrc(pcm, header, pcmBytes, buffer)
    if (digest.readBytes < pcmBytes) {
        pcmBytes = digest.readBytes
        header = wavHeader(pcmBytes, sampleRate)
        digest = computeWavCrc(pcm, header, pcmBytes, buffer)
        if (digest.readBytes < pcmBytes) {
            throw IOException("Audio file changed during export: ${pcm.name}")
        }
    }
    val totalBytes = WAV_HEADER_BYTES + pcmBytes
    val entry = ZipEntry(name).apply {
        method = ZipEntry.STORED
        size = totalBytes
        compressedSize = totalBytes
        crc = digest.crc
    }
    putNextEntry(entry)
    write(header)
    pcm.inputStream().use { input ->
        var remaining = pcmBytes
        while (remaining > 0L) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read < 0) throw IOException("Audio file truncated during export: ${pcm.name}")
            write(buffer, 0, read)
            remaining -= read
        }
    }
    closeEntry()
}

/**
 * The personal dictation corpus: every take, what it heard, what it inserted, and its audio.
 * Rows are capped at [DICTATION_FEEDBACK_LIMIT] and audio ages out after [AUDIO_RETENTION_DAYS];
 * text is never rewritten, so an export can always be reproduced from the database.
 */
internal class DictationStore(
    private val context: Context,
    private val audioDirectory: File,
    private val configStore: DictationConfigStore?,
    private val io: CoroutineDispatcher,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Corrections {
    private companion object {
        const val AUDIO_RETENTION_DAYS = 180L
        const val MILLIS_PER_DAY = 86_400_000L
        const val MILLIS_PER_HOUR = 3_600_000L
        const val SCHEMA_VERSION = 2
    }

    @Volatile private var sweptAt = 0L
    @Volatile private var feedbackCount = UNKNOWN_FEEDBACK_COUNT

    private val database = object : SQLiteOpenHelper(context, "dictation.db", null, DICTATION_DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(dictationFeedbackTableSql())
            db.execSQL(FEEDBACK_AUDIO_INDEX_SQL)
            db.execSQL("CREATE TABLE aliases (phrase TEXT PRIMARY KEY NOT NULL, replacement TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            for (statement in dictationUpgradeStatements(oldVersion, newVersion)) {
                db.execSQL(statement)
            }
        }
    }

    override suspend fun saveCorrection(correction: DictationCorrection): Unit = withContext(io) {
        val db = database.writableDatabase
        val now = nowMillis()
        val cutoff = now - AUDIO_RETENTION_DAYS * MILLIS_PER_DAY
        val staleAudio = mutableListOf<String>()
        var committed = false
        db.beginTransaction()
        try {
            var count = ensureFeedbackCount(db)
            val rowId = db.insertWithOnConflict("feedback", null, ContentValues().apply {
                put("recording_id", correction.draft.id)
                put("recorded_at_ms", now)
                put("action", if (correction.action == DictationAction.Discard) "discard" else "insert")
                put("heard", correction.draft.heard)
                put("draft", correction.draft.shown)
                put("inserted", correction.inserted)
                put("edit_base", correction.draft.shown)
                put("audio_file", correction.audio?.file)
                put("audio_sample_rate", correction.audio?.sampleRate)
                put("audio_ms", correction.audio?.durationMillis)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            if (rowId != -1L) count++
            count = trim(db, count, staleAudio)
            pruneAudio(db, cutoff, staleAudio)
            db.setTransactionSuccessful()
            feedbackCount = count
            committed = true
        } finally {
            if (!committed) feedbackCount = UNKNOWN_FEEDBACK_COUNT
            var ended = false
            try {
                db.endTransaction()
                ended = true
            } finally {
                if (!ended) feedbackCount = UNKNOWN_FEEDBACK_COUNT
            }
        }
        if (committed) {
            deleteAudio(staleAudio)
            sweepOldAudioFiles(now, cutoff)
        }
    }

    private fun ensureFeedbackCount(db: SQLiteDatabase): Long {
        val cached = feedbackCount
        if (cached >= 0L) return cached
        return db.rawQuery("SELECT COUNT(*) FROM feedback", null).use { rows ->
            if (rows.moveToFirst()) rows.getLong(0) else 0L
        }
    }

    /** Drops rows past the corpus limit, recording their audio files for post-commit deletion. */
    private fun trim(db: SQLiteDatabase, currentCount: Long, staleAudio: MutableList<String>): Long {
        val excess = currentCount - DICTATION_FEEDBACK_LIMIT
        if (excess <= 0L) return currentCount
        var lastId = -1L
        var rowsSeen = 0L
        db.rawQuery(
            "SELECT id, audio_file FROM feedback ORDER BY id ASC LIMIT ?",
            arrayOf(excess.toString()),
        ).use { rows ->
            while (rows.moveToNext()) {
                lastId = rows.getLong(0)
                if (!rows.isNull(1)) staleAudio += rows.getString(1)
                rowsSeen++
            }
        }
        if (rowsSeen == 0L) return 0L
        val deleted = db.delete("feedback", "id <= ?", arrayOf(lastId.toString())).toLong()
        return if (rowsSeen < excess) UNKNOWN_FEEDBACK_COUNT else (currentCount - deleted).coerceAtLeast(0L)
    }

    /** Keeps the audio bounded to a retention window; the transcripts stay. */
    private fun pruneAudio(db: SQLiteDatabase, cutoff: Long, staleAudio: MutableList<String>) {
        var found = false
        db.rawQuery(
            "SELECT audio_file FROM feedback WHERE audio_file IS NOT NULL AND recorded_at_ms < ?",
            arrayOf(cutoff.toString()),
        ).use { rows ->
            while (rows.moveToNext()) {
                staleAudio += rows.getString(0)
                found = true
            }
        }
        if (found) {
            db.execSQL(
                "UPDATE feedback SET audio_file = NULL WHERE audio_file IS NOT NULL AND recorded_at_ms < ?",
                arrayOf<Any>(cutoff),
            )
        }
    }

    private fun sweepOldAudioFiles(now: Long, cutoff: Long) {
        if (now - sweptAt < MILLIS_PER_HOUR) return
        sweptAt = now
        audioDirectory.listFiles()?.forEach { file ->
            if (file.lastModified() < cutoff) file.delete()
        }
    }

    private fun deleteAudio(files: List<String>) {
        for (name in files) File(audioDirectory, name).delete()
    }

    fun configState(): StateFlow<DictationConfigState>? = configStore?.observe()

    override suspend fun aliases(): List<DictationAlias> = withContext(io) { readAliases() }

    fun readAliases(): List<DictationAlias> = configStore?.current()?.aliases ?: readSqliteAliases()

    private fun readSqliteAliases(): List<DictationAlias> =
        database.readableDatabase.rawQuery("SELECT phrase, replacement FROM aliases ORDER BY phrase", null).use { rows ->
            buildList {
                while (rows.moveToNext()) add(DictationAlias(rows.getString(0), rows.getString(1)))
            }
        }

    suspend fun saveAlias(original: String?, phrase: String, replacement: String): Unit = withContext(io) {
        if (configStore != null) {
            configStore.saveAlias(original, phrase, replacement)
            return@withContext
        }
        val spoken = spokenPhrase(phrase)
        val inserted = replacement.dictationSingleLine().trim()
        require(spoken.length in 1..120 && inserted.length in 1..512) {
            "Enter a spoken phrase (up to 120 characters) and replacement (up to 512)."
        }
        val values = ContentValues().apply {
            put("phrase", spoken)
            put("replacement", inserted)
        }
        val db = database.writableDatabase
        try {
            if (original == null) db.insertOrThrow("aliases", null, values)
            else check(db.update("aliases", values, "phrase = ?", arrayOf(original)) == 1) { "This alias was removed." }
        } catch (error: SQLiteConstraintException) {
            throw IllegalArgumentException("An alias already uses that spoken phrase.", error)
        }
    }

    suspend fun deleteAlias(phrase: String): Unit = withContext(io) {
        if (configStore != null) {
            configStore.deleteAlias(phrase)
            return@withContext
        }
        database.writableDatabase.delete("aliases", "phrase = ?", arrayOf(phrase))
    }

    suspend fun clearCorrections(): Unit = withContext(io) {
        val db = database.writableDatabase
        var committed = false
        db.beginTransaction()
        try {
            db.delete("feedback", null, null)
            db.setTransactionSuccessful()
            feedbackCount = 0L
            committed = true
        } finally {
            if (!committed) feedbackCount = UNKNOWN_FEEDBACK_COUNT
            var ended = false
            try {
                db.endTransaction()
                ended = true
            } finally {
                if (!ended) feedbackCount = UNKNOWN_FEEDBACK_COUNT
            }
        }
        audioDirectory.deleteRecursively()
    }

    /**
     * Writes `manifest.jsonl` plus one WAV per recording into a zip the user picked. The samples are
     * the ones Phonon consumed, so a WAV is 16-bit mono at its own `audio_sample_rate`.
     */
    suspend fun export(uri: Uri): Int = withContext(io) {
        val destination = checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) {
            "Could not open the export file."
        }
        val manifest = File.createTempFile("dictation", ".jsonl", context.cacheDir)
        try {
            var exported = 0
            val copyBuffer = ByteArray(EXPORT_BUFFER_BYTES)
            val lineBuffer = StringBuilder(512)
            manifest.bufferedWriter(Charsets.UTF_8).use { writer ->
                ZipOutputStream(BufferedOutputStream(destination, EXPORT_BUFFER_BYTES)).use { zip ->
                    database.readableDatabase.rawQuery(
                        """
                        SELECT recording_id, recorded_at_ms, action, heard, draft, inserted,
                               audio_file, audio_sample_rate, audio_ms
                        FROM feedback ORDER BY id
                        """.trimIndent(),
                        null,
                    ).use { rows ->
                        while (rows.moveToNext()) {
                            val recording = rows.getString(0)
                            val pcm = rows.getString(6)?.let { File(audioDirectory, it) }?.takeIf { it.isFile }
                            val rate = if (rows.isNull(7)) null else rows.getInt(7)
                            // One value, so a listed WAV and the bytes behind it cannot disagree.
                            val audio = recordedAudio(pcm, rate)
                            val wavName = if (audio != null) "$recording.wav" else null
                            lineBuffer.setLength(0)
                            appendManifestJsonLine(
                                out = lineBuffer,
                                schemaVersion = SCHEMA_VERSION,
                                recordingId = recording,
                                recordedAtMs = rows.getLong(1),
                                action = rows.getString(2),
                                heard = rows.getString(3),
                                draft = rows.getString(4),
                                inserted = rows.getString(5),
                                audioFile = wavName,
                                audioSampleRate = rate,
                                audioMs = if (rows.isNull(8)) null else rows.getLong(8),
                            )
                            writer.append(lineBuffer)
                            writer.newLine()
                            if (audio != null && wavName != null) {
                                zip.writeStoredWav(wavName, audio.first, audio.second, copyBuffer)
                            }
                            exported++
                        }
                    }
                    // The writer stays open while the zip is finished, so flush before reading it back.
                    writer.flush()
                    zip.putNextEntry(ZipEntry("manifest.jsonl"))
                    manifest.inputStream().use { input ->
                        while (true) {
                            val read = input.read(copyBuffer)
                            if (read < 0) break
                            zip.write(copyBuffer, 0, read)
                        }
                    }
                    zip.closeEntry()
                }
            }
            exported
        } finally {
            manifest.delete()
        }
    }
}
