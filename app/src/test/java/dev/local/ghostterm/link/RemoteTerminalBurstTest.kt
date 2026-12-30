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
import dev.local.ghostterm.link.transport.LinkRecorder
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.ResumeScreen
import dev.local.ghostterm.link.transport.ScreenTransport
import dev.local.ghostterm.link.transport.SyncHeader
import dev.local.ghostterm.link.transport.readScreenFrames
import dev.local.ghostterm.vt.DetachedVt
import dev.local.ghostterm.vt.VtBackend
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteTerminalBurstTest {
    private val genA = "A".repeat(43)
    private val host = Host("host-1", "Dev Box", "ticket-1")
    private val remote = Remote("remote-1", "Shell", host.id)

    private class RecordingVtBackend(initialText: String = "$ ") : VtBackend {
        private var nextHandle = 0L
        @Volatile var currentText = initialText
        @Volatile var isPrimary = true
        @Volatile var scrollBounds: ScrollBounds? = ScrollBounds(0, 100, 1L, 0L)
        val feedCalls = AtomicInteger(0)
        val feedBytes = AtomicLong(0L)
        val frameCalls = AtomicInteger(0)
        val primaryCalls = AtomicInteger(0)
        val resizeCalls = AtomicInteger(0)
        val scrollCalls = AtomicInteger(0)
        val historyCalls = AtomicInteger(0)
        val sentBytes = mutableListOf<ByteArray>()
        private var frameSeq = 0L

        override fun create(fd: Int, columns: Int, rows: Int): Long = ++nextHandle
        override fun destroy(handle: Long) {}
        override fun attach(handle: Long, fd: Int) {}
        override fun consume(handle: Long): Int = 0
        override fun feed(handle: Long, bytes: ByteArray) {
            feedCalls.incrementAndGet()
            feedBytes.addAndGet(bytes.size.toLong())
            if (bytes.isNotEmpty()) {
                currentText = bytes.decodeToString()
            }
        }
        override fun send(handle: Long, bytes: ByteArray) {
            synchronized(sentBytes) { sentBytes += bytes.copyOf() }
        }
        override fun key(handle: Long, key: TerminalKey, modifiers: KeyModifiers) {}
        override fun bracketedPaste(handle: Long): Boolean = false
        override fun resize(handle: Long, grid: Grid) { resizeCalls.incrementAndGet() }
        override fun scroll(handle: Long, lines: Int) { scrollCalls.incrementAndGet() }
        override fun moveHistory(handle: Long, expected: Frame, lines: Int, commit: Boolean): Frame? =
            expected.copy(scrollBounds = expected.scrollBounds?.let { it.copy(offset = it.offset + lines) })
        override fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean = false
        override fun tapInput(handle: Long, x: Float, y: Float, modifiers: KeyModifiers): Boolean = false
        override fun selectCell(handle: Long, column: Int, row: Int, edit: SelectionEdit): Boolean = true
        override fun selectRange(handle: Long, range: CellRange): Boolean = true
        override fun selectionText(handle: Long): String? = currentText
        override fun frame(handle: Long): Frame {
            frameCalls.incrementAndGet()
            val seq = ++frameSeq
            val line = currentText.take(40)
            val cells = line.padEnd(40).map { Cell(it.toString(), 0, 0, 0) }
            val bounds = scrollBounds?.copy(generation = seq)
            return Frame(
                rows = listOf(cells),
                background = 0,
                cursor = line.length to 0,
                scrollBounds = bounds,
            )
        }
        override fun events(handle: Long): Int = 0
        override fun resync(handle: Long): Int = 0
        override fun counters(handle: Long): LongArray = LongArray(2)
        override fun primary(handle: Long): Boolean {
            primaryCalls.incrementAndGet()
            return isPrimary
        }
        override fun history(handle: Long, before: Boolean): List<String> {
            historyCalls.incrementAndGet()
            return if (before) listOf("above-line") else emptyList()
        }
        override fun redraw(handle: Long) {}
    }

    private class FakeTransport : ScreenTransport {
        val sentCommands = mutableListOf<ByteArray>()
        var closed = false
        lateinit var droppedCb: (LinkStatus, FailureKind?) -> Unit
        lateinit var onStreamEndCb: () -> Unit
        lateinit var receiveCb: (Int, ByteArray, Boolean) -> Unit

        override fun inputFd(): Int = 7
        override fun send(bytes: ByteArray) {
            synchronized(sentCommands) { sentCommands += bytes.copyOf() }
        }
        override fun start(
            access: LinkAccess,
            host: Host,
            request: String,
            create: Boolean,
            dropped: (LinkStatus, FailureKind?) -> Unit,
            onStreamEnd: () -> Unit,
            receive: (Int, ByteArray, Boolean) -> Unit,
        ) {
            droppedCb = dropped
            onStreamEndCb = onStreamEnd
            receiveCb = receive
        }
        override fun close() { closed = true }

        fun deliver(tag: Int, bytes: ByteArray, moreBuffered: Boolean = false) {
            receiveCb(tag, bytes, moreBuffered)
        }
    }

    private class CountingInputStream(private val delegate: InputStream) : InputStream() {
        val readCalls = AtomicInteger(0)
        val availableCalls = AtomicInteger(0)
        override fun read(): Int {
            readCalls.incrementAndGet()
            return delegate.read()
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            readCalls.incrementAndGet()
            return delegate.read(b, off, len)
        }
        override fun available(): Int {
            availableCalls.incrementAndGet()
            return delegate.available()
        }
    }

    private fun syncFrame(
        flags: Int = 0,
        offset: Long = 100L,
        generation: String = genA,
        cols: Short = 80,
        rows: Short = 24,
        payload: ByteArray = "$ ".encodeToByteArray(),
    ): ByteArray = ByteBuffer.allocate(SyncHeader.SIZE + payload.size)
        .put(flags.toByte())
        .putLong(offset)
        .put(generation.encodeToByteArray())
        .putShort(cols)
        .putShort(rows)
        .put(payload)
        .array()

    private fun encodeWireFrames(frames: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        for ((tag, payload) in frames) {
            data.writeByte(tag)
            data.writeInt(payload.size)
            data.write(payload)
        }
        return out.toByteArray()
    }

    private fun openLiveTerminal(
        backend: RecordingVtBackend,
        transport: FakeTransport,
        nowNanos: AtomicLong = AtomicLong(1_000_000_000L),
        resume: ResumeScreen? = null,
        recorder: LinkRecorder = LinkRecorder { 0L },
        initialOffset: Long = 100L,
    ): Pair<RemoteTerminal, LinkAccess> {
        val access = LinkAccess(ByteArray(32) { 7 }, recorder = recorder)
        val terminal = RemoteTerminal(
            resume = resume,
            clockNanos = { nowNanos.get() },
            createEngine = { cols, rows -> DetachedVt.create(cols, rows, backend) },
        )
        terminal.start(access, host, remote, create = false, transport = transport)
        transport.deliver(11, syncFrame(offset = initialOffset), moreBuffered = false)
        assertEquals(LinkStatus.Live, terminal.observe().value)
        return terminal to access
    }

    @Test fun idleSingleKeystrokeEchoFlushesImmediatelyWithZeroDelay() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos)
        try {
            val framesBefore = backend.frameCalls.get()
            // 1 ms after snapshot (well under 16 ms), single idle echo arrives with moreBuffered=false.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "$ a".encodeToByteArray(), moreBuffered = false)

            assertEquals(framesBefore + 1, backend.frameCalls.get())
            assertEquals("$ a", terminal.frame.value.text().trimEnd())
            assertEquals(103L, terminal.observeMetrics().value.local)
            assertTrue(terminal.observeUnread().value)
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun sustainedBurstCoalescesFramesAndMetricsAt60HzAndFlushesExactTail() = runBlocking {
        val nowNanos = AtomicLong(1_000_000_000L)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, initialOffset = 500L)
        val metricsEmissions = AtomicInteger(0)
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            terminal.observeMetrics().collect { metricsEmissions.incrementAndGet() }
        }
        try {
            val framesBefore = backend.frameCalls.get()
            metricsEmissions.set(0)
            val chunk = ByteArray(512) { 'x'.code.toByte() }
            val packetCount = 2_000

            // 2,000 packets over ~100 ms (50 us per packet); last packet drains with moreBuffered=false.
            for (i in 0 until packetCount) {
                nowNanos.addAndGet(50_000L)
                val more = i < packetCount - 1
                transport.deliver(2, chunk, moreBuffered = more)
            }

            val framesDecoded = backend.frameCalls.get() - framesBefore
            assertEquals(packetCount, backend.feedCalls.get() - 1) // -1 for initial snapshot feed
            assertTrue("Expected ~6-8 coalesced frames, got $framesDecoded", framesDecoded in 6..8)
            assertTrue("Expected coalesced metrics emissions <= 10, got ${metricsEmissions.get()}", metricsEmissions.get() <= 10)
            assertEquals(500L + packetCount * 512L, terminal.observeMetrics().value.local)
        } finally {
            collector.cancel()
            terminal.close()
            access.close()
        }
    }

    @Test fun repaintDrawsAgainWithoutMovingTheViewportAndOnlyWhileLive() {
        val backend = RecordingVtBackend()
        val (terminal, access) = openLiveTerminal(backend, FakeTransport())
        val frames = terminal.frames
        val scrolls = backend.scrollCalls.get()
        val shown = terminal.frame.value
        terminal.repaint()
        assertEquals(frames + 1, terminal.frames)
        assertEquals(scrolls, backend.scrollCalls.get())
        assertEquals(shown.text(), terminal.frame.value.text())
        terminal.offline()
        val last = terminal.frames
        terminal.repaint()
        assertEquals(last, terminal.frames)
        access.close()
    }

    @Test fun midBurstDropParksExactSyncOffsetAndSupportsDeltaReconnect() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val resume = ResumeScreen()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, resume = resume, initialOffset = 200L)
        try {
            val framesBefore = backend.frameCalls.get()
            val chunk = ByteArray(100) { 'a'.code.toByte() }
            // 50 coalesced packets within 1 ms (none published yet).
            for (i in 0 until 50) {
                nowNanos.addAndGet(20_000L)
                transport.deliver(2, chunk, moreBuffered = true)
            }
            assertEquals(framesBefore, backend.frameCalls.get())
            // Metrics haven't emitted yet because burst is still coalescing.
            assertEquals(200L, terminal.observeMetrics().value.local)

            // Connection drops mid-burst: history.freeze() captures the flushed screen,
            // offset commits to 200 + 5000 = 5200 before park(), and publish(live) runs after selection.invalidate().
            transport.droppedCb(LinkStatus.Interrupted, FailureKind.Reset)
            assertEquals(LinkStatus.Interrupted, terminal.observe().value)
            assertEquals(5_200L, terminal.observeMetrics().value.local)
            assertEquals(framesBefore + 2, backend.frameCalls.get())
            assertTrue(terminal.history.observe().value!!.lines.any { it.contains("aaaa") })
            assertEquals("remote-1:$genA:5200:80:24", resume.request("remote-1"))

            // Reconnect using a DELTA frame starting from exact parked offset 5200.
            val transport2 = FakeTransport()
            val terminal2 = RemoteTerminal(
                resume = resume,
                clockNanos = { nowNanos.get() },
                createEngine = { cols, rows -> DetachedVt.create(cols, rows, backend) },
            )
            try {
                terminal2.start(access, host, remote, create = false, transport = transport2)
                transport2.deliver(12, syncFrame(offset = 5_210L, payload = ByteArray(10) { 'z'.code.toByte() }), moreBuffered = false)
                assertEquals(LinkStatus.Live, terminal2.observe().value)
                assertEquals(5_210L, terminal2.observeMetrics().value.local)
            } finally {
                terminal2.close()
            }
        } finally {
            terminal.close()
            resume.close()
            access.close()
        }
    }

    @Test fun nonDataControlTagsResizeScrollCaptureAndSelectionFlushPendingBurst() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, initialOffset = 100L)
        try {
            // 1. HEAD (tag 14) flushes pending offset so local catches up before server updates.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "chunk1".encodeToByteArray(), moreBuffered = true)
            transport.deliver(14, ByteBuffer.allocate(8).putLong(106L).array(), moreBuffered = false)
            assertEquals(106L, terminal.observeMetrics().value.local)
            assertEquals(106L, terminal.observeMetrics().value.server)

            // 2. Resize flushes pending progress and publishes once (not twice).
            nowNanos.addAndGet(1_000_000L)
            val framesBeforeResize = backend.frameCalls.get()
            transport.deliver(2, "chunk2".encodeToByteArray(), moreBuffered = true)
            terminal.resize(Grid(120, 40))
            assertEquals(112L, terminal.observeMetrics().value.local)
            assertEquals(1, backend.resizeCalls.get())
            assertEquals(framesBeforeResize + 1, backend.frameCalls.get())

            // 3. Scroll flushes pending progress and publishes once.
            nowNanos.addAndGet(1_000_000L)
            val scrollsBefore = backend.scrollCalls.get()
            val framesBeforeScroll = backend.frameCalls.get()
            transport.deliver(2, "chunk3".encodeToByteArray(), moreBuffered = true)
            terminal.scroll(5)
            assertEquals(118L, terminal.observeMetrics().value.local)
            assertEquals(scrollsBefore + 1, backend.scrollCalls.get())
            assertEquals(framesBeforeScroll + 1, backend.frameCalls.get())

            // 4. captureHistory (detachCopy) flushes pending screen BEFORE capture AND clears unread.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "reader-visible".encodeToByteArray(), moreBuffered = true)
            val page = terminal.detachCopy()
            assertNotNull(page)
            assertEquals(132L, terminal.observeMetrics().value.local)
            assertFalse(terminal.observeUnread().value)
            assertTrue(page!!.lines.any { it.contains("reader-visible") })

            // 5. Selection and moveHistory flush pending output so stale frame references are rejected.
            val beforeBurst = terminal.frame.value
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "fresh-screen".encodeToByteArray(), moreBuffered = true)
            assertNull(terminal.previewHistory(beforeBurst, 1))
            assertEquals(144L, terminal.observeMetrics().value.local)
            assertEquals("fresh-screen", terminal.frame.value.text().trimEnd())

            val beforeSelection = terminal.frame.value
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "after-sel".encodeToByteArray(), moreBuffered = true)
            assertNull(terminal.selection.begin(beforeSelection, 0, 0, range = null))
            assertEquals(153L, terminal.observeMetrics().value.local)

            // 6. HEALTH (tag 15) and aborted FULL snapshot preserve flushed state.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "pre-health".encodeToByteArray(), moreBuffered = true)
            transport.deliver(15, byteArrayOf(1), moreBuffered = false)
            assertEquals(163L, terminal.observeMetrics().value.local)
            assertTrue(terminal.observeSlow().value)

            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "pre-bad-snap".encodeToByteArray(), moreBuffered = true)
            assertThrows(IllegalArgumentException::class.java) {
                // Corrupt SyncHeader (invalid generation) aborts replay after flushing pending DATA.
                transport.deliver(11, ByteArray(SyncHeader.SIZE), moreBuffered = false)
            }
            assertEquals(175L, terminal.observeMetrics().value.local)
            assertEquals("pre-bad-snap", terminal.frame.value.text().trimEnd())
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun skipsLivePrimaryWhenTypingPreviewHasNoPendingCharactersAndReconcilesWhenActive() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val backend = RecordingVtBackend(initialText = "$ ")
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos)
        try {
            // Enable typing preview while nothing is typed yet.
            terminal.typing().toggle()
            assertTrue(terminal.typing().observeEnabled().value)
            assertFalse(terminal.typing().hasPending())

            // Stream 100 bursts crossing multiple 16 ms publish ticks: live.primary() must NOT be called!
            for (i in 0 until 100) {
                nowNanos.addAndGet(5_000_000L) // 5 ms each -> ~31 publishes
                transport.deliver(2, "$ ".encodeToByteArray(), moreBuffered = i < 99)
            }
            assertEquals(0, backend.primaryCalls.get())

            // Queue a fresh prompt in pending coalesced output, then immediately type 'e':
            // send() must flush the pending prompt first, then check live.primary() once.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "$ ".encodeToByteArray(), moreBuffered = true)
            terminal.send("e".encodeToByteArray())
            assertEquals(1, backend.primaryCalls.get())
            assertTrue(terminal.typing().hasPending())

            // Host echoes 'e': publish must call live.primary() and reconcile.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "$ e".encodeToByteArray(), moreBuffered = false)
            assertEquals(2, backend.primaryCalls.get())

            // User types 'c' -> tentative paint activates.
            terminal.send("c".encodeToByteArray())
            assertEquals(3, backend.primaryCalls.get())
            val paint = terminal.typing().observePaint().value
            assertNotNull(paint)
            assertEquals("$ ec", paint!!.display.text().trimEnd())

            // Host switches to alternate screen -> publish checks primary() (false), clears preview.
            backend.isPrimary = false
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "vim".encodeToByteArray(), moreBuffered = false)
            assertEquals(4, backend.primaryCalls.get())
            assertNull(terminal.typing().observePaint().value)
            assertFalse(terminal.typing().hasPending())

            // Subsequent alt-screen output across many publish ticks must skip live.primary() completely!
            for (i in 0 until 50) {
                nowNanos.addAndGet(20_000_000L)
                transport.deliver(2, "line $i".encodeToByteArray(), moreBuffered = false)
            }
            assertEquals(4, backend.primaryCalls.get())
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun recorderTimestampsFirstBurstChunkArrivalEvenWhenFrameCoalesces() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val recorderMs = AtomicLong(1_000L)
        val recorder = LinkRecorder { recorderMs.get() }
        recorder.start()
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, recorder = recorder)
        try {
            // User sends input at t = 1000 ms.
            terminal.send("l".encodeToByteArray())

            // First chunk arrives at t = 1012 ms (coalesced, frame not published yet).
            recorderMs.set(1_012L)
            nowNanos.addAndGet(2_000_000L)
            val framesBefore = backend.frameCalls.get()
            transport.deliver(2, "chunk-0".encodeToByteArray(), moreBuffered = true)
            assertEquals(framesBefore, backend.frameCalls.get())

            // Remaining chunks arrive and burst finishes at t = 1040 ms.
            recorderMs.set(1_040L)
            nowNanos.addAndGet(2_000_000L)
            transport.deliver(2, "chunk-1".encodeToByteArray(), moreBuffered = false)
            assertEquals(framesBefore + 1, backend.frameCalls.get())

            val report = recorder.report()
            assertTrue("Expected 12ms first-chunk latency in report, got:\n$report", report.contains("p50=12ms p95=12ms max=12ms"))
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun bufferedScreenReaderBatchesSyscallsAndFlushesOnTruncatedOrCorruptStream() {
        // 1. 1,000 x 512 B frames (~517 KiB): 64 KiB buffer reduces ~3,000+ reads to <= 12 reads!
        val frames = List(1_000) { 2 to ByteArray(512) { 'k'.code.toByte() } }
        val wire = encodeWireFrames(frames)
        val counting = CountingInputStream(ByteArrayInputStream(wire))
        val moreFlags = mutableListOf<Boolean>()
        var streamEnded = false

        assertThrows(EOFException::class.java) {
            readScreenFrames(counting, onStreamEnd = { streamEnded = true }) { tag, bytes, more ->
                assertEquals(2, tag)
                assertEquals(512, bytes.size)
                moreFlags += more
            }
        }
        assertTrue(streamEnded)
        assertEquals(1_000, moreFlags.size)
        assertTrue(moreFlags.dropLast(1).all { it })
        assertFalse(moreFlags.last())
        assertTrue("Expected <= 12 underlying reads for 517 KiB, got ${counting.readCalls.get()}", counting.readCalls.get() <= 12)
        // Fast-path count > pos avoids per-packet available() calls too.
        assertTrue("Expected <= 12 available() calls, got ${counting.availableCalls.get()}", counting.availableCalls.get() <= 12)

        // 2. Zero-length frame decodes cleanly.
        val zeroWire = encodeWireFrames(listOf(2 to ByteArray(0)))
        var zeroSeen = false
        assertThrows(EOFException::class.java) {
            readScreenFrames(ByteArrayInputStream(zeroWire)) { tag, bytes, more ->
                assertEquals(2, tag)
                assertEquals(0, bytes.size)
                assertFalse(more)
                zeroSeen = true
            }
        }
        assertTrue(zeroSeen)

        // 3. Truncated second frame after first DATA frame: onStreamEnd flushes pending first frame!
        val nowNanos = AtomicLong(1_000_000_000L)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, initialOffset = 10L)
        try {
            val truncatedWire = encodeWireFrames(listOf(2 to "good-data".encodeToByteArray())) + byteArrayOf(2, 0, 0)
            assertThrows(EOFException::class.java) {
                readScreenFrames(
                    ByteArrayInputStream(truncatedWire),
                    onStreamEnd = { transport.onStreamEndCb() },
                ) { tag, bytes, more ->
                    transport.deliver(tag, bytes, more)
                }
            }
            // Even though moreBuffered was true (3 truncated bytes sat in buffer), onStreamEnd flushed!
            assertEquals(19L, terminal.observeMetrics().value.local)
            assertEquals("good-data", terminal.frame.value.text().trimEnd())

            // 4. Oversized corrupt frame after valid DATA frame flushes valid DATA before throwing!
            val badHeader = ByteBuffer.allocate(5).put(2.toByte()).putInt(2_097_153).array()
            val corruptWire = encodeWireFrames(listOf(2 to "before-bad".encodeToByteArray())) + badHeader
            assertThrows(IllegalArgumentException::class.java) {
                readScreenFrames(
                    ByteArrayInputStream(corruptWire),
                    onStreamEnd = { transport.onStreamEndCb() },
                ) { tag, bytes, more ->
                    transport.deliver(tag, bytes, more)
                }
            }
            assertEquals(29L, terminal.observeMetrics().value.local)
            assertEquals("before-bad", terminal.frame.value.text().trimEnd())
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun concurrentBurstStreamingVsUserActionsAndCloseNeverThrows() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, initialOffset = 0L)
        val pool = Executors.newFixedThreadPool(2)
        val failure = AtomicReference<Exception?>(null)
        val ready = CountDownLatch(2)
        val done = CountDownLatch(2)
        try {
            pool.execute {
                ready.countDown()
                ready.await()
                try {
                    val chunk = ByteArray(256) { 'm'.code.toByte() }
                    for (i in 0 until 2_000) {
                        nowNanos.addAndGet(100_000L)
                        transport.deliver(2, chunk, moreBuffered = i < 1_999)
                    }
                    transport.onStreamEndCb()
                } catch (error: Exception) {
                    failure.compareAndSet(null, error)
                } finally {
                    done.countDown()
                }
            }
            pool.execute {
                ready.countDown()
                ready.await()
                try {
                    terminal.typing().toggle()
                    for (i in 0 until 200) {
                        terminal.send("a".encodeToByteArray())
                        if (i % 10 == 0) terminal.scroll(1)
                        if (i % 25 == 0) terminal.detachCopy()
                        if (i % 50 == 0) terminal.resize(Grid(80 + (i % 3) * 10, 24))
                    }
                } catch (error: Exception) {
                    failure.compareAndSet(null, error)
                } finally {
                    done.countDown()
                }
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertNull("Unexpected concurrent failure: ${failure.get()}", failure.get())
            assertEquals(2_000L * 256L, terminal.observeMetrics().value.local)
        } finally {
            pool.shutdownNow()
            terminal.close()
            access.close()
        }
    }
}
