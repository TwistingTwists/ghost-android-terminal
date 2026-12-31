package dev.local.ghostterm.runtime

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class MiskalBindingTest {
    @Test fun bundledEnglishLanguageModelDecodesAndMissingLanguageModelFails() = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val wav = instrumentation.context.assets.open("miskal.wav").use { it.readBytes() }
        val input = ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val pcm = ShortArray(input.remaining())
        input.get(pcm)
        BundledMiskal(context).open().use { session ->
            val start = SystemClock.elapsedRealtime()
            val text = session.transcribe(pcm, 16_000).trim()
            Log.i("MiskalBindingTest", "Decoded ${pcm.size} samples in ${SystemClock.elapsedRealtime() - start} ms")
            assertEquals("list all files in the home directory", text)
        }

        val directory = File(context.noBackupFilesDir, "miskal-en-lm")
        val options = JSONObject().put("preset", "en").put("lm", File(directory, "missing.tlm").absolutePath)
        try {
            val handle = MiskalNative.open(
                File(directory, "miskal-en.fry").absolutePath,
                File(directory, "spm-en-1024-v1.model").absolutePath,
                options.toString(),
            )
            MiskalNative.close(handle)
            throw AssertionError("Miskal EN-LM must reject a missing language model.")
        } catch (_: IllegalStateException) {
            // The acoustic-only decoder must never substitute for EN-LM.
        }
    }
}
