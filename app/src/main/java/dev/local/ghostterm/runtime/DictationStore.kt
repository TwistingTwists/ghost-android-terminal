package dev.local.ghostterm.runtime

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import dev.local.ghostterm.core.dictation.Corrections
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.DictationCorrection
import dev.local.ghostterm.core.dictation.dictationSingleLine
import dev.local.ghostterm.core.dictation.spokenPhrase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class DictationStore(private val context: Context) : Corrections {
    private val database = object : SQLiteOpenHelper(context, "dictation.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            createFeedbackTable(db)
            db.execSQL("CREATE TABLE aliases (phrase TEXT PRIMARY KEY NOT NULL, replacement TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            check(oldVersion == 1 && newVersion == 2) { "Unsupported dictation database upgrade." }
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
                put("action", "insert")
                put("heard", correction.draft.heard)
                put("draft", correction.draft.shown)
                put("inserted", correction.inserted)
                put("edit_base", correction.draft.shown)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.execSQL(
                """
                DELETE FROM feedback WHERE action = 'insert' AND id <= (
                    SELECT id FROM feedback WHERE action = 'insert' ORDER BY id DESC LIMIT 1 OFFSET 500
                )
                """.trimIndent(),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override suspend fun aliases(): List<DictationAlias> = withContext(Dispatchers.IO) {
        database.readableDatabase.rawQuery("SELECT phrase, replacement FROM aliases ORDER BY phrase", null).use { rows ->
            buildList {
                while (rows.moveToNext()) add(DictationAlias(rows.getString(0), rows.getString(1)))
            }
        }
    }

    suspend fun saveAlias(original: String?, phrase: String, replacement: String): Unit = withContext(Dispatchers.IO) {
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
        database.writableDatabase.delete("aliases", "phrase = ?", arrayOf(phrase))
    }

    suspend fun clearCorrections(): Unit = withContext(Dispatchers.IO) {
        database.writableDatabase.delete("feedback", null, null)
    }

    suspend fun export(uri: Uri): Int = withContext(Dispatchers.IO) {
        val output = checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) {
            "Could not open the export file."
        }
        output.bufferedWriter(Charsets.UTF_8).use { writer ->
            database.readableDatabase.rawQuery(
                """
                SELECT recording_id, recorded_at_ms, heard, draft, inserted
                FROM feedback WHERE action = 'insert' ORDER BY id
                """.trimIndent(),
                null,
            ).use { rows ->
                var exported = 0
                while (rows.moveToNext()) {
                    val line = JSONObject()
                        .put("schema_version", 1)
                        .put("recording_id", rows.getString(0))
                        .put("recorded_at_ms", rows.getLong(1))
                        .put("heard", rows.getString(2))
                        .put("draft", rows.getString(3))
                        .put("inserted", rows.getString(4))
                        .toString()
                    writer.write(line)
                    writer.newLine()
                    exported++
                }
                exported
            }
        }
    }
}
