package dev.local.ghostterm.io

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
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

    private class Response(
        private val status: Int,
        private val body: String,
        private val range: String? = null,
    ) : HttpURLConnection(URL("https://example.test/model")) {
        var closed = false
        override fun connect() = Unit
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getHeaderField(name: String?) = if (name == "Content-Range") range else null
        override fun getInputStream() = body.byteInputStream()
    }

    private fun download(response: Response, partial: File) =
        VerifiedCopy.Source.Https(response.url.toString(), partial) { response }

    @Test fun interruptedDownloadResumesAndVerifiesTheWholeFile() = runBlocking {
        val target = File(directory.root, "weights")
        val partial = File(directory.root, "weights.part")
        val interrupted = Response(200, "ab")
        assertTrue(runCatching { pin.stage(download(interrupted, partial), target) }.isFailure)
        assertTrue(interrupted.closed)
        assertFalse(target.exists())
        assertEquals("ab", partial.readText())

        val resumed = Response(206, "c", "bytes 2-2/3")
        val progress = mutableListOf<Long>()
        pin.stage(download(resumed, partial), target) { progress += it }
        assertEquals("bytes=2-", resumed.getRequestProperty("Range"))
        assertTrue(resumed.closed)
        assertEquals(listOf(2L, 3L), progress)
        assertFalse(partial.exists())
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun wholeResponseReplacesSavedPrefixWhenRangeIsUnsupported() = runBlocking {
        val target = File(directory.root, "weights")
        val partial = File(directory.root, "weights.part").apply { writeText("xy") }
        pin.stage(download(Response(200, "abc"), partial), target)
        assertFalse(partial.exists())
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun corruptPrefixOrInvalidRangeCannotActivateAndNextAttemptStartsFresh() = runBlocking {
        val target = File(directory.root, "weights")
        val partial = File(directory.root, "weights.part")
        for (range in listOf("bytes 2-2/3", "bytes 1-2/3")) {
            partial.writeText("xy")
            val response = Response(206, "c", range)
            assertTrue(runCatching { pin.stage(download(response, partial), target) }.isFailure)
            assertTrue(response.closed)
            assertFalse(partial.exists())
            assertFalse(target.exists())
        }
        pin.stage(download(Response(200, "abc"), partial), target)
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun resumedDownloadExceedingExpectedSizeDeletesPartial() = runBlocking {
        val target = File(directory.root, "weights")
        val partial = File(directory.root, "weights.part").apply { writeText("ab") }
        val response = Response(206, "cd", "bytes 2-2/3")
        val failure = runCatching { pin.stage(download(response, partial), target) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(response.closed)
        assertFalse(partial.exists())
        assertFalse(target.exists())
    }
}
