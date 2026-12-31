package dev.local.ghostterm.runtime

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

class TinyAsrBindingTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun missingModelsReportAnErrorThroughJni() {
        val missing = File(context.cacheDir, "absent-tinyasr-model").path
        try {
            TinyAsrNative.open(missing, missing)
            fail("Loading absent weights must fail")
        } catch (error: IllegalStateException) {
            assertTrue(!error.message.isNullOrBlank())
        }
    }

    // Opt in with -e tinyAsrSpeech true and place a 16 kHz mono PCM16 recording
    // saying "terminal" in cache/tinyasr.pcm. Only this test downloads the pack.
    @Test fun englishSpeechProducesLiveAndFinalText() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("tinyAsrSpeech") == "true")
        val input = ByteBuffer.wrap(File(context.cacheDir, "tinyasr.pcm").readBytes())
            .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val model = TinyAsrModel(TinyAsrInstallation(context, this, Dispatchers.IO), this, Dispatchers.IO)
        model.install()
        val result = withTimeout(120_000) { model.installation.first { it !is ModelInstallation.Installing } }
        assertEquals(ModelInstallation.Installed, result)
        model.setVisible(true)
        val take = model.openStream()
        try {
            var preview = false
            while (input.hasRemaining()) {
                val frame = ShortArray(minOf(input.remaining(), 1600))
                input.get(frame)
                if (!take.push(frame, 16_000).isNullOrBlank()) preview = true
            }
            assertTrue("Expected a live preview", preview)
            assertTrue(take.finish().contains("terminal", ignoreCase = true))
        } finally {
            take.close()
            model.setVisible(false)
        }
    }
}
