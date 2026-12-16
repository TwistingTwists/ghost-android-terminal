package dev.local.ghostterm.io

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VerifiedCopyTest {
    @get:Rule val directory = TemporaryFolder()

    private val bytes = "abc".encodeToByteArray()
    private val pin = VerifiedCopy(3L, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")

    @Test fun rejectsWrongLengthOrDigestAndCanRetryInPlace() = runBlocking {
        val target = File(directory.root, "weights")
        for (invalid in listOf("ab", "abcd", "abd")) {
            val failure = runCatching {
                pin.stage(VerifiedCopy.Source.Local { invalid.byteInputStream() }, target)
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertFalse(target.exists())
        }
        pin.stage(VerifiedCopy.Source.Local { bytes.inputStream() }, target)
        assertArrayEquals(bytes, target.readBytes())
        val rejected = runCatching {
            pin.stage(VerifiedCopy.Source.Local { error("Must not open") }, target)
        }
        assertTrue(rejected.isFailure)
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun failedOpenLeavesNoPartialFile() = runBlocking {
        val target = File(directory.root, "weights")
        val failure = runCatching {
            pin.stage(VerifiedCopy.Source.Local { throw IOException("Unavailable") }, target)
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertFalse(target.exists())
    }

    @Test fun cancellationAtFinalProgressClosesInputAndDiscardsStagedBytes() = runBlocking {
        val target = File(directory.root, "weights")
        val content = ByteArray(1024 * 1024)
        val digest = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
        val copy = VerifiedCopy(content.size.toLong(), digest)
        var closed = false
        val source = VerifiedCopy.Source.Local {
            object : ByteArrayInputStream(content) {
                override fun close() { closed = true }
            }
        }
        val progress = mutableListOf<Long>()
        val job = launch {
            copy.stage(source, target) {
                progress += it
                cancel()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(closed)
        assertEquals(listOf(copy.bytes), progress)
        assertFalse(target.exists())
    }
}
