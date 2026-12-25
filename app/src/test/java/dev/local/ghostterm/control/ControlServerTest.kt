package dev.local.ghostterm.control

import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Distros
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.Mission
import dev.local.ghostterm.core.Readiness
import dev.local.ghostterm.core.Resync
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.SessionSelection
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.TerminalSession
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlServerTest {
    private fun stubConfigStore(): ConfigStore {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, ConfigStore::class.java) as ConfigStore
    }

    private fun fakeDistros(): Distros = object : Distros {
        override val states: StateFlow<Map<Environment, DistroState>> = MutableStateFlow(emptyMap())
        override suspend fun ready(environment: Environment, rerunSetup: Boolean) = DistroState.Ready
        override fun cancel(environment: Environment) = Unit
    }

    private fun fakeSessions(onResync: () -> Resync = { Resync(ready = Readiness.Idle) }): Sessions {
        val session = object : TerminalSession {
            override val frame = MutableStateFlow(Frame(emptyList(), 0, null))
            override val frames = 0L
            override val selection: SessionSelection get() = error("unused")
            override fun send(bytes: ByteArray) = Unit
            override fun key(key: TerminalKey, modifiers: KeyModifiers) = Unit
            override fun paste(text: String) = true
            override fun resize(grid: Grid) = Unit
            override fun scroll(lines: Int) = Unit
            override fun scrollAt(lines: Int, x: Float, y: Float) = Unit
            override fun tap(x: Float, y: Float, modifiers: KeyModifiers) = false
            override fun resync(): Resync = onResync()
        }
        return object : Sessions {
            override val list: StateFlow<List<SessionInfo>> = MutableStateFlow(emptyList())
            override fun open(
                environment: Environment,
                mission: Mission,
                title: String?,
                grid: Grid,
                command: SessionCommand?,
            ) = SessionId("s1")
            override fun attach(id: SessionId): TerminalSession = session
            override fun rename(id: SessionId, title: String) = Unit
            override fun close(id: SessionId) = Unit
        }
    }

    private fun roundTrip(port: Int, payload: JSONObject): JSONObject =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val line = BufferedReader(InputStreamReader(socket.getInputStream())).readLine()
            JSONObject(checkNotNull(line) { "Unexpected EOF" })
        }

    @Test
    fun concurrentPingDoesNotBlockBehindSlowResync() {
        val resyncEntered = CountDownLatch(1)
        val resyncRelease = CountDownLatch(1)
        val server = ControlServer(
            sessions = fakeSessions {
                resyncEntered.countDown()
                check(resyncRelease.await(5, TimeUnit.SECONDS))
                Resync(ready = Readiness.Idle)
            },
            distros = fakeDistros(),
            config = stubConfigStore(),
            installArchive = {},
            port = 0,
            aliases = { emptyList() },
        )
        server.enable()
        try {
            val port = checkNotNull(server.listeningPort)
            val token = checkNotNull(server.token.value)
            val slowDone = CountDownLatch(1)
            val slowWorker = Thread {
                val res = roundTrip(port, JSONObject().put("token", token).put("method", "session.resync").put("id", "s1"))
                assertTrue(res.getBoolean("ok"))
                slowDone.countDown()
            }.apply { start() }

            assertTrue(resyncEntered.await(5, TimeUnit.SECONDS))

            // 5 concurrent pings must all complete WHILE session.resync is still blocked.
            val pingPool = Executors.newFixedThreadPool(5)
            val pingsDone = CountDownLatch(5)
            val pingOk = AtomicInteger(0)
            try {
                repeat(5) {
                    pingPool.execute {
                        val res = roundTrip(port, JSONObject().put("token", token).put("method", "ping"))
                        if (res.getBoolean("ok") && res.getJSONObject("result").getInt("version") == 1) {
                            pingOk.incrementAndGet()
                        }
                        pingsDone.countDown()
                    }
                }
                assertTrue("Pings must not block behind resync", pingsDone.await(5, TimeUnit.SECONDS))
                assertEquals(5, pingOk.get())
                assertEquals("Resync must still be waiting", 1L, slowDone.count)
            } finally {
                pingPool.shutdownNow()
            }

            resyncRelease.countDown()
            assertTrue(slowDone.await(5, TimeUnit.SECONDS))
            slowWorker.join(5_000)
        } finally {
            resyncRelease.countDown()
            server.disable()
        }
    }

    @Test
    fun disableMidRequestRevokesAllInFlightClientsImmediately() {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(2)
        val server = ControlServer(
            sessions = fakeSessions {
                entered.countDown()
                try {
                    check(release.await(5, TimeUnit.SECONDS))
                    Resync(ready = Readiness.Idle)
                } finally {
                    finished.countDown()
                }
            },
            distros = fakeDistros(),
            config = stubConfigStore(),
            installArchive = {},
            port = 0,
            aliases = { emptyList() },
        )
        server.enable()
        try {
            val port = checkNotNull(server.listeningPort)
            val token = checkNotNull(server.token.value)
            val req = (JSONObject().put("token", token).put("method", "session.resync").put("id", "s1").toString() + "\n")
                .toByteArray(Charsets.UTF_8)
            val sockets = List(2) {
                Socket("127.0.0.1", port).also { s ->
                    s.soTimeout = 5_000
                    s.getOutputStream().write(req)
                    s.getOutputStream().flush()
                }
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                server.disable()
                assertNull(server.token.value)
                assertEquals("Disable must return while resyncs are still blocked", 2L, finished.count)
                release.countDown()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                sockets.forEach { s ->
                    val byte = try {
                        s.getInputStream().read()
                    } catch (_: SocketException) {
                        -1
                    }
                    assertEquals("Revoked client must receive no snapshot", -1, byte)
                }
            } finally {
                sockets.forEach { runCatching { it.close() } }
            }
        } finally {
            release.countDown()
            server.disable()
        }
    }

    @Test
    fun workerPoolSaturationCleanlyRejectsExcessClientsAndRecovers() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = ControlServer(
            sessions = fakeSessions {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                Resync(ready = Readiness.Idle)
            },
            distros = fakeDistros(),
            config = stubConfigStore(),
            installArchive = {},
            port = 0,
            maxWorkers = 1,
            maxQueued = 1,
            aliases = { emptyList() },
        )
        server.enable()
        try {
            val port = checkNotNull(server.listeningPort)
            val token = checkNotNull(server.token.value)
            val slowResync = JSONObject().put("token", token).put("method", "session.resync").put("id", "s1")
            val ping = JSONObject().put("token", token).put("method", "ping")

            val firstDone = CountDownLatch(1)
            val t1 = Thread {
                assertTrue(roundTrip(port, slowResync).getBoolean("ok"))
                firstDone.countDown()
            }.apply { start() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            // Occupy the single queue slot with a second request, then fire a burst so at least one
            // hits the bounded rejection path cleanly.
            val queuedDone = CountDownLatch(1)
            val t2 = Thread {
                assertTrue(roundTrip(port, ping).getBoolean("ok"))
                queuedDone.countDown()
            }.apply { start() }

            val rejected = AtomicInteger(0)
            val rejectedLatch = CountDownLatch(1)
            val extra = List(6) {
                Thread {
                    val reply = roundTrip(port, ping)
                    if (!reply.getBoolean("ok") && reply.optString("error") == "Control server busy.") {
                        rejected.incrementAndGet()
                        rejectedLatch.countDown()
                    }
                }.apply { start() }
            }
            assertTrue("Expected at least one clean busy rejection under saturation", rejectedLatch.await(5, TimeUnit.SECONDS))
            assertTrue(rejected.get() > 0)

            release.countDown()
            assertTrue(firstDone.await(5, TimeUnit.SECONDS))
            assertTrue(queuedDone.await(5, TimeUnit.SECONDS))
            t1.join(5_000)
            t2.join(5_000)
            extra.forEach { it.join(5_000) }

            // Server must remain healthy after saturation clears.
            val after = roundTrip(port, ping)
            assertTrue(after.getBoolean("ok"))
        } finally {
            release.countDown()
            server.disable()
        }
    }

    @Test
    fun chunkedReadLineHandlesLargeRequestsBoundariesEofAndTrickleTimeout() {
        // 1. Small single-chunk request (zero ByteArrayOutputStream path)
        val small = """{"method":"ping","token":"abc"}"""
        assertEquals(small, readControlRequestLine(ByteArrayInputStream("$small\n".toByteArray())))

        // 2. Large multi-chunk request (120 KiB)
        val large = "x".repeat(120 * 1024)
        assertEquals(large, readControlRequestLine(ByteArrayInputStream("$large\n".toByteArray())))

        // 3. Exact maxBytes - 1 payload + newline succeeds
        val exact = "y".repeat(ControlServer.MAX_REQUEST_BYTES - 1)
        assertEquals(exact, readControlRequestLine(ByteArrayInputStream("$exact\n".toByteArray())))

        // 4. Oversized payload (maxBytes without newline) fails
        val tooBig = "z".repeat(ControlServer.MAX_REQUEST_BYTES) + "\n"
        val bigErr = assertThrows(IllegalArgumentException::class.java) {
            readControlRequestLine(ByteArrayInputStream(tooBig.toByteArray()))
        }
        assertEquals("Request too large or slow.", bigErr.message)

        // 5. EOF before newline fails
        val eofErr = assertThrows(IllegalArgumentException::class.java) {
            readControlRequestLine(ByteArrayInputStream("{\"partial\":1".toByteArray()))
        }
        assertEquals("Incomplete request.", eofErr.message)

        // 6. SocketTimeoutException translates cleanly
        val timeoutStream = object : InputStream() {
            override fun read(): Int = throw SocketTimeoutException("read timed out")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw SocketTimeoutException("read timed out")
        }
        val timeoutErr = assertThrows(IllegalArgumentException::class.java) {
            readControlRequestLine(timeoutStream)
        }
        assertEquals("Request too large or slow.", timeoutErr.message)

        // 7. Trickle client with deterministic synthetic clock: soTimeout tightens per chunk and
        //    expires cleanly at 2,000 ms without waiting indefinitely.
        val clockNs = AtomicLong(1_000_000_000L)
        val timeoutsObserved = mutableListOf<Int>()
        val trickle = object : InputStream() {
            override fun read(): Int = '{'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                clockNs.addAndGet(600_000_000L) // +600 ms per byte trickled
                b[off] = '{'.code.toByte()
                return 1
            }
        }
        val trickleErr = assertThrows(IllegalArgumentException::class.java) {
            readControlRequestLine(
                input = trickle,
                setTimeoutMs = { timeoutsObserved += it },
                nanoTime = { clockNs.get() },
            )
        }
        assertEquals("Request too large or slow.", trickleErr.message)
        assertEquals(listOf(2000, 1400, 800, 200), timeoutsObserved)
    }

    @Test
    fun largeJsonRequestSucceedsOverLoopbackTcp() {
        val server = ControlServer(
            sessions = fakeSessions(),
            distros = fakeDistros(),
            config = stubConfigStore(),
            installArchive = {},
            port = 0,
            aliases = { emptyList() },
        )
        server.enable()
        try {
            val port = checkNotNull(server.listeningPort)
            val token = checkNotNull(server.token.value)
            val largePayload = JSONObject()
                .put("token", token)
                .put("method", "ping")
                .put("pad", "a".repeat(120 * 1024))
            val res = roundTrip(port, largePayload)
            assertTrue(res.getBoolean("ok"))
            assertFalse(res.has("error"))
        } finally {
            server.disable()
        }
    }
}
