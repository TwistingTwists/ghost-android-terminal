package dev.local.ghostterm.runtime

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReduxTest {
    // Optional fixtures in the test app's cache. Never fetch weights on a normal test run.
    @Test fun transcribesSpeechOffline() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audio = File(context.cacheDir, "redux-test.pcm")
        val file = File(context.cacheDir, "cohere-nano-redux.bin")
        assumeTrue(Native.supportsPhononDotprod() && audio.isFile && file.isFile)
        val job = Job()
        val model = ReduxModel(context, CoroutineScope(job + Dispatchers.IO), Dispatchers.IO)
        try {
            if (model.installation.value != ModelInstallation.Installed) {
                model.install(Uri.fromFile(audio))
                val rejected = withTimeout(5000) {
                    model.installation.first { it !is ModelInstallation.Installing }
                }
                assertTrue(rejected is ModelInstallation.Failed)
                model.dismissFailure()
                model.install(Uri.fromFile(file))
                val result = withTimeout(60_000) {
                    model.installation.first { it !is ModelInstallation.Installing }
                }
                assertEquals(ModelInstallation.Installed, result)
            }
            model.setVisible(true)
            model.preload()
            assertEquals("", model.transcribe(ShortArray(16_000), 16_000))
            val samples = ByteBuffer.wrap(audio.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val text = model.transcribe(ShortArray(samples.remaining()).also { samples.get(it) }, 16_000)
            assertTrue(text, text.contains("open the terminal", ignoreCase = true))
        } finally {
            model.setVisible(false)
            job.cancel()
        }
    }
}
