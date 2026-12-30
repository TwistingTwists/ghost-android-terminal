package dev.local.ghostterm.link

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.ScrollBounds
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.FailureKind
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.ScreenTransport
import dev.local.ghostterm.link.transport.SyncHeader
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.storage.EntryFileStore
import dev.local.ghostterm.storage.KeyProvider
import dev.local.ghostterm.ui.terminal.SessionWork
import dev.local.ghostterm.vt.DetachedVt
import dev.local.ghostterm.vt.VtBackend
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkReadingAnchorStabilityTest {
    private val genA = "A".repeat(43)

    private class LargeHistoryVtBackend(private val lineCount: Int) : VtBackend {
        private var nextHandle = 0L
        @Volatile var prefix = "snap-1"

        override fun create(fd: Int, columns: Int, rows: Int): Long = ++nextHandle
        override fun destroy(handle: Long) {}
        override fun attach(handle: Long, fd: Int) {}
        override fun consume(handle: Long): Int = 0
        override fun feed(handle: Long, bytes: ByteArray) {}
        override fun send(handle: Long, bytes: ByteArray) {}
        override fun key(handle: Long, key: TerminalKey, modifiers: KeyModifiers) {}
        override fun bracketedPaste(handle: Long): Boolean = false
        override fun resize(handle: Long, grid: Grid) {}
        override fun scroll(handle: Long, lines: Int) {}
        override fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean = false
        override fun tapInput(handle: Long, x: Float, y: Float, modifiers: KeyModifiers): Boolean = false
        override fun selectCell(handle: Long, column: Int, row: Int, edit: SelectionEdit): Boolean = false
        override fun selectRange(handle: Long, range: CellRange): Boolean = false
        override fun selectionText(handle: Long): String? = null
        override fun frame(handle: Long): Frame {
            val cells = "$ ".padEnd(40).map { Cell(it.toString(), 0, 0, 0) }
            return Frame(
                rows = listOf(cells),
                background = 0,
                cursor = 2 to 0,
                scrollBounds = ScrollBounds(0, lineCount, 1L, 0L),
            )
        }
        override fun events(handle: Long): Int = 0
        override fun resync(handle: Long): Int = 0
        override fun counters(handle: Long): LongArray = LongArray(2)
        override fun primary(handle: Long): Boolean = true
        override fun history(handle: Long, before: Boolean): List<String> =
            if (before) List(lineCount) { "$prefix-line-$it " + "x".repeat(72) } else emptyList()
        override fun redraw(handle: Long) {}
    }

    private class FakeTransport : ScreenTransport {
        @Volatile var onFrame: ((Int, ByteArray) -> Unit)? = null
        @Volatile var onDrop: ((LinkStatus, FailureKind?) -> Unit)? = null

        override fun start(
            access: LinkAccess,
            host: Host,
            request: String,
            create: Boolean,
            dropped: (LinkStatus, FailureKind?) -> Unit,
            onStreamEnd: () -> Unit,
            receive: (Int, ByteArray) -> Unit,
        ) {
            this.onDrop = dropped
            this.onFrame = receive
        }

        override fun inputFd(): Int = 3
        override fun send(bytes: ByteArray) {}
        override fun close() {}

        fun deliverLiveSnapshot(gen: String, offset: Long = 1L) {
            val payload = ByteBuffer.allocate(SyncHeader.SIZE)
                .put(0.toByte())
                .putLong(offset)
                .put(gen.encodeToByteArray())
                .putShort(80)
                .putShort(24)
                .array()
            checkNotNull(onFrame).invoke(11, payload)
        }

        fun drop(status: LinkStatus) {
            checkNotNull(onDrop).invoke(status, FailureKind.Reset)
        }
    }

    private class CountingKeyProvider : KeyProvider {
        private val keys = ConcurrentHashMap<String, SecretKey>()
        override fun getOrCreate(alias: String): SecretKey =
            keys.computeIfAbsent(alias) {
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }
    }

    private class CountingFileStore : EntryFileStore {
        val readsByName = ConcurrentHashMap<String, AtomicInteger>()
        val writesByName = ConcurrentHashMap<String, AtomicInteger>()
        val bytesWrittenByName = ConcurrentHashMap<String, AtomicLong>()

        fun resetCounts() {
            readsByName.clear()
            writesByName.clear()
            bytesWrittenByName.clear()
        }

        fun reads(name: String): Int = readsByName[name]?.get() ?: 0
        fun writes(name: String): Int = writesByName[name]?.get() ?: 0
        fun bytesWritten(name: String): Long = bytesWrittenByName[name]?.get() ?: 0L

        override fun exists(file: File): Boolean = file.exists()

        override fun read(file: File): ByteArray? {
            if (!file.exists()) return null
            readsByName.computeIfAbsent(file.name) { AtomicInteger(0) }.incrementAndGet()
            return file.readBytes()
        }

        override fun write(file: File, iv: ByteArray, ciphertext: ByteArray) {
            writesByName.computeIfAbsent(file.name) { AtomicInteger(0) }.incrementAndGet()
            bytesWrittenByName.computeIfAbsent(file.name) { AtomicLong(0) }
                .addAndGet((iv.size + ciphertext.size).toLong())
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.outputStream().use {
                it.write(iv)
                it.write(ciphertext)
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        override fun delete(file: File) {
            file.delete()
        }
    }

    private suspend fun Vault.checkpointAndAwait(saved: SavedPage): Boolean {
        val done = CompletableDeferred<Boolean>()
        checkpoint(saved) { done.complete(it) }
        return withTimeout(5_000) { done.await() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private inner class Harness(lineCount: Int = 5_000) : AutoCloseable {
        val tempDir: File = Files.createTempDirectory("link-reading-anchor-test").toFile()
        val monoNow = AtomicLong(1_000L)
        val wallNow = AtomicLong(1_700_000_000_000L)
        val backend = LargeHistoryVtBackend(lineCount)
        val transports = mutableListOf<FakeTransport>()
        val scope = CoroutineScope(SupervisorJob())
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = Vault(tempDir, Dispatchers.IO.limitedParallelism(2), keys, files)
        val access = LinkAccess(ByteArray(32) { 5 })
        val work = SessionWork(scope)
        val host = Host("host-1", "Dev Box", "ticket-1")
        val remote = Remote("remote-1", "Shell", host.id)
        val connection = LinkConnection(
            scope = scope,
            access = access,
            vault = vault,
            cache = tempDir,
            initial = Attach(host, remote, create = false, cached = null),
            work = work,
            clock = { monoNow.get() },
            gapClock = { monoNow.get() },
            startTerminal = { terminal, acc, h, r, create ->
                val transport = FakeTransport()
                synchronized(transports) { transports += transport }
                terminal.start(acc, h, r, create, transport)
            },
            wallClock = { wallNow.get() },
            createTerminal = { res, prev, dir, onSync ->
                RemoteTerminal(
                    resume = res,
                    previous = prev,
                    cache = dir,
                    onCommittedSync = onSync,
                    createEngine = { cols, rows -> DetachedVt.create(cols, rows, backend) },
                )
            },
        )

        fun currentTransport(): FakeTransport = synchronized(transports) { transports.last() }

        override fun close() {
            connection.close()
            work.close()
            access.close()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test fun readingStabilizesTimestampForSameFrozenPageAndUpdatesOnNewPage() {
        Harness(lineCount = 4_000).use { harness ->
            harness.currentTransport().deliverLiveSnapshot(genA, offset = 10L)
            assertEquals(LinkStatus.Live, harness.connection.session.observe().value)
            assertNull(harness.connection.reading())

            // Freeze first ReadingPage at wallNow = T0.
            val t0 = harness.wallNow.get()
            harness.connection.session.freezeHistory()
            val first = requireNotNull(harness.connection.reading())
            assertEquals(t0, first.time)
            assertEquals(4_001, first.page.lines.size)

            // Repeated calls while wall clock advances and pin toggles must preserve the exact timestamp & equality.
            repeat(15) { step ->
                harness.wallNow.addAndGet(1_000L * (step + 1))
                if (step == 5) harness.connection.pin()
                val next = requireNotNull(harness.connection.reading())
                assertEquals("Timestamp must stay stable for same ReadingPage", t0, next.time)
                assertSame(first.page, next.page)
                assertEquals(first, next)
            }

            // Returning live and freezing a brand-new ReadingPage must stamp a fresh timestamp.
            harness.connection.returnLive()
            assertNull(harness.connection.reading())
            harness.wallNow.addAndGet(30_000L)
            val t1 = harness.wallNow.get()
            harness.backend.prefix = "snap-2"
            harness.connection.session.freezeHistory()
            val second = requireNotNull(harness.connection.reading())
            assertNotSame(first.page, second.page)
            assertNotEquals(first.time, second.time)
            assertEquals(t1, second.time)
            assertTrue(second.page.lines.first().startsWith("snap-2-line-0"))

            // Repeated calls on the new page stay stabilized at t1.
            harness.wallNow.addAndGet(9_000L)
            val secondAgain = requireNotNull(harness.connection.reading())
            assertEquals(t1, secondAgain.time)
            assertSame(second.page, secondAgain.page)
        }
    }

    @Test fun statusFlapsAndReconnectHitAnchorFastPathWithoutRewritingLargePageBody() = runBlocking {
        Harness(lineCount = 5_000).use { harness ->
            harness.currentTransport().deliverLiveSnapshot(genA, offset = 10L)
            harness.connection.session.freezeHistory()

            val initial = requireNotNull(harness.connection.reading())
            assertTrue(harness.vault.checkpointAndAwait(initial))
            assertEquals(1, harness.files.writes("page-remote-1"))
            assertEquals(0, harness.files.writes("anchor-remote-1"))
            val fullPageBytes = harness.files.bytesWritten("page-remote-1")
            assertTrue(
                "Compressed v2 page body should be > 2 KB and compact (was $fullPageBytes B)",
                fullPageBytes in 2_000L..100_000L,
            )

            // Simulate status flaps, pin toggle, and scroll settles as wall clock advances:
            // every checkpoint must hit the tiny anchor fast path without rewriting page-remote-1.
            for (step in 1..6) {
                harness.wallNow.addAndGet(2_500L)
                val current = requireNotNull(harness.connection.reading())
                assertEquals(initial.time, current.time)
                current.page.anchor(step * 400, step * 5)
                assertTrue(harness.vault.checkpointAndAwait(current))
            }
            assertEquals("Status/recomposition churn must never rewrite full page body", 1, harness.files.writes("page-remote-1"))
            assertEquals(6, harness.files.writes("anchor-remote-1"))

            // Drop transport and manually retry -> reconnect hands off the SAME stabilized SavedPage.
            harness.currentTransport().drop(LinkStatus.Interrupted)
            harness.wallNow.addAndGet(5_000L)
            assertTrue(harness.connection.retry())
            val afterReconnect = requireNotNull(harness.connection.reading())
            assertEquals(initial.time, afterReconnect.time)
            assertSame(initial.page, afterReconnect.page)
            afterReconnect.page.anchor(3_333, 21)
            assertTrue(harness.vault.checkpointAndAwait(afterReconnect))
            assertEquals("Reconnect handoff must stay on anchor fast path", 1, harness.files.writes("page-remote-1"))
            assertEquals(7, harness.files.writes("anchor-remote-1"))

            // Warm Vault read returns the latest anchor with zero disk read of page-remote-1.
            harness.files.resetCounts()
            val warmRead = requireNotNull(harness.vault.page("remote-1"))
            assertEquals(0, harness.files.reads("page-remote-1"))
            assertEquals(1, harness.files.reads("anchor-remote-1"))
            assertEquals(3_333, warmRead.page.row)
            assertEquals(21, warmRead.page.offset)

            // After returning live on the new transport and freezing a new page, a full write happens once.
            harness.currentTransport().deliverLiveSnapshot(genA, offset = 20L)
            harness.connection.returnLive()
            harness.wallNow.addAndGet(60_000L)
            harness.backend.prefix = "snap-fresh"
            harness.connection.session.freezeHistory()
            val fresh = requireNotNull(harness.connection.reading())
            assertNotEquals(initial.time, fresh.time)
            assertTrue(harness.vault.checkpointAndAwait(fresh))
            assertEquals(1, harness.files.writes("page-remote-1"))
            assertNotNull(harness.vault.page("remote-1"))
        }
    }
}
