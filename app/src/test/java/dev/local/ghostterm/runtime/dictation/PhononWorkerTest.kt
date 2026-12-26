package dev.local.ghostterm.runtime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhononWorkerTest {
    private val pcm = ShortArray(320).apply { this[0] = -2 }

    @Test
    fun reusesWorkerFramesPcmAndTreatsSilenceAsSuccess() = runBlocking {
        val process = FakeProcess(byteArrayOf(2, 0, 0, 0, -61, -87, 0, 0, 0, 0).inputStream())
        var starts = 0
        val worker = PhononWorker { starts++; process }
        assertTrue(worker.preload())
        assertEquals("é", worker.transcribe(pcm, 16_000, true))
        assertEquals("", worker.transcribe(pcm, 16_000, false))
        assertEquals(1, starts)
        val wire = process.requests.toByteArray()
        assertEquals(1290, wire.size)
        assertArrayEquals(byteArrayOf(64, 1, 0, 0, 1, -2, -1), wire.copyOf(7))
        assertEquals(0, wire[645 + 4].toInt())
        assertFalse(process.dead)
        worker.close()
        assertTrue(process.dead)
    }

    @Test
    fun malformedLengthEofAndInvalidUtf8RetireWorkerUntilReset() = runBlocking {
        for (bad in listOf(
            byteArrayOf(1, 0, 1, 0),
            byteArrayOf(-1, -1, -1, -1),
            byteArrayOf(2, 0, 0, 0, 1),
            byteArrayOf(1, 0, 0, 0, -1),
            byteArrayOf(),
        )) {
            val failed = FakeProcess(bad.inputStream())
            var starts = 0
            val worker = PhononWorker {
                if (++starts == 1) failed else FakeProcess(ByteArray(4).inputStream())
            }
            assertNull(worker.transcribe(pcm, 16_000, true))
            assertTrue(failed.dead)
            assertNull(worker.transcribe(pcm, 16_000, true))
            assertEquals(1, starts)
            worker.close()
            assertEquals("", worker.transcribe(pcm, 16_000, true))
            worker.close()
        }
    }

    @Test
    fun unsupportedAudioDoesNotStartWorkerAndLaunchFailureFallsBackOnce() = runBlocking {
        var starts = 0
        val worker = PhononWorker {
            starts++
            throw IOException("missing executable")
        }
        assertNull(worker.transcribe(pcm, 48_000, true))
        assertNull(worker.transcribe(ShortArray(319), 16_000, true))
        assertNull(worker.transcribe(ShortArray(96_001), 16_000, true))
        assertEquals(0, starts)
        assertNull(worker.transcribe(pcm, 16_000, true))
        assertFalse(worker.preload())
        assertEquals(1, starts)
    }

    @Test
    fun timeoutRetiresProcessAndRequestsFallback() = runBlocking {
        val process = FakeProcess(ByteArray(4).inputStream())
        val worker = PhononWorker(timeoutMillis = 0) { process }
        assertNull(worker.transcribe(pcm, 16_000, true))
        assertTrue(process.dead)
        assertFalse(worker.preload())
    }

    @Test(timeout = 5000)
    fun cancellingBlockedReadDiscardsLateReplyAndAllowsNextTake() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        val blocked = FakeProcess(object : InputStream() {
            override fun read(): Int {
                entered.complete(Unit)
                released.await()
                return 0
            }
        }) { released.countDown() }
        val next = FakeProcess(byteArrayOf(1, 0, 0, 0, 97).inputStream())
        val worker = PhononWorker { if (blocked.dead) next else blocked }
        val request = launch(Dispatchers.IO) {
            worker.transcribe(pcm, 16_000, true)
            error("Cancelled exchange returned a reply")
        }
        entered.await()
        request.cancelAndJoin()
        assertTrue(blocked.dead)
        assertEquals("a", worker.transcribe(pcm, 16_000, true))
        assertFalse(next.dead)
        worker.close()
    }

    private class FakeProcess(
        private val replies: InputStream,
        private val onDestroy: () -> Unit = {},
    ) : Process() {
        val requests = ByteArrayOutputStream()
        @Volatile var dead = false

        override fun getOutputStream() = requests
        override fun getInputStream() = replies
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() {
            dead = true
            onDestroy()
        }
    }
}
