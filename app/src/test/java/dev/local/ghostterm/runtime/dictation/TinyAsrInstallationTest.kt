package dev.local.ghostterm.runtime

import dev.local.ghostterm.io.VerifiedCopy
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TinyAsrInstallationTest {
    @get:Rule val directory = TemporaryFolder()

    private fun asset(
        name: String,
        size: Long = name.length.toLong(),
        receive: (ByteArray) -> ByteArray = { it },
    ): TinyAsrInstallation.Asset {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(name.encodeToByteArray()) }
        val bytes = output.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return TinyAsrInstallation.Asset(name, size, VerifiedCopy(bytes.size.toLong(), hash)) {
            VerifiedCopy.Source.Local { receive(bytes).inputStream() }
        }
    }

    private fun CoroutineScope.installer(
        recognizer: TinyAsrInstallation.Asset = asset("asr"),
        detector: TinyAsrInstallation.Asset = asset("vad"),
    ) = TinyAsrInstallation(directory.root, this, Dispatchers.Unconfined, recognizer, detector)

    private suspend fun TinyAsrInstallation.result() = installation.first { it !is ModelInstallation.Installing }

    @Test fun corruptSecondDownloadNeverPublishesTheFirstFileAndRetryInstallsBoth() = runBlocking {
        var corrupt = true
        val installer = installer(asset("asr") { if (corrupt) ByteArray(it.size) else it })
        installer.install(null)
        assertTrue(installer.result() is ModelInstallation.Failed)
        assertFalse(installer.asr.exists())
        assertFalse(installer.vad.exists())
        installer.dismissFailure()
        assertEquals(ModelInstallation.Absent, installer.installation.value)

        corrupt = false
        installer.install(null)
        assertEquals(ModelInstallation.Installed, installer.result())
        assertEquals("asr", installer.asr.readText())
        assertEquals("vad", installer.vad.readText())
        assertEquals(ModelInstallation.Installed, installer().installation.value)
        assertTrue(installer.vad.delete())
        assertEquals(ModelInstallation.Absent, installer().installation.value)
    }

    @Test fun cancelAfterFirstFileDiscardsThePairAndRejectsConcurrentStart() = runBlocking {
        var attempts = 0
        lateinit var installation: TinyAsrInstallation
        installation = installer(asset("asr") {
            attempts++
            if (attempts == 1) {
                installation.install(null)
                installation.cancelInstall()
            }
            it
        })
        installation.install(null)
        assertEquals(ModelInstallation.Absent, installation.result())
        assertEquals(1, attempts)
        assertTrue(directory.root.listFiles().orEmpty().isEmpty())
        installation.install(null)
        assertEquals(ModelInstallation.Installed, installation.result())
        assertEquals(2, attempts)
    }

    @Test fun verifiedGzipWithUnexpectedDecodedSizeCannotActivate() = runBlocking {
        val installation = installer(detector = asset("vad", size = 2))
        installation.install(null)
        assertTrue(installation.result() is ModelInstallation.Failed)
        assertTrue(directory.root.listFiles().orEmpty().isEmpty())
    }
}
