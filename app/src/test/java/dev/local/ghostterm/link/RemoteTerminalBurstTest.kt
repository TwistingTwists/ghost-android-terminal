package dev.local.ghostterm.link

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.Scheduler
import dev.local.ghostterm.core.ScrollBounds
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.Timer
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

    private class EngineTrace {
        @Volatile var failNextFrame = false
        @Volatile var failFeedOnCall = 0
        @Volatile var selectionActive = false
        val createCalls = AtomicInteger(0)
        val destroyCalls = AtomicInteger(0)
        val clearSelectionCalls = AtomicInteger(0)
        val attachFds = mutableListOf<Pair<Long, Int>>()
        val fedChunks = mutableListOf<ByteArray>()
    }

    private class RecordingVtBackend(initialText: String = "$ ") : VtBackend {
        private var nextHandle = 0L
        @Volatile var currentText = initialText
        @Volatile var isPrimary = true
        @Volatile var scrollBounds: ScrollBounds? = ScrollBounds(0, 100, 1L, 0L)
        val trace = EngineTrace()
        val feedCalls = AtomicInteger(0)
        val feedBytes = AtomicLong(0L)
        val frameCalls = AtomicInteger(0)
        val primaryCalls = AtomicInteger(0)
        val resizeCalls = AtomicInteger(0)
        val scrollCalls = AtomicInteger(0)
        val historyCalls = AtomicInteger(0)
        val sentBytes = mutableListOf<ByteArray>()
        @Volatile var failNextKey = false
        private var frameSeq = 0L

        override fun create(fd: Int, columns: Int, rows: Int): Long {
            trace.createCalls.incrementAndGet()
            return ++nextHandle
        }
        override fun destroy(handle: Long) { trace.destroyCalls.incrementAndGet() }
        override fun attach(handle: Long, fd: Int) {
            synchronized(trace.attachFds) { trace.attachFds += handle to fd }
        }
        override fun consume(handle: Long): Int = 0
        override fun feed(handle: Long, bytes: ByteArray) {
            feedCalls.incrementAndGet()
            feedBytes.addAndGet(bytes.size.toLong())
            synchronized(trace.fedChunks) { trace.fedChunks += bytes.copyOf() }
            if (trace.failFeedOnCall > 0) {
                trace.failFeedOnCall -= 1
                if (trace.failFeedOnCall == 0) {
                    error("simulated feed failure")
                }
            }
            if (bytes.isNotEmpty()) {
                currentText = bytes.decodeToString()
            }
        }
        override fun send(handle: Long, bytes: ByteArray) {
            synchronized(sentBytes) { sentBytes += bytes.copyOf() }
        }
        override fun key(handle: Long, key: TerminalKey, modifiers: KeyModifiers) {
            if (failNextKey) {
                failNextKey = false
                throw java.io.IOException("broken pipe")
            }
        }
        override fun bracketedPaste(handle: Long): Boolean = false
        override fun resize(handle: Long, grid: Grid) { resizeCalls.incrementAndGet() }
        override fun scroll(handle: Long, lines: Int) { scrollCalls.incrementAndGet() }
        override fun moveHistory(handle: Long, expected: Frame, lines: Int, commit: Boolean): Frame? =
            expected.copy(scrollBounds = expected.scrollBounds?.let { it.copy(offset = it.offset + lines) })
        override fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean = false
        override fun tapInput(handle: Long, x: Float, y: Float, modifiers: KeyModifiers): Boolean = false
        override fun selectCell(handle: Long, column: Int, row: Int, edit: SelectionEdit): Boolean {
            when (edit) {
                SelectionEdit.Begin -> trace.selectionActive = true
                SelectionEdit.Clear -> {
                    trace.selectionActive = false
                    trace.clearSelectionCalls.incrementAndGet()
                }
                else -> {}
            }
            return true
        }
        override fun selectRange(handle: Long, range: CellRange): Boolean = true
        override fun selectionText(handle: Long): String? = currentText
        override fun frame(handle: Long): Frame? {
            if (trace.failNextFrame) {
                trace.failNextFrame = false
                return null
            }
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
                hasSelection = trace.selectionActive,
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
        lateinit var receiveCb: (Int, ByteArray) -> Unit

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
            receive: (Int, ByteArray) -> Unit,
        ) {
            droppedCb = dropped
            onStreamEndCb = onStreamEnd
            receiveCb = receive
        }
        override fun close() { closed = true }

        fun deliver(tag: Int, bytes: ByteArray) {
            receiveCb(tag, bytes)
        }
    }

    private class FakeScheduler(private val clockNanos: AtomicLong) : Scheduler {
        inner class Task(
            val dueNanos: Long,
            val delayMs: Long,
            val action: () -> Unit,
        ) : Timer {
            @Volatile var cancelled = false
            @Volatile var fired = false
            override fun cancel() { cancelled = true }
            fun fireEvenIfCancelled() {
                fired = true
                action()
            }
        }

        val scheduled = mutableListOf<Task>()

        override fun after(delayMs: Long, action: () -> Unit): Timer {
            val task = Task(clockNanos.get() + delayMs * 1_000_000L, delayMs, action)
            synchronized(scheduled) { scheduled += task }
            return task
        }

        fun activeCount(): Int = synchronized(scheduled) { scheduled.count { !it.cancelled && !it.fired } }

        fun advanceTo(targetNanos: Long) {
            while (true) {
                val next = synchronized(scheduled) {
                    scheduled.filter { !it.cancelled && !it.fired && it.dueNanos <= targetNanos }
                        .minByOrNull { it.dueNanos }
                } ?: break
                if (clockNanos.get() < next.dueNanos) {
                    clockNanos.set(next.dueNanos)
                }
                next.fired = true
                next.action()
            }
            if (clockNanos.get() < targetNanos) {
                clockNanos.set(targetNanos)
            }
        }

        fun advanceByNanos(deltaNanos: Long) = advanceTo(clockNanos.get() + deltaNanos)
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
        scheduler: Scheduler = FakeScheduler(nowNanos),
        resume: ResumeScreen? = null,
        recorder: LinkRecorder = LinkRecorder { 0L },
        initialOffset: Long = 100L,
    ): Pair<RemoteTerminal, LinkAccess> {
        val access = LinkAccess(ByteArray(32) { 7 }, recorder = recorder)
        val terminal = RemoteTerminal(
            resume = resume,
            clockNanos = { nowNanos.get() },
            scheduler = scheduler,
            createEngine = { cols, rows -> DetachedVt.create(cols, rows, backend) },
        )
        terminal.start(access, host, remote, create = false, transport = transport)
        transport.deliver(11, syncFrame(offset = initialOffset))
        assertEquals(LinkStatus.Live, terminal.observe().value)
        return terminal to access
    }

    @Test fun idleSingleKeystrokeEchoFlushesImmediatelyWithZeroDelay() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler)
        try {
            val framesBefore = backend.frameCalls.get()
            // After an idle gap (>= 16 ms), a single interactive echo publishes immediately (0 ms).
            scheduler.advanceByNanos(20_000_000L)
            transport.deliver(2, "$ a".encodeToByteArray())

            assertEquals(framesBefore + 1, backend.frameCalls.get())
            assertEquals(0, scheduler.scheduled.size)
            assertEquals("$ a", terminal.frame.value.text().trimEnd())
            assertEquals(103L, terminal.observeMetrics().value.local)
            assertTrue(terminal.observeUnread().value)

            // Follow-up chunk within the 16 ms frame window coalesces and flushes after 2 ms quiet.
            scheduler.advanceByNanos(1_000_000L)
            transport.deliver(2, "$ ab".encodeToByteArray())
            assertEquals(framesBefore + 1, backend.frameCalls.get())
            assertEquals(1, scheduler.activeCount())
            assertEquals(2L, scheduler.scheduled.last().delayMs)

            scheduler.advanceByNanos(2_000_000L)
            assertEquals(framesBefore + 2, backend.frameCalls.get())
            assertEquals(0, scheduler.activeCount())
            assertEquals("$ ab", terminal.frame.value.text().trimEnd())
            assertEquals(107L, terminal.observeMetrics().value.local)
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun networkPacedBurstCoalescesFramesByAtLeast15xAndFlushesQuietTail() {
        // Test network-paced streaming (every packet arrives standalone with no local buffer
        // lookahead) at both 0.5 ms (2,000 pkt/s) and 1.0 ms (1,000 pkt/s) spacing.
        for ((stepNanos, packetCount, minReduction) in listOf(
            Triple(500_000L, 1_000, 25),
            Triple(1_000_000L, 1_000, 15),
        )) {
            val nowNanos = AtomicLong(1_000_000_000L)
            val scheduler = FakeScheduler(nowNanos)
            val backend = RecordingVtBackend()
            val transport = FakeTransport()
            val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, initialOffset = 1_000L)
            try {
                // Start from idle so packet 0 publishes immediately (0 ms time-to-first-byte).
                scheduler.advanceByNanos(20_000_000L)
                val framesBefore = backend.frameCalls.get()
                val chunk = ByteArray(128) { 'q'.code.toByte() }

                for (i in 0 until packetCount) {
                    val payload = if (i == packetCount - 1) "FINAL-TAIL".encodeToByteArray() else chunk
                    transport.deliver(2, payload)
                    if (i < packetCount - 1) {
                        scheduler.advanceByNanos(stepNanos)
                    }
                }

                // Trailing quiet flush publishes final frame within 2..16 ms after the last packet.
                val finalBytes = (packetCount - 1) * 128L + "FINAL-TAIL".length
                val tailStart = nowNanos.get()
                scheduler.advanceByNanos(16_000_000L)
                val framesDecoded = backend.frameCalls.get() - framesBefore

                assertEquals(packetCount, backend.feedCalls.get() - 1)
                assertTrue(
                    "Expected >= ${minReduction}x frame reduction for step=${stepNanos}ns, got $packetCount -> $framesDecoded",
                    framesDecoded * minReduction <= packetCount,
                )
                assertEquals(0, scheduler.activeCount())
                assertEquals("FINAL-TAIL", terminal.frame.value.text().trimEnd())
                assertEquals(1_000L + finalBytes, terminal.observeMetrics().value.local)
                assertTrue(nowNanos.get() - tailStart <= 16_000_000L)
            } finally {
                terminal.close()
                access.close()
            }
        }
    }

    @Test fun sustainedBurstCoalescesFramesAndMetricsAt60HzAndFlushesExactTail() = runBlocking {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, initialOffset = 500L)
        val metricsEmissions = AtomicInteger(0)
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            terminal.observeMetrics().collect { metricsEmissions.incrementAndGet() }
        }
        try {
            val framesBefore = backend.frameCalls.get()
            metricsEmissions.set(0)
            val chunk = ByteArray(512) { 'x'.code.toByte() }
            val packetCount = 2_000

            // 2,000 packets over ~100 ms (50 us per packet), followed by quiet tail flush.
            for (i in 0 until packetCount) {
                scheduler.advanceByNanos(50_000L)
                transport.deliver(2, chunk)
            }
            scheduler.advanceByNanos(3_000_000L)

            val framesDecoded = backend.frameCalls.get() - framesBefore
            assertEquals(packetCount, backend.feedCalls.get() - 1) // -1 for initial snapshot feed
            assertTrue("Expected ~6-8 coalesced frames, got $framesDecoded", framesDecoded in 6..8)
            assertTrue("Expected coalesced metrics emissions <= 10, got ${metricsEmissions.get()}", metricsEmissions.get() <= 10)
            assertEquals(500L + packetCount * 512L, terminal.observeMetrics().value.local)
            assertEquals(0, scheduler.activeCount())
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
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val resume = ResumeScreen()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, resume = resume, initialOffset = 200L)
        try {
            val framesBefore = backend.frameCalls.get()
            val chunk = ByteArray(100) { 'a'.code.toByte() }
            // 50 coalesced packets within 1 ms (none published yet).
            for (i in 0 until 50) {
                nowNanos.addAndGet(20_000L)
                transport.deliver(2, chunk)
            }
            assertEquals(framesBefore, backend.frameCalls.get())
            assertEquals(1, scheduler.activeCount())
            val pendingTimer = scheduler.scheduled.last()
            // Metrics haven't emitted yet because burst is still coalescing.
            assertEquals(200L, terminal.observeMetrics().value.local)

            // Connection drops mid-burst: history.freeze() captures the flushed screen,
            // offset commits to 200 + 5000 = 5200 before park(), and publish(live) runs after selection.invalidate().
            transport.droppedCb(LinkStatus.Interrupted, FailureKind.Reset)
            assertTrue(pendingTimer.cancelled)
            assertEquals(0, scheduler.activeCount())
            assertEquals(LinkStatus.Interrupted, terminal.observe().value)
            assertEquals(5_200L, terminal.observeMetrics().value.local)
            assertEquals(framesBefore + 2, backend.frameCalls.get())
            assertTrue(checkNotNull(terminal.history.observe().value).lines.any { it.contains("aaaa") })
            assertEquals("remote-1:$genA:5200:80:24", resume.request("remote-1"))

            // Racing stale timer callback after disconnect must be ignored completely.
            nowNanos.addAndGet(20_000_000L)
            pendingTimer.fireEvenIfCancelled()
            assertEquals(framesBefore + 2, backend.frameCalls.get())
            assertEquals(5_200L, terminal.observeMetrics().value.local)

            // Reconnect using a DELTA frame starting from exact parked offset 5200.
            val transport2 = FakeTransport()
            val terminal2 = RemoteTerminal(
                resume = resume,
                clockNanos = { nowNanos.get() },
                scheduler = scheduler,
                createEngine = { cols, rows -> DetachedVt.create(cols, rows, backend) },
            )
            try {
                terminal2.start(access, host, remote, create = false, transport = transport2)
                transport2.deliver(12, syncFrame(offset = 5_210L, payload = ByteArray(10) { 'z'.code.toByte() }))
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

    @Test fun closeAndFullSnapshotCancelPendingTimerAndIgnoreStaleCallbacks() {
        // 1. FULL snapshot cancels pending timer and ignores a racing stale callback.
        run {
            val nowNanos = AtomicLong(1_000_000_000L)
            val scheduler = FakeScheduler(nowNanos)
            val backend = RecordingVtBackend()
            val transport = FakeTransport()
            val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, initialOffset = 100L)
            try {
                nowNanos.addAndGet(1_000_000L)
                transport.deliver(2, "pending".encodeToByteArray())
                assertEquals(1, scheduler.activeCount())
                val staleTimer = scheduler.scheduled.last()

                transport.deliver(11, syncFrame(offset = 200L, payload = "fresh-full".encodeToByteArray()))
                assertTrue(staleTimer.cancelled)
                assertEquals(0, scheduler.activeCount())
                assertEquals(200L, terminal.observeMetrics().value.local)
                val framesAfterFull = backend.frameCalls.get()

                // Even if the cancelled timer races and fires late, no extra frame or offset drift occurs.
                nowNanos.addAndGet(20_000_000L)
                staleTimer.fireEvenIfCancelled()
                assertEquals(framesAfterFull, backend.frameCalls.get())
                assertEquals(200L, terminal.observeMetrics().value.local)
                assertEquals("fresh-full", terminal.frame.value.text().trimEnd())
            } finally {
                terminal.close()
                access.close()
            }
        }

        // 2. close() cancels pending timer, enters terminal Closed state, and ignores late callbacks.
        run {
            val nowNanos = AtomicLong(1_000_000_000L)
            val scheduler = FakeScheduler(nowNanos)
            val backend = RecordingVtBackend()
            val transport = FakeTransport()
            val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, initialOffset = 100L)
            try {
                nowNanos.addAndGet(1_000_000L)
                transport.deliver(2, "pending-before-close".encodeToByteArray())
                assertEquals(1, scheduler.activeCount())
                val staleTimer = scheduler.scheduled.last()
                val framesBeforeClose = backend.frameCalls.get()

                terminal.close()
                assertTrue(staleTimer.cancelled)
                assertEquals(0, scheduler.activeCount())

                // Racing stale callback after close() must be a safe no-op.
                nowNanos.addAndGet(20_000_000L)
                staleTimer.fireEvenIfCancelled()
                assertEquals(framesBeforeClose, backend.frameCalls.get())
                assertEquals(100L, terminal.observeMetrics().value.local)
            } finally {
                access.close()
            }
        }

        // 3. Real background timer flushes a coalesced quiet tail automatically without leaking after close().
        runBlocking {
            val backend = RecordingVtBackend()
            val transport = FakeTransport()
            val flushed = CountDownLatch(1)
            val access = LinkAccess(ByteArray(32) { 7 }, recorder = LinkRecorder { 0L })
            val terminal = RemoteTerminal(
                createEngine = { cols, rows -> DetachedVt.create(cols, rows, backend) },
            )
            val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                terminal.frame.collect { frame ->
                    if (frame.text().trimEnd() == "real-timer-tail") flushed.countDown()
                }
            }
            try {
                terminal.start(access, host, remote, create = false, transport = transport)
                transport.deliver(11, syncFrame(offset = 10L))
                transport.deliver(2, "real-timer-tail".encodeToByteArray())
                assertTrue("Expected real trailing timer to flush within 1s", flushed.await(1, TimeUnit.SECONDS))
                assertEquals("real-timer-tail", terminal.frame.value.text().trimEnd())
            } finally {
                collector.cancel()
                terminal.close()
                access.close()
            }
        }

        // 4. Synchronous scheduler firing inside after() before returning neither deadlocks nor leaks handle.
        run {
            val nowNanos = AtomicLong(1_000_000_000L)
            var cancelled = false
            val syncScheduler = object : Scheduler {
                override fun after(delayMs: Long, action: () -> Unit): Timer {
                    nowNanos.addAndGet(delayMs * 1_000_000L)
                    action()
                    return Timer { cancelled = true }
                }
            }
            val backend = RecordingVtBackend()
            val transport = FakeTransport()
            val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, syncScheduler, initialOffset = 10L)
            try {
                nowNanos.addAndGet(1_000_000L)
                transport.deliver(2, "sync-timer".encodeToByteArray())
                assertTrue("Returned Timer handle must be cancelled when callback already ran synchronously", cancelled)
                assertEquals("sync-timer", terminal.frame.value.text().trimEnd())
                assertEquals(20L, terminal.observeMetrics().value.local)
            } finally {
                terminal.close()
                access.close()
            }
        }
    }

    @Test fun nonDataControlTagsResizeScrollCaptureAndSelectionFlushPendingBurst() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, initialOffset = 100L)
        try {
            // 1. HEAD (tag 14) flushes pending offset so local catches up before server updates.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "chunk1".encodeToByteArray())
            transport.deliver(14, ByteBuffer.allocate(8).putLong(106L).array())
            assertEquals(106L, terminal.observeMetrics().value.local)
            assertEquals(106L, terminal.observeMetrics().value.server)
            assertEquals(0, scheduler.activeCount())

            // 2. Resize flushes pending progress and publishes once (not twice).
            nowNanos.addAndGet(1_000_000L)
            val framesBeforeResize = backend.frameCalls.get()
            transport.deliver(2, "chunk2".encodeToByteArray())
            terminal.resize(Grid(120, 40))
            assertEquals(112L, terminal.observeMetrics().value.local)
            assertEquals(1, backend.resizeCalls.get())
            assertEquals(framesBeforeResize + 1, backend.frameCalls.get())
            assertEquals(0, scheduler.activeCount())

            // 3. Scroll flushes pending progress and publishes once.
            nowNanos.addAndGet(1_000_000L)
            val scrollsBefore = backend.scrollCalls.get()
            val framesBeforeScroll = backend.frameCalls.get()
            transport.deliver(2, "chunk3".encodeToByteArray())
            terminal.scroll(5)
            assertEquals(118L, terminal.observeMetrics().value.local)
            assertEquals(scrollsBefore + 1, backend.scrollCalls.get())
            assertEquals(framesBeforeScroll + 1, backend.frameCalls.get())
            assertEquals(0, scheduler.activeCount())

            // 4. captureHistory (detachCopy) flushes pending screen BEFORE capture AND clears unread.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "reader-visible".encodeToByteArray())
            val page = checkNotNull(terminal.detachCopy())
            assertEquals(132L, terminal.observeMetrics().value.local)
            assertFalse(terminal.observeUnread().value)
            assertTrue(page.lines.any { it.contains("reader-visible") })
            assertEquals(0, scheduler.activeCount())

            // 5. Selection and moveHistory flush pending output so stale frame references are rejected.
            val beforeBurst = terminal.frame.value
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "fresh-screen".encodeToByteArray())
            assertNull(terminal.previewHistory(beforeBurst, 1))
            assertEquals(144L, terminal.observeMetrics().value.local)
            assertEquals("fresh-screen", terminal.frame.value.text().trimEnd())

            val beforeSelection = terminal.frame.value
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "after-sel".encodeToByteArray())
            assertNull(terminal.selection.begin(beforeSelection, 0, 0, range = null))
            assertEquals(153L, terminal.observeMetrics().value.local)

            // 6. HEALTH (tag 15) and aborted FULL snapshot preserve flushed state.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "pre-health".encodeToByteArray())
            transport.deliver(15, byteArrayOf(1))
            assertEquals(163L, terminal.observeMetrics().value.local)
            assertTrue(terminal.observeSlow().value)

            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "pre-bad-snap".encodeToByteArray())
            assertThrows(IllegalArgumentException::class.java) {
                // Corrupt SyncHeader (invalid generation) aborts replay after flushing pending DATA.
                transport.deliver(11, ByteArray(SyncHeader.SIZE))
            }
            assertEquals(175L, terminal.observeMetrics().value.local)
            assertEquals("pre-bad-snap", terminal.frame.value.text().trimEnd())
            assertEquals(0, scheduler.activeCount())
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun skipsLivePrimaryWhenTypingPreviewHasNoPendingCharactersAndReconcilesWhenActive() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend(initialText = "$ ")
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler)
        try {
            // Enable typing preview while nothing is typed yet.
            terminal.typing().toggle()
            assertTrue(terminal.typing().observeEnabled().value)
            assertFalse(terminal.typing().hasPending())

            // Stream 100 bursts crossing multiple 16 ms publish ticks: live.primary() must NOT be called!
            for (i in 0 until 100) {
                scheduler.advanceByNanos(5_000_000L) // 5 ms each -> ~31 publishes
                transport.deliver(2, "$ ".encodeToByteArray())
            }
            assertEquals(0, backend.primaryCalls.get())

            // Queue a fresh prompt in pending coalesced output, then immediately type 'e':
            // send() must flush the pending prompt first, then check live.primary() once.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "$ ".encodeToByteArray())
            terminal.send("e".encodeToByteArray())
            assertEquals(1, backend.primaryCalls.get())
            assertTrue(terminal.typing().hasPending())

            // Host echoes 'e': quiet flush publishes and reconciles preview.
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "$ e".encodeToByteArray())
            scheduler.advanceByNanos(2_000_000L)
            assertEquals(2, backend.primaryCalls.get())

            // User types 'c' -> tentative paint activates.
            terminal.send("c".encodeToByteArray())
            assertEquals(3, backend.primaryCalls.get())
            val paint = checkNotNull(terminal.typing().observePaint().value)
            assertEquals("$ ec", paint.display.text().trimEnd())

            // Host switches to alternate screen -> publish checks primary() (false), clears preview.
            backend.isPrimary = false
            scheduler.advanceByNanos(20_000_000L)
            transport.deliver(2, "vim".encodeToByteArray())
            assertEquals(4, backend.primaryCalls.get())
            assertNull(terminal.typing().observePaint().value)
            assertFalse(terminal.typing().hasPending())

            // Subsequent alt-screen output across many publish ticks must skip live.primary() completely!
            for (i in 0 until 50) {
                scheduler.advanceByNanos(20_000_000L)
                transport.deliver(2, "line $i".encodeToByteArray())
            }
            assertEquals(4, backend.primaryCalls.get())
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun backgroundDataBetweenKeypressAndEchoDoesNotCompleteEcho() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val recorderMs = AtomicLong(1_000L)
        val recorder = LinkRecorder { recorderMs.get() }
        recorder.start()
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, recorder = recorder)
        try {
            // User sends 'l' at t = 1000 ms.
            terminal.send("l".encodeToByteArray())

            // Background DATA arrives at t = 1012 ms; it must not count as the echo.
            recorderMs.set(1_012L)
            nowNanos.addAndGet(2_000_000L)
            transport.deliver(2, "chunk-0".encodeToByteArray())
            assertFalse("Background DATA must not record an echo:\n${recorder.report()}", recorder.report().contains("Input to echo"))

            // The actual echoed prompt arrives at t = 1035 ms.
            recorderMs.set(1_035L)
            nowNanos.addAndGet(2_000_000L)
            transport.deliver(2, "$ l".encodeToByteArray())
            val report = recorder.report()
            assertTrue("Expected 35ms echo latency in report, got:\n$report", report.contains("n=1) p50=35ms p95=35ms max=35ms"))
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun multipleQueuedKeysEachRecordTheirOwnEchoAndCloseClearsPending() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val recorderMs = AtomicLong(1_000L)
        val recorder = LinkRecorder { recorderMs.get() }
        recorder.start()
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, recorder = recorder)
        try {
            recorderMs.set(1_000L)
            terminal.send("a".encodeToByteArray())
            recorderMs.set(1_010L)
            terminal.send("b".encodeToByteArray())
            recorderMs.set(1_030L)
            transport.deliver(2, "$ ab".encodeToByteArray())
            val report = recorder.report()
            assertTrue("Expected both queued keys echoed, got:\n$report", report.contains("Input to echo (n=2) p50=20ms p95=30ms max=30ms"))

            // Close drops the pending typed key; a later matching frame must not create a sample.
            recorderMs.set(2_000L)
            terminal.send("c".encodeToByteArray())
            terminal.close()
            val laterBackend = RecordingVtBackend(initialText = "$ ")
            val laterTransport = FakeTransport()
            val later = RemoteTerminal(
                clockNanos = { nowNanos.get() },
                scheduler = scheduler,
                createEngine = { cols, rows -> DetachedVt.create(cols, rows, laterBackend) },
            )
            try {
                later.start(access, host, remote, create = false, transport = laterTransport)
                laterTransport.deliver(11, syncFrame(offset = 50L))
                recorderMs.set(2_500L)
                later.send("d".encodeToByteArray())
                recorderMs.set(2_525L)
                laterTransport.deliver(2, "$ d".encodeToByteArray())
                val after = recorder.report()
                assertTrue("Replacement echo should record once, got:\n$after", after.contains("Input to echo (n=3)"))
                assertFalse(after.contains("n=4)"))
            } finally {
                later.close()
            }
        } finally {
            access.close()
        }
    }

    @Test fun bufferedScreenReaderBatchesSyscallsAndFlushesOnTruncatedOrCorruptStream() {
        // 1. 1,000 x 512 B frames (~517 KiB): 64 KiB buffer reduces ~3,000+ reads to <= 12 reads
        //    and avoids per-packet available() (FIONREAD) syscalls completely.
        val frames = List(1_000) { 2 to ByteArray(512) { 'k'.code.toByte() } }
        val wire = encodeWireFrames(frames)
        val counting = CountingInputStream(ByteArrayInputStream(wire))
        var frameCount = 0
        var streamEnded = false

        assertThrows(EOFException::class.java) {
            readScreenFrames(counting, onStreamEnd = { streamEnded = true }) { tag, bytes ->
                assertEquals(2, tag)
                assertEquals(512, bytes.size)
                frameCount++
            }
        }
        assertTrue(streamEnded)
        assertEquals(1_000, frameCount)
        assertTrue("Expected <= 12 underlying reads for 517 KiB, got ${counting.readCalls.get()}", counting.readCalls.get() <= 12)
        assertTrue("Expected <= 12 available() calls (only on 64 KiB buffer refills), got ${counting.availableCalls.get()}", counting.availableCalls.get() <= 12)

        // 2. Zero-length frame decodes cleanly.
        val zeroWire = encodeWireFrames(listOf(2 to ByteArray(0)))
        var zeroSeen = false
        assertThrows(EOFException::class.java) {
            readScreenFrames(ByteArrayInputStream(zeroWire)) { tag, bytes ->
                assertEquals(2, tag)
                assertEquals(0, bytes.size)
                zeroSeen = true
            }
        }
        assertTrue(zeroSeen)

        // 3. Truncated second frame after first DATA frame: onStreamEnd flushes pending first frame!
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, initialOffset = 10L)
        try {
            val truncatedWire = encodeWireFrames(listOf(2 to "good-data".encodeToByteArray())) + byteArrayOf(2, 0, 0)
            assertThrows(EOFException::class.java) {
                readScreenFrames(
                    ByteArrayInputStream(truncatedWire),
                    onStreamEnd = { transport.onStreamEndCb() },
                ) { tag, bytes ->
                    transport.deliver(tag, bytes)
                }
            }
            assertEquals(19L, terminal.observeMetrics().value.local)
            assertEquals("good-data", terminal.frame.value.text().trimEnd())
            assertEquals(0, scheduler.activeCount())

            // 4. Oversized corrupt frame after valid DATA frame flushes valid DATA before throwing!
            val badHeader = ByteBuffer.allocate(5).put(2.toByte()).putInt(2_097_153).array()
            val corruptWire = encodeWireFrames(listOf(2 to "before-bad".encodeToByteArray())) + badHeader
            assertThrows(IllegalArgumentException::class.java) {
                readScreenFrames(
                    ByteArrayInputStream(corruptWire),
                    onStreamEnd = { transport.onStreamEndCb() },
                ) { tag, bytes ->
                    transport.deliver(tag, bytes)
                }
            }
            assertEquals(29L, terminal.observeMetrics().value.local)
            assertEquals("before-bad", terminal.frame.value.text().trimEnd())
            assertEquals(0, scheduler.activeCount())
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
                        transport.deliver(2, chunk)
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

    @Test fun liveOverflowFullReusesLiveVtInPlaceWhileRefreshGeometryAndGenerationRebuild() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val committed = mutableListOf<dev.local.ghostterm.link.transport.CommittedSync>()
        val access = LinkAccess(ByteArray(32) { 7 }, recorder = LinkRecorder { 0L })
        val terminal = RemoteTerminal(
            onCommittedSync = { _, sync -> committed += sync },
            clockNanos = { nowNanos.get() },
            scheduler = scheduler,
            createEngine = { cols, rows -> DetachedVt.create(cols, rows, backend) },
        )
        try {
            terminal.start(access, host, remote, create = false, transport = transport)
            transport.deliver(11, syncFrame(flags = 0, offset = 100L, payload = "initial".encodeToByteArray()))
            assertEquals(1, backend.trace.createCalls.get())
            assertEquals(0, backend.trace.destroyCalls.get())

            // Apply realistic non-zero cell pixel dimensions on the same 80x24 grid so the test
            // proves columns/rows matching ignores cellWidth/cellHeight.
            terminal.resize(Grid(80, 24, cellWidth = 12, cellHeight = 24))

            // Start an active selection and a coalesced pending burst before overflow arrives.
            val token = requireNotNull(terminal.selection.begin(terminal.frame.value, 0, 0, range = null))
            assertTrue(token.isActive)
            assertTrue(backend.trace.selectionActive)
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "pending-before-overflow".encodeToByteArray())
            assertEquals(1, scheduler.activeCount())

            // 1. Repeated live-overflow FULL frames (same generation & 80x24 grid, FLAG_CURSOR_LOST)
            //    must reuse the existing LiveVt in-place with zero engine create/destroy churn.
            for (i in 1..5) {
                backend.trace.fedChunks.clear()
                backend.trace.attachFds.clear()
                val offset = 1_048_576L * i
                transport.deliver(
                    11,
                    syncFrame(
                        flags = SyncHeader.FLAG_CURSOR_LOST,
                        offset = offset,
                        payload = "overflow-$i".encodeToByteArray(),
                    ),
                )
                assertEquals("overflow-$i", terminal.frame.value.text().trimEnd())
                assertEquals(offset, terminal.observeMetrics().value.local)
                assertTrue(terminal.observeMetrics().value.gap)
                assertFalse(terminal.frame.value.hasSelection)
                assertEquals(1, backend.trace.createCalls.get())
                assertEquals(0, backend.trace.destroyCalls.get())
                assertEquals(0, scheduler.activeCount())
                // Verify detach(-1) -> CAN+RIS -> payload -> reattach(7).
                assertEquals(listOf(1L to -1, 1L to 7), backend.trace.attachFds)
                assertEquals(2, backend.trace.fedChunks.size)
                assertEquals("\u0018\u001bc", backend.trace.fedChunks[0].decodeToString())
                assertEquals("overflow-$i", backend.trace.fedChunks[1].decodeToString())
            }
            assertFalse("Selection token must be invalidated by live-overflow reset", token.isActive)
            assertFalse(backend.trace.selectionActive)
            assertTrue(backend.trace.clearSelectionCalls.get() >= 5)
            assertEquals(6, committed.size)
            assertTrue(committed.last().cursorLost)

            // 2. While Reader is open with an explicit REFRESH in flight, a queued visible-only
            //    in-place overflow must NOT prematurely dismiss Reader; the subsequent explicit
            //    REFRESH (cursorLost = false) rebuilds a fresh DetachedVt and dismisses Reader.
            terminal.freezeHistory()
            assertNotNull(terminal.history.observe().value)
            assertFalse(terminal.history.refresh())
            transport.deliver(
                11,
                syncFrame(
                    flags = SyncHeader.FLAG_CURSOR_LOST,
                    offset = 5_500_000L,
                    payload = "overflow-during-refresh".encodeToByteArray(),
                ),
            )
            assertNotNull("In-place overflow must not dismiss Reader while REFRESH is in flight", terminal.history.observe().value)
            assertEquals(1, backend.trace.createCalls.get())
            assertEquals(0, backend.trace.destroyCalls.get())

            // 3. Explicit REFRESH (cursorLost = false) still builds a fresh DetachedVt, closes old
            //    LiveVt, and dismisses Reader.
            transport.deliver(
                11,
                syncFrame(
                    flags = SyncHeader.FLAG_HISTORY_TRUNCATED,
                    offset = 6_000_000L,
                    payload = "explicit-refresh".encodeToByteArray(),
                ),
            )
            assertNull(terminal.history.observe().value)
            assertEquals(2, backend.trace.createCalls.get())
            assertEquals(1, backend.trace.destroyCalls.get())
            assertEquals("explicit-refresh", terminal.frame.value.text().trimEnd())

            // 4. Geometry change on overflow FULL builds a fresh DetachedVt and closes old LiveVt.
            transport.deliver(
                11,
                syncFrame(
                    flags = SyncHeader.FLAG_CURSOR_LOST,
                    offset = 7_000_000L,
                    cols = 100,
                    rows = 30,
                    payload = "resized-overflow".encodeToByteArray(),
                ),
            )
            assertEquals(3, backend.trace.createCalls.get())
            assertEquals(2, backend.trace.destroyCalls.get())
            assertEquals("resized-overflow", terminal.frame.value.text().trimEnd())

            // 5. Generation change on overflow FULL builds a fresh DetachedVt and closes old LiveVt.
            val genB = "B".repeat(43)
            transport.deliver(
                11,
                syncFrame(
                    flags = SyncHeader.FLAG_CURSOR_LOST,
                    offset = 50L,
                    generation = genB,
                    cols = 80,
                    rows = 24,
                    payload = "new-gen".encodeToByteArray(),
                ),
            )
            assertEquals(4, backend.trace.createCalls.get())
            assertEquals(3, backend.trace.destroyCalls.get())
            assertEquals("new-gen", terminal.frame.value.text().trimEnd())
        } finally {
            terminal.close()
            access.close()
        }

        // 6. Destructive in-place failure (both frame() == null and mid-feed() throw) must close
        //    and discard the mutated LiveVt, invalidate selection, preserve latest.value across
        //    subsequent dropped(), and NEVER park the desynchronized VT into ResumeScreen.
        for (failMidFeed in listOf(false, true)) {
            val failNow = AtomicLong(1_000_000_000L)
            val failScheduler = FakeScheduler(failNow)
            val failBackend = RecordingVtBackend()
            val failTransport = FakeTransport()
            val resume = ResumeScreen()
            val (failTerminal, failAccess) = openLiveTerminal(
                failBackend,
                failTransport,
                failNow,
                failScheduler,
                resume = resume,
                initialOffset = 500L,
            )
            try {
                val activeToken = requireNotNull(
                    failTerminal.selection.begin(failTerminal.frame.value, 0, 0, range = null)
                )
                assertTrue(activeToken.isActive)
                val frameBeforeFail = failTerminal.frame.value
                val offsetBeforeFail = requireNotNull(failTerminal.observeMetrics().value.local)

                failBackend.trace.attachFds.clear()
                if (failMidFeed) {
                    // Fail on the 2nd feed() call (the payload feed, right after CAN+RIS wiped VT).
                    failBackend.trace.failFeedOnCall = 2
                } else {
                    failBackend.trace.failNextFrame = true
                }
                assertThrows(IllegalStateException::class.java) {
                    failTransport.deliver(
                        11,
                        syncFrame(
                            flags = SyncHeader.FLAG_CURSOR_LOST,
                            offset = 9_999_999L,
                            payload = "failed-overflow".encodeToByteArray(),
                        ),
                    )
                }

                // LiveVt was detached/reattached, then closed and cleared; selection invalidated.
                assertEquals(listOf(1L to -1, 1L to 7), failBackend.trace.attachFds)
                assertEquals(1, failBackend.trace.createCalls.get())
                assertEquals(1, failBackend.trace.destroyCalls.get())
                assertFalse("Selection must be invalidated on destructive in-place failure", activeToken.isActive)
                assertEquals(frameBeforeFail, failTerminal.frame.value)
                assertEquals(offsetBeforeFail, failTerminal.observeMetrics().value.local)

                // LinkSockets reports the failure via dropped(): latest.value stays intact (never
                // overwritten by wiped/half-replayed VT) and ResumeScreen stays empty for FULL sync.
                failTransport.droppedCb(LinkStatus.Interrupted, FailureKind.Read)
                assertEquals(LinkStatus.Interrupted, failTerminal.observe().value)
                assertEquals(frameBeforeFail, failTerminal.frame.value)
                assertEquals(remote.id, resume.request(remote.id))
            } finally {
                failTerminal.close()
                resume.close()
                failAccess.close()
            }
        }
    }

    @Test fun doubleStartClosesPriorTransportAndIgnoresStaleCallbacks() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend()
        val access = LinkAccess(ByteArray(32) { 7 }, recorder = LinkRecorder { 0L })
        val terminal = RemoteTerminal(
            clockNanos = { nowNanos.get() },
            scheduler = scheduler,
            createEngine = { cols, rows -> DetachedVt.create(cols, rows, backend) },
        )
        val firstTransport = FakeTransport()
        val secondTransport = FakeTransport()
        val thirdTransport = FakeTransport()
        try {
            // Double start while Connecting closes the first transport and ignores its late drop.
            terminal.start(access, host, remote, create = false, transport = firstTransport)
            assertFalse(firstTransport.closed)
            terminal.start(access, host, remote, create = false, transport = secondTransport)
            assertTrue("Second start() must close prior connecting transport", firstTransport.closed)
            assertFalse(secondTransport.closed)

            firstTransport.droppedCb(LinkStatus.Interrupted, FailureKind.Closed)
            assertEquals(LinkStatus.Connecting, terminal.observe().value)

            secondTransport.deliver(11, syncFrame(offset = 10L, payload = "live-2".encodeToByteArray()))
            assertEquals(LinkStatus.Live, terminal.observe().value)
            assertEquals("live-2", terminal.frame.value.text().trimEnd())
            assertEquals(1, backend.trace.createCalls.get())
            assertEquals(0, backend.trace.destroyCalls.get())

            // Double start while Live closes both prior transport and prior LiveVt cleanly.
            terminal.start(access, host, remote, create = false, transport = thirdTransport)
            assertTrue("start() while Live must close prior transport", secondTransport.closed)
            assertEquals(1, backend.trace.destroyCalls.get())
            assertEquals(LinkStatus.Connecting, terminal.observe().value)

            secondTransport.droppedCb(LinkStatus.Interrupted, FailureKind.Reset)
            secondTransport.deliver(2, "stale-bytes".encodeToByteArray())
            assertEquals(LinkStatus.Connecting, terminal.observe().value)

            thirdTransport.deliver(11, syncFrame(offset = 20L, payload = "live-3".encodeToByteArray()))
            assertEquals(LinkStatus.Live, terminal.observe().value)
            assertEquals("live-3", terminal.frame.value.text().trimEnd())
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun keyWriteFailureTransitionsToInterruptedAndClosesCleanly() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val recorder = LinkRecorder { 1_000L }
        recorder.start()
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, recorder = recorder)
        try {
            backend.failNextKey = true
            terminal.key(TerminalKey.Enter, KeyModifiers())

            assertEquals(LinkStatus.Interrupted, terminal.observe().value)
            assertTrue("Transport must be closed after key() write failure", transport.closed)
            assertTrue(
                "Recorder must log Interrupted · Write, got:\n${recorder.report()}",
                recorder.report().contains("Interrupted · Write"),
            )
            // Subsequent input on the closed terminal is a safe no-op.
            terminal.send("ignored".encodeToByteArray())
            terminal.key(TerminalKey.Enter, KeyModifiers())
            assertTrue(backend.sentBytes.isEmpty())
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun pathWarningTracksHostStatusClearsOnInboundTrafficAndIgnoresStaleSockets() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val recorder = LinkRecorder { 1_000L }
        recorder.start()
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, recorder = recorder)
        try {
            assertEquals(PathWarning.None, terminal.observePathWarning().value)

            transport.deliver(16, byteArrayOf(1))
            assertEquals(PathWarning.SlowReply, terminal.observePathWarning().value)
            transport.deliver(16, byteArrayOf(2))
            assertEquals(PathWarning.Stalled, terminal.observePathWarning().value)
            transport.deliver(16, byteArrayOf(0))
            assertEquals(PathWarning.None, terminal.observePathWarning().value)

            // Coalesced stalled status (3) maps to Stalled; repeated statuses do not log spam.
            transport.deliver(16, byteArrayOf(1))
            transport.deliver(16, byteArrayOf(3))
            assertEquals(PathWarning.Stalled, terminal.observePathWarning().value)
            transport.deliver(16, byteArrayOf(3))

            // Malformed or unknown advisory payloads never drop the session.
            transport.deliver(16, byteArrayOf())
            transport.deliver(16, byteArrayOf(9))
            assertEquals(PathWarning.Stalled, terminal.observePathWarning().value)
            assertEquals(LinkStatus.Live, terminal.observe().value)

            // Renewed inbound traffic clears the warning.
            transport.deliver(2, "fresh".encodeToByteArray())
            assertEquals(PathWarning.None, terminal.observePathWarning().value)
            assertEquals(LinkStatus.Live, terminal.observe().value)

            val report = recorder.report()
            for (event in listOf("PathSlow", "PathStalled", "PathCoalesced", "PathCleared", "InboundResumed")) {
                assertTrue("Expected $event in report:\n$report", report.contains(event))
            }
            assertEquals(1, report.lines().count { it.contains("PathStalled") })
            assertEquals(1, report.lines().count { it.contains("PathCoalesced") })
            assertEquals(1, report.lines().count { it.contains("InboundResumed") })

            // Stale socket frames after reattach are ignored for state and recorder.
            val next = FakeTransport()
            terminal.start(access, host, remote, create = false, transport = next)
            next.deliver(11, syncFrame(offset = 50L, payload = "next".encodeToByteArray()))
            next.deliver(16, byteArrayOf(2))
            assertEquals(PathWarning.Stalled, terminal.observePathWarning().value)
            transport.deliver(16, byteArrayOf(0))
            assertEquals(PathWarning.Stalled, terminal.observePathWarning().value)
            transport.deliver(17, ByteBuffer.allocate(8).putInt(55).putInt(3000).array())
            assertFalse(recorder.report().contains("rtt=55ms"))
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun pingSentTagParsesRttAndDeadlineFlushesPendingAndNeverDrops() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val recorder = LinkRecorder { 1_000L }
        recorder.start()
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, recorder = recorder, initialOffset = 100L)
        try {
            nowNanos.addAndGet(1_000_000L)
            transport.deliver(2, "pending".encodeToByteArray())
            transport.deliver(17, ByteBuffer.allocate(8).putInt(42).putInt(3000).array())
            assertEquals(107L, terminal.observeMetrics().value.local)
            assertTrue(recorder.report().contains("PingSent rtt=42ms deadline=3000ms"))

            nowNanos.addAndGet(1_000_000L)
            transport.deliver(17, ByteBuffer.allocate(8).putInt(0).putInt(6000).array())
            assertTrue(recorder.report().contains("PingSent rtt=unknown deadline=6000ms"))

            // Unsigned u32 values above 65535 decode correctly.
            transport.deliver(17, byteArrayOf(0, 1, 0x11, 0x70, 0, 1, 0xb8.toByte(), 0x50))
            assertTrue(recorder.report().contains("PingSent rtt=70000ms deadline=112720ms"))

            // Short advisory payloads (under 8 bytes) are ignored without dropping or throwing.
            transport.deliver(17, byteArrayOf(1, 2))
            transport.deliver(17, byteArrayOf(0, 0, 0, 42))
            assertEquals(LinkStatus.Live, terminal.observe().value)
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun headFrameDoesNotClearPathWarningButDataDoes() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler)
        try {
            transport.deliver(16, byteArrayOf(2))
            assertEquals(PathWarning.Stalled, terminal.observePathWarning().value)

            // HEAD (tag 14) advances progress but is not inbound application traffic.
            transport.deliver(14, ByteBuffer.allocate(8).putLong(106L).array())
            assertEquals(PathWarning.Stalled, terminal.observePathWarning().value)

            // DATA (tag 2) is inbound traffic and clears the warning.
            transport.deliver(2, "fresh".encodeToByteArray())
            assertEquals(PathWarning.None, terminal.observePathWarning().value)
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun pathWarningClearedOnDropReattachAndClose() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler)
        try {
            transport.deliver(16, byteArrayOf(2))
            assertEquals(PathWarning.Stalled, terminal.observePathWarning().value)
            val next = FakeTransport()
            terminal.start(access, host, remote, create = false, transport = next)
            assertEquals(PathWarning.None, terminal.observePathWarning().value)
            next.deliver(11, syncFrame(offset = 60L, payload = "reattached".encodeToByteArray()))
            next.deliver(16, byteArrayOf(1))
            assertEquals(PathWarning.SlowReply, terminal.observePathWarning().value)
            terminal.close()
            assertEquals(PathWarning.None, terminal.observePathWarning().value)
        } finally {
            access.close()
        }

        run {
            val transport2 = FakeTransport()
            val (terminal2, access2) = openLiveTerminal(RecordingVtBackend(), transport2)
            try {
                transport2.deliver(16, byteArrayOf(1))
                assertEquals(PathWarning.SlowReply, terminal2.observePathWarning().value)
                transport2.droppedCb(LinkStatus.Interrupted, FailureKind.Reset)
                assertEquals(PathWarning.None, terminal2.observePathWarning().value)
            } finally {
                terminal2.close()
                access2.close()
            }
        }
    }

    @Test fun recorderStopRestartDropsStaleEchoBeforeNextKey() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val recorderMs = AtomicLong(1_000L)
        val recorder = LinkRecorder { recorderMs.get() }
        recorder.start()
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, recorder = recorder)
        try {
            terminal.send("a".encodeToByteArray())
            recorder.stop()
            recorder.start()
            recorderMs.set(1_010L)
            terminal.send("b".encodeToByteArray())
            recorderMs.set(1_030L)
            transport.deliver(2, "$ b".encodeToByteArray())
            val report = recorder.report()
            assertTrue("Expected only the new echo sample, got:\n$report", report.contains("Input to echo (n=1) p50=20ms"))
            assertFalse("Stopped session's pending echo must not record, got:\n$report", report.contains("n=2)"))
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun recorderClearRestartDropsStaleEchoBeforeNextKey() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val recorderMs = AtomicLong(1_000L)
        val recorder = LinkRecorder { recorderMs.get() }
        recorder.start()
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, recorder = recorder)
        try {
            terminal.send("a".encodeToByteArray())
            recorder.clear()
            recorder.start()
            recorderMs.set(1_010L)
            terminal.send("b".encodeToByteArray())
            recorderMs.set(1_030L)
            transport.deliver(2, "$ b".encodeToByteArray())
            val report = recorder.report()
            assertTrue("Expected only the new echo sample, got:\n$report", report.contains("Input to echo (n=1) p50=20ms"))
            assertFalse("Cleared session's pending echo must not record, got:\n$report", report.contains("n=2)"))
        } finally {
            terminal.close()
            access.close()
        }
    }

    @Test fun nonPrintableKeyAbandonsPendingEchoBeforeLaterOutput() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val scheduler = FakeScheduler(nowNanos)
        val recorder = LinkRecorder { 1_000L }
        recorder.start()
        val backend = RecordingVtBackend()
        val transport = FakeTransport()
        val (terminal, access) = openLiveTerminal(backend, transport, nowNanos, scheduler, recorder = recorder)
        try {
            // Pending printable input at column 2 ("$ " cursor).
            terminal.send("a".encodeToByteArray())
            terminal.key(TerminalKey.Enter, KeyModifiers())
            transport.deliver(2, "$ a".encodeToByteArray())
            assertFalse(
                "Key must abandon pending echo: ${recorder.report()}",
                recorder.report().contains("Input to echo"),
            )

            // A later printable keystroke still records and completes on its changed cell.
            terminal.send("b".encodeToByteArray())
            transport.deliver(2, "$ ab".encodeToByteArray())
            assertTrue(
                "Real echo after key: ${recorder.report()}",
                recorder.report().contains("Input to echo (n=1)"),
            )
        } finally {
            terminal.close()
            access.close()
        }
    }
}
