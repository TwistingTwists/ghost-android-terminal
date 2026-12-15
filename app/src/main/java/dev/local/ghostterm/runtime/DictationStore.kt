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
import kotlinx.coroutines.flow.StateFlow
import dev.local.ghostterm.core.dictation.DictationAction
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.DictationCorrection
import dev.local.ghostterm.core.dictation.dictationSingleLine
import dev.local.ghostterm.core.dictation.spokenPhrase
import java.io.BufferedOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The audio behind a recording: the file and the rate it was captured at, both or neither.
 *
 * Writing a WAV needs a file and a rate together, and the two used to be kept in step by a derived
 * `wav` boolean whose call sites then asserted `pcm!!` and `rate!!` to get back what the compiler
 * had just been told to forget. Pairing them makes the compiler hold that invariant instead.
 */
internal fun recordedAudio(pcm: File?, rate: Int?): Pair<File, Int>? =
    pcm?.let { file -> rate?.let { file to it } }

/**
 * The personal dictation corpus: every take, what it heard, what it inserted, and its audio.
 * Rows are capped at [FEEDBACK_LIMIT] and audio ages out after [AUDIO_RETENTION_DAYS]; text is
 * never rewritten, so an export can always be reproduced from the database.
 */
internal class DictationStore(
    private val context: Context,
    private val audioDirectory: File,
    private val configStore: DictationConfigStore? = null,
) : Corrections {
    private companion object {
        const val FEEDBACK_LIMIT = 50_000
        const val AUDIO_RETENTION_DAYS = 180L
        const val MILLIS_PER_DAY = 86_400_000L
        const val MILLIS_PER_HOUR = 3_600_000L
        const val SCHEMA_VERSION = 2
    }

    @Volatile private var sweptAt = 0L

    private val database = object : SQLiteOpenHelper(context, "dictation.db", null, 3) {
        override fun onCreate(db: SQLiteDatabase) {
            createFeedbackTable(db)
            db.execSQL("CREATE TABLE aliases (phrase TEXT PRIMARY KEY NOT NULL, replacement TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            require(newVersion == 3) { "Unsupported dictation database upgrade." }
            when (oldVersion) {
                1 -> {
                    db.execSQL("ALTER TABLE feedback RENAME TO previous_feedback")
                    createFeedbackTable(db)
                    db.execSQL(
                        """
                        INSERT INTO feedback (id, recording_id, recorded_at_ms, action, heard, draft, inserted, edit_base)
                        SELECT id, recording_id, recorded_at_ms, 'insert', heard, draft, inserted, draft
                        FROM previous_feedback
                        """.trimIndent(),
                    )
                    db.execSQL("DROP TABLE previous_feedback")
                }
                2 -> {
                    db.execSQL("ALTER TABLE feedback ADD COLUMN audio_file TEXT")
                    db.execSQL("ALTER TABLE feedback ADD COLUMN audio_sample_rate INTEGER")
                    db.execSQL("ALTER TABLE feedback ADD COLUMN audio_ms INTEGER")
                }
                else -> throw IllegalArgumentException("Unsupported dictation database upgrade from $oldVersion.")
            }
        }
    }

    private fun createFeedbackTable(db: SQLiteDatabase) {
        db.execSQL(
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
            """.trimIndent(),
        )
    }

    override suspend fun saveCorrection(correction: DictationCorrection): Unit = withContext(Dispatchers.IO) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict("feedback", null, ContentValues().apply {
                put("recording_id", correction.draft.id)
                put("recorded_at_ms", System.currentTimeMillis())
                put("action", if (correction.action == DictationAction.Discard) "discard" else "insert")
                put("heard", correction.draft.heard)
                put("draft", correction.draft.shown)
                put("inserted", correction.inserted)
                put("edit_base", correction.draft.shown)
                put("audio_file", correction.audio?.file)
                put("audio_sample_rate", correction.audio?.sampleRate)
                put("audio_ms", correction.audio?.durationMillis)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            trim(db)
            pruneAudio(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Drops rows past the corpus limit, and the audio that belongs to them. */
    private fun trim(db: SQLiteDatabase) {
        val stale = audioFiles(db, "id <= (SELECT id FROM feedback ORDER BY id DESC LIMIT 1 OFFSET $FEEDBACK_LIMIT)")
        db.execSQL("DELETE FROM feedback WHERE id <= (SELECT id FROM feedback ORDER BY id DESC LIMIT 1 OFFSET $FEEDBACK_LIMIT)")
        deleteAudio(stale)
    }

    /** Keeps the audio bounded to a retention window; the transcripts stay. */
    private fun pruneAudio(db: SQLiteDatabase) {
        val cutoff = System.currentTimeMillis() - AUDIO_RETENTION_DAYS * MILLIS_PER_DAY
        val stale = audioFiles(db, "audio_file IS NOT NULL AND recorded_at_ms < $cutoff")
        if (stale.isNotEmpty()) {
            db.execSQL("UPDATE feedback SET audio_file = NULL WHERE audio_file IS NOT NULL AND recorded_at_ms < $cutoff")
            deleteAudio(stale)
        }
        val now = System.currentTimeMillis()
        if (now - sweptAt < MILLIS_PER_HOUR) return
        sweptAt = now
        audioDirectory.listFiles()?.forEach { file ->
            if (file.lastModified() < cutoff) file.delete()
        }
    }

    private fun audioFiles(db: SQLiteDatabase, where: String): List<String> {
        val files = mutableListOf<String>()
        db.rawQuery("SELECT audio_file FROM feedback WHERE audio_file IS NOT NULL AND $where", null).use { rows ->
            while (rows.moveToNext()) files += rows.getString(0)
        }
        return files
    }

    private fun deleteAudio(files: List<String>) {
        for (name in files) File(audioDirectory, name).delete()
    }

    fun configState(): StateFlow<DictationConfigState>? = configStore?.observe()

    override suspend fun aliases(): List<DictationAlias> = withContext(Dispatchers.IO) { readAliases() }

    fun readAliases(): List<DictationAlias> = configStore?.current()?.aliases ?: readSqliteAliases()

    private fun readSqliteAliases(): List<DictationAlias> =
        database.readableDatabase.rawQuery("SELECT phrase, replacement FROM aliases ORDER BY phrase", null).use { rows ->
            buildList {
                while (rows.moveToNext()) add(DictationAlias(rows.getString(0), rows.getString(1)))
            }
        }

    suspend fun saveAlias(original: String?, phrase: String, replacement: String): Unit = withContext(Dispatchers.IO) {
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

    suspend fun deleteAlias(phrase: String): Unit = withContext(Dispatchers.IO) {
        if (configStore != null) {
            configStore.deleteAlias(phrase)
            return@withContext
        }
        database.writableDatabase.delete("aliases", "phrase = ?", arrayOf(phrase))
    }

    suspend fun clearCorrections(): Unit = withContext(Dispatchers.IO) {
        database.writableDatabase.delete("feedback", null, null)
        audioDirectory.deleteRecursively()
    }

    /**
     * Writes `manifest.jsonl` plus one WAV per recording into a zip the user picked. The samples are
     * the ones Phonon consumed, so a WAV is 16-bit mono at its own `audio_sample_rate`.
     */
    suspend fun export(uri: Uri): Int = withContext(Dispatchers.IO) {
        val destination = checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) {
            "Could not open the export file."
        }
        val manifest = File.createTempFile("dictation", ".jsonl", context.cacheDir)
        try {
            var exported = 0
            manifest.bufferedWriter(Charsets.UTF_8).use { writer ->
                ZipOutputStream(BufferedOutputStream(destination)).use { zip ->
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
                            writer.write(
                                JSONObject()
                                    .put("schema_version", SCHEMA_VERSION)
                                    .put("recording_id", recording)
                                    .put("recorded_at_ms", rows.getLong(1))
                                    .put("action", rows.getString(2))
                                    .put("heard", rows.getString(3))
                                    .put("draft", rows.getString(4))
                                    .put("inserted", rows.getString(5) ?: JSONObject.NULL)
                                    .put("audio_file", if (audio != null) "$recording.wav" else JSONObject.NULL)
                                    .put("audio_sample_rate", rate ?: JSONObject.NULL)
                                    .put("audio_ms", if (rows.isNull(8)) JSONObject.NULL else rows.getLong(8))
                                    .toString(),
                            )
                            writer.newLine()
                            if (audio != null) zip.putWav("$recording.wav", audio.first, audio.second)
                            exported++
                        }
                    }
                    // The writer stays open while the zip is finished, so flush before reading it back.
                    writer.flush()
                    zip.putNextEntry(ZipEntry("manifest.jsonl"))
                    manifest.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            exported
        } finally {
            manifest.delete()
        }
    }

    /** 16-bit mono PCM with a RIFF header, at the rate the microphone opened. */
    private fun ZipOutputStream.putWav(name: String, pcm: File, sampleRate: Int) {
        val bytes = pcm.length()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt((36 + bytes).toInt()).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(bytes.toInt())
        putNextEntry(ZipEntry(name))
        write(header.array())
        pcm.inputStream().use { it.copyTo(this) }
        closeEntry()
    }
}
