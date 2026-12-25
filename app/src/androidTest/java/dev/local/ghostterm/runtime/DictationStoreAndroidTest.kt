package dev.local.ghostterm.runtime

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.local.ghostterm.core.dictation.AudioCapture
import dev.local.ghostterm.core.dictation.DictationCorrection
import dev.local.ghostterm.core.dictation.DictationDraft
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DictationStoreAndroidTest {
    @Test
    fun upgradesVersionThreeDatabaseAddsIndexTrimsPrunesClearsAndExports() = runBlocking {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val root = File(baseContext.cacheDir, "dictation-store-test-${UUID.randomUUID()}").apply { mkdirs() }
        val dbDir = File(root, "db").apply { mkdirs() }
        val audioDir = File(root, "audio").apply { mkdirs() }
        val context = object : ContextWrapper(baseContext) {
            override fun getDatabasePath(name: String): File = File(dbDir, name)
        }
        val fixedNow = 1_750_000_000_000L
        try {
            val dbFile = context.getDatabasePath("dictation.db")
            // Seed a legacy v3 database without the partial index and with stale + near-limit rows.
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { legacy ->
                legacy.execSQL(dictationFeedbackTableSql())
                legacy.execSQL("CREATE TABLE aliases (phrase TEXT PRIMARY KEY NOT NULL, replacement TEXT NOT NULL)")
                legacy.version = 3
                val oldTs = fixedNow - 200L * 86_400_000L
                val recentTs = fixedNow - 60_000L
                File(audioDir, "stale.pcm").writeBytes(ByteArray(320))
                File(audioDir, "oldest.pcm").writeBytes(ByteArray(320))
                legacy.beginTransaction()
                try {
                    legacy.execSQL(
                        "INSERT INTO feedback (recording_id, recorded_at_ms, action, heard, draft, inserted, edit_base, audio_file, audio_sample_rate, audio_ms) " +
                            "VALUES ('oldest', ?, 'insert', 'h', 'd', 'i', 'd', 'oldest.pcm', 16000, 10)",
                        arrayOf<Any>(recentTs),
                    )
                    legacy.execSQL(
                        "INSERT INTO feedback (recording_id, recorded_at_ms, action, heard, draft, inserted, edit_base, audio_file, audio_sample_rate, audio_ms) " +
                            "VALUES ('stale', ?, 'insert', 'h', 'd', 'i', 'd', 'stale.pcm', 16000, 10)",
                        arrayOf<Any>(oldTs),
                    )
                    val stmt = legacy.compileStatement(
                        "INSERT INTO feedback (recording_id, recorded_at_ms, action, heard, draft, inserted, edit_base) VALUES (?, ?, 'insert', 'h', 'd', 'i', 'd')",
                    )
                    for (i in 3..DICTATION_FEEDBACK_LIMIT) {
                        stmt.bindString(1, "seed-$i")
                        stmt.bindLong(2, recentTs)
                        stmt.executeInsert()
                    }
                    legacy.setTransactionSuccessful()
                } finally {
                    legacy.endTransaction()
                }
            }

            val store = DictationStore(context, audioDir, configStore = null, io = Dispatchers.IO) { fixedNow }
            val freshAudio = File(audioDir, "fresh.pcm").apply { writeBytes(ByteArray(640) { it.toByte() }) }
            val correction = DictationCorrection(
                draft = DictationDraft("heard", "shown", id = "fresh"),
                inserted = "shown",
                audio = AudioCapture("fresh.pcm", 16_000, 20L),
            )
            store.saveCorrection(correction)
            // Duplicate (recording_id, action) must be ignored without drifting count or trimming extra rows.
            store.saveCorrection(correction)

            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                assertEquals(DICTATION_DB_VERSION, db.version)
                val hasIndex = db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = 'idx_feedback_audio_recorded'",
                    null,
                ).use { it.moveToFirst() }
                assertTrue("Expected partial index after v3 -> v4 upgrade", hasIndex)

                val totalRows = db.rawQuery("SELECT COUNT(*) FROM feedback", null).use {
                    it.moveToFirst()
                    it.getInt(0)
                }
                assertEquals(DICTATION_FEEDBACK_LIMIT, totalRows)

                val oldestExists = db.rawQuery("SELECT 1 FROM feedback WHERE recording_id = 'oldest'", null).use {
                    it.moveToFirst()
                }
                assertFalse("Oldest row should have been trimmed", oldestExists)
                assertFalse("Trimmed audio file should be deleted", File(audioDir, "oldest.pcm").exists())

                val staleAudioNull = db.rawQuery(
                    "SELECT audio_file IS NULL FROM feedback WHERE recording_id = 'stale'",
                    null,
                ).use {
                    it.moveToFirst()
                    it.getInt(0) == 1
                }
                assertTrue("Stale audio column should be cleared", staleAudioNull)
                assertFalse("Stale audio file should be deleted", File(audioDir, "stale.pcm").exists())
                assertTrue("Fresh audio file should remain", freshAudio.exists())
            }

            // Clear resets count and removes rows/audio; subsequent save persists cleanly and exports.
            store.clearCorrections()
            val afterClearAudio = File(audioDir, "export.pcm").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(1_600) { (it * 13).toByte() })
            }
            store.saveCorrection(
                DictationCorrection(
                    draft = DictationDraft("export heard", "export shown", id = "export-1"),
                    inserted = "export shown",
                    audio = AudioCapture(afterClearAudio.name, 16_000, 50L),
                ),
            )

            val zipOut = File(root, "out.zip")
            val exported = store.export(Uri.fromFile(zipOut))
            assertEquals(1, exported)
            ZipFile(zipOut).use { zf ->
                val wav = requireNotNull(zf.getEntry("export-1.wav"))
                assertEquals(ZipEntry.STORED, wav.method)
                assertEquals(44L + 1_600L, wav.size)
                assertEquals(wav.size, wav.compressedSize)

                val manifest = requireNotNull(zf.getEntry("manifest.jsonl"))
                assertEquals(ZipEntry.DEFLATED, manifest.method)
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
