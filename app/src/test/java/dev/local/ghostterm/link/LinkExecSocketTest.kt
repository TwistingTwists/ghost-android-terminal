package dev.local.ghostterm.link

import dev.local.ghostterm.core.config.DevicesConfig
import dev.local.ghostterm.link.model.Host
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkExecSocketTest {
    private val hosts = listOf(
        Host("aaaa1111bbbb2222", "MacBook", "ticket-1"),
        Host("cccc3333dddd4444", "Devbox", "ticket-2"),
    )

    private class MockPeekSocket(
        private val bytes: ByteArray,
        private val maxStep: Int = Int.MAX_VALUE,
    ) {
        var pos = 0
        var peekCalls = 0
        var readCalls = 0

        fun peek(dst: ByteArray, len: Int): Int {
            peekCalls++
            val available = bytes.size - pos
            if (available <= 0) return 0
            val n = minOf(len, available, maxStep)
            System.arraycopy(bytes, pos, dst, 0, n)
            return n
        }

        fun read(dst: ByteArray, off: Int, len: Int): Int {
            readCalls++
            val available = bytes.size - pos
            if (available <= 0) return -1
            val n = minOf(len, available, maxStep)
            System.arraycopy(bytes, pos, dst, off, n)
            pos += n
            return n
        }

        fun remaining(): ByteArray = bytes.copyOfRange(pos, bytes.size)
    }

    @Test
    fun resolvesByCaseInsensitiveLabelOrIdPrefix() {
        assertEquals("MacBook", resolveHost(hosts, "macbook").label)
        assertEquals("Devbox", resolveHost(hosts, "cccc3333").label)
    }

    @Test
    fun resolvesByLocalDeviceNameOverrideAndFallsBackWhenCleared() {
        val overridden = DevicesConfig(mapOf("aaaa1111bbbb2222" to "Studio Mac"))
        val projected = hosts.map { it.withLocalNames(overridden) }
        assertEquals("aaaa1111bbbb2222", resolveHost(projected, "studio mac").id)
        assertThrows(IllegalArgumentException::class.java) { resolveHost(projected, "MacBook") }

        val cleared = projected.map { it.withLocalNames(DevicesConfig()) }
        assertEquals("MacBook", resolveHost(cleared, "macbook").label)
    }

    @Test
    fun rejectsUnknownOrAmbiguousHost() {
        assertThrows(IllegalArgumentException::class.java) { resolveHost(hosts, "missing") }
        val dupes = listOf(
            Host("1111aaaa", "dev", "t1"),
            Host("1111bbbb", "dev", "t2"),
        )
        assertThrows(IllegalArgumentException::class.java) { resolveHost(dupes, "dev") }
        assertThrows(IllegalArgumentException::class.java) { resolveHost(dupes, "1111") }
    }

    @Test
    fun peekAheadReadsSmallAndLargeHandshakesWithMinimalSyscalls() {
        val smallJson = """{"host":"devbox","cmd":"uname -a"}"""
        val smallSock = MockPeekSocket("$smallJson\n".toByteArray(Charsets.UTF_8))
        assertEquals(smallJson, readHandshakeLine(smallSock::peek, smallSock::read))
        assertEquals(1, smallSock.peekCalls)
        assertEquals(1, smallSock.readCalls)
        assertEquals(0, smallSock.remaining().size)

        val largeJson = """{"host":"devbox","cmd":"${"x".repeat(20 * 1024)}"}"""
        val largeSock = MockPeekSocket("$largeJson\n".toByteArray(Charsets.UTF_8))
        assertEquals(largeJson, readHandshakeLine(largeSock::peek, largeSock::read))
        assertEquals(3, largeSock.peekCalls)
        assertEquals(3, largeSock.readCalls)
        assertEquals(0, largeSock.remaining().size)
    }

    @Test
    fun peekAheadNeverConsumesPipelinedBytesPastNewline() {
        val handshake = """{"host":"devbox","cmd":"cat"}"""
        // Binary stdin frames pipelined immediately after '\n', including embedded '\n' bytes.
        val pipelined = byteArrayOf(0, 0, 0, 12, 10, 1, 2, 3, '\n'.code.toByte(), 4, 5, 6, 0x7f)
        val combined = "$handshake\n".toByteArray(Charsets.UTF_8) + pipelined
        val sock = MockPeekSocket(combined)

        val line = readHandshakeLine(sock::peek, sock::read)

        assertEquals(handshake, line)
        assertArrayEquals(pipelined, sock.remaining())
    }

    @Test
    fun peekAheadHandlesFragmentedReadsAndPreservesPipelinedBytes() {
        val handshake = """{"host":"devbox","cmd":"${"é".repeat(500)}"}"""
        val pipelined = "pipelined-frame-1\npipelined-frame-2\n".toByteArray(Charsets.UTF_8)
        val combined = "$handshake\n".toByteArray(Charsets.UTF_8) + pipelined
        val sock = MockPeekSocket(combined, maxStep = 17)

        val line = readHandshakeLine(sock::peek, sock::read)

        assertEquals(handshake, line)
        assertArrayEquals(pipelined, sock.remaining())
    }

    @Test
    fun peekAheadEnforcesExactBoundaryOversizedAndEof() {
        // Empty line
        val empty = MockPeekSocket("\nTAIL".toByteArray())
        assertEquals("", readHandshakeLine(empty::peek, empty::read))
        assertArrayEquals("TAIL".toByteArray(), empty.remaining())

        // Exact maxBytes - 1 payload + '\n' succeeds and preserves tail
        val max = 64
        val exactPayload = "a".repeat(max - 1)
        val exact = MockPeekSocket("$exactPayload\nREST".toByteArray())
        assertEquals(exactPayload, readHandshakeLine(exact::peek, exact::read, maxBytes = max, chunkSize = 16))
        assertArrayEquals("REST".toByteArray(), exact.remaining())

        // Oversized (maxBytes bytes before '\n') fails
        val over = MockPeekSocket("${"b".repeat(max)}\n".toByteArray())
        assertThrows(IllegalArgumentException::class.java) {
            readHandshakeLine(over::peek, over::read, maxBytes = max, chunkSize = 16)
        }

        // Immediate EOF fails
        val eof0 = MockPeekSocket(ByteArray(0))
        assertThrows(IllegalArgumentException::class.java) {
            readHandshakeLine(eof0::peek, eof0::read, maxBytes = max, chunkSize = 16)
        }

        // Mid-line EOF without newline fails
        val eofMid = MockPeekSocket("""{"host":"dev"}""".toByteArray())
        assertThrows(IllegalArgumentException::class.java) {
            readHandshakeLine(eofMid::peek, eofMid::read, maxBytes = max, chunkSize = 16)
        }
    }

    @Test
    fun lifecycleSupportsStartAsyncAwaitReadyStopAndRestart() = runBlocking {
        val opened = AtomicInteger(0)
        val closed = AtomicInteger(0)
        val lifecycle = ExecSocketLifecycle(
            open = { "handle-${opened.incrementAndGet()}" },
            close = { closed.incrementAndGet() },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // Stopped -> awaitReady returns false immediately
            assertFalse(lifecycle.awaitReady())
            assertFalse(lifecycle.awaitReadyBlocking(100))

            // First async start
            val job1 = lifecycle.startAsync(scope, Dispatchers.IO)
            assertTrue(lifecycle.awaitReady())
            assertTrue(lifecycle.awaitReadyBlocking(100))
            job1.join()
            assertEquals(1, opened.get())
            assertEquals(0, closed.get())

            // Stop closes handle and resets state
            lifecycle.stop()
            assertEquals(1, closed.get())
            assertFalse(lifecycle.awaitReady())

            // Direct synchronous start after stop works
            assertTrue(lifecycle.start())
            assertTrue(lifecycle.awaitReady())
            assertEquals(2, opened.get())

            // Stop again, then restart via startAsync gets a fresh CompletableDeferred
            lifecycle.stop()
            assertEquals(2, closed.get())
            val job2 = lifecycle.startAsync(scope, Dispatchers.IO)
            assertTrue(lifecycle.awaitReady())
            job2.join()
            assertEquals(3, opened.get())
        } finally {
            lifecycle.stop()
            scope.cancel()
        }
        assertEquals(3, closed.get())
    }

    @Test
    fun lifecycleCancellationBeforeStartNeverHangsAwaitReady() = runBlocking {
        val opened = AtomicInteger(0)
        val lifecycle = ExecSocketLifecycle(
            open = { "handle-${opened.incrementAndGet()}" },
            close = {},
        )
        // Cancelled scope prevents the coroutine body from running at all.
        val cancelledScope = CoroutineScope(Job().apply { cancel() })
        lifecycle.startAsync(cancelledScope, Dispatchers.IO)
        assertFalse(lifecycle.awaitReady())
        assertFalse(lifecycle.awaitReadyBlocking(100))
        assertEquals(0, opened.get())

        // Subsequent restart on a live scope succeeds cleanly.
        val liveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            lifecycle.startAsync(liveScope, Dispatchers.IO)
            assertTrue(lifecycle.awaitReady())
            assertEquals(1, opened.get())
        } finally {
            lifecycle.stop()
            liveScope.cancel()
        }
    }

    @Test
    fun lifecycleStopDuringInFlightOpenClosesOrphanedHandleAndUnblocksAwaiters() = runBlocking {
        val openEntered = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        val closedHandles = mutableListOf<String>()
        val lifecycle = ExecSocketLifecycle(
            open = {
                openEntered.countDown()
                assertTrue(releaseOpen.await(5, TimeUnit.SECONDS))
                "orphan-handle"
            },
            close = { synchronized(closedHandles) { closedHandles.add(it) } },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val job = lifecycle.startAsync(scope, Dispatchers.IO)
            assertTrue(openEntered.await(5, TimeUnit.SECONDS))

            lifecycle.stop()
            assertFalse(lifecycle.awaitReady())

            releaseOpen.countDown()
            job.join()
            synchronized(closedHandles) {
                assertEquals(listOf("orphan-handle"), closedHandles)
            }
        } finally {
            scope.cancel()
        }
    }
}
