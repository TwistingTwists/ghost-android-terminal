package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.RESYNC_TIMEOUT_MS
import dev.local.ghostterm.core.Readiness
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.vt.LiveVt
import dev.local.ghostterm.vt.VtBackend
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PtyPumpTest {
    private val Long.ms: Long get() = this * 1_000_000L

    @Test
    fun pacerPublishesImmediatelyWhenIdleAndFlushesTwoChunkRedrawQuickly() {
        val pacer = FramePacer()
        assertEquals(-1, pacer.pollTimeoutMs(0L))

        // First chunk after idle publishes immediately (0 ms latency).
        assertTrue(pacer.onData(100L.ms))
        assertFalse(pacer.dirty)
        assertEquals(-1, pacer.pollTimeoutMs(100L.ms))

        // Second chunk 1 ms later is deferred with a 2 ms quiet-flush timeout.
        assertFalse(pacer.onData(101L.ms))
        assertTrue(pacer.dirty)
        assertEquals(2, pacer.pollTimeoutMs(101L.ms))
        assertFalse(pacer.shouldFlush(102L.ms))
        assertEquals(1, pacer.pollTimeoutMs(102L.ms))

        // Quiet for 2 ms -> trailing flush fires without waiting the full 16 ms frame interval.
        assertTrue(pacer.shouldFlush(103L.ms))
        assertFalse(pacer.dirty)
        assertEquals(-1, pacer.pollTimeoutMs(103L.ms))
    }

    @Test
    fun pacerCoalescesSustainedBurstTo60HzAndGuardsPeriodicEmitters() {
        val pacer = FramePacer()
        var publishes = 0
        var now = 0L

        // Continuous chunks every 500 us for 100 ms: never quiet for 2 ms -> ~60 Hz.
        repeat(200) {
            if (pacer.onData(now)) publishes += 1
            now += 500_000L
        }
        assertEquals(7, publishes) // 0, 16, 32, 48, 64, 80, 96 ms
        assertTrue(pacer.dirty)
        // Burst ends -> flushes 2 ms after the last chunk.
        assertTrue(pacer.shouldFlush(now + 2L.ms))
        assertFalse(pacer.dirty)

        // Adversarial 3 ms periodic emitter: only one quiet flush allowed per 16 ms window.
        val periodic = FramePacer()
        assertTrue(periodic.onData(0L))
        assertFalse(periodic.onData(3L.ms))
        assertTrue(periodic.shouldFlush(5L.ms)) // quiet flush #1 allowed
        assertFalse(periodic.onData(8L.ms))
        // 2 ms quiet at 10 ms must NOT trigger a second quiet flush inside the 16 ms window.
        assertFalse(periodic.shouldFlush(10L.ms))
        assertEquals(11, periodic.pollTimeoutMs(10L.ms))
        assertTrue(periodic.shouldFlush(21L.ms)) // 5 + 16 ms frame deadline
    }

    @Test
    fun pacerHandlesZeroAndNegativeInitialClocks() {
        val pacer = FramePacer()
        assertTrue(pacer.onData(-50L.ms))
        assertFalse(pacer.onData(-49L.ms))
        assertTrue(pacer.shouldFlush(-47L.ms))
        pacer.clear()
        assertFalse(pacer.dirty)
        assertEquals(-1, pacer.pollTimeoutMs(-47L.ms))
        // clear() resets back to Idle so the next chunk publishes immediately even 1 ms later.
        assertTrue(pacer.onData(-46L.ms))
        assertFalse(pacer.dirty)
    }

    @Test
    fun closeImmediatelyAfterStartWakesValidFdAndClosesWakeFdExactlyOnce() {
        repeat(20) { iteration ->
            val harness = FakePtyHarness(wakeFd = 40 + iteration)
            val exited = CountDownLatch(1)
            val shell = harness.openShell()

            shell.start { exited.countDown() }
            shell.close()
            shell.close() // repeated close must not double-wake or double-close

            assertTrue("Pump thread did not exit on iteration $iteration", exited.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(40 + iteration), harness.openedWakeFds)
            assertEquals(listOf(40 + iteration), harness.wokenWakeFds)
            assertEquals(listOf(40 + iteration), harness.closedWakeFds)
        }
    }

    @Test
    fun pasteAndSendNeverDeadlockWithPumpDrainOnEchoingPty() {
        val harness = FakePtyHarness()
        val writeEntered = CountDownLatch(1)
        val drainedEnough = CountDownLatch(3)
        val pasteWritten = AtomicBoolean(false)

        harness.onConsume = {
            drainedEnough.countDown()
            1
        }
        harness.onWriteFd = { _, bytes ->
            writeEntered.countDown()
            // Simulate an echoing PTY whose kernel input buffer is full until the pump drains
            // echoed output from master (which acquires PtyShell.lock + LiveVt monitor).
            assertTrue("Pump must drain concurrently while writeFd blocks", drainedEnough.await(5, TimeUnit.SECONDS))
            assertTrue(bytes.isNotEmpty())
            pasteWritten.set(true)
        }

        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }

        val pasteDone = CountDownLatch(1)
        val pasteResult = AtomicBoolean(false)
        val writer = Thread {
            pasteResult.set(shell.paste("echo hello".repeat(500)))
            pasteDone.countDown()
        }
        writer.start()

        assertTrue(writeEntered.await(5, TimeUnit.SECONDS))
        // Feed 3 readable events while writeFd is blocked; pump must drain without deadlocking.
        repeat(3) { harness.pushPoll(1) }

        assertTrue("paste() deadlocked with pump", pasteDone.await(5, TimeUnit.SECONDS))
        assertTrue(pasteResult.get())
        assertTrue(pasteWritten.get())

        shell.close()
        assertTrue(exited.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun closeStopsProcessAndWaitsForInFlightWriteBeforeReapingFd() {
        val harness = FakePtyHarness()
        val writeStarted = CountDownLatch(1)
        val stopSignaled = CountDownLatch(1)
        val writeFinished = AtomicBoolean(false)
        val reapedWhileWriting = AtomicBoolean(false)
        val reaped = CountDownLatch(1)

        harness.onStopProcess = { stopSignaled.countDown() }
        harness.onWriteFd = { _, _ ->
            writeStarted.countDown()
            // Block like poll(POLLOUT) until stopProcess kills the child and closes the slave PTY.
            assertTrue("stopProcess must signal child to wake blocked write", stopSignaled.await(5, TimeUnit.SECONDS))
            writeFinished.set(true)
            throw IOException("EIO after slave closed")
        }
        harness.onReap = { _, _, _ ->
            if (!writeFinished.get()) reapedWhileWriting.set(true)
            reaped.countDown()
            137
        }

        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }

        val writeFailed = CountDownLatch(1)
        Thread {
            try {
                shell.send(ByteArray(4096) { 0x41 })
            } catch (_: IOException) {
                writeFailed.countDown()
            }
        }.start()

        assertTrue(writeStarted.await(5, TimeUnit.SECONDS))
        shell.close()

        assertTrue(writeFailed.await(5, TimeUnit.SECONDS))
        assertTrue(reaped.await(5, TimeUnit.SECONDS))
        assertTrue(exited.await(5, TimeUnit.SECONDS))
        assertFalse("reap() closed fd while writeFd() was still using it", reapedWhileWriting.get())
    }

    @Test
    fun closeBeforeStartStillWaitsForInFlightSendBeforeReapingFd() {
        val harness = FakePtyHarness()
        val writeStarted = CountDownLatch(1)
        val stopSignaled = CountDownLatch(1)
        val writeFinished = AtomicBoolean(false)
        val reapedWhileWriting = AtomicBoolean(false)

        harness.onStopProcess = { stopSignaled.countDown() }
        harness.onWriteFd = { _, _ ->
            writeStarted.countDown()
            assertTrue(stopSignaled.await(5, TimeUnit.SECONDS))
            writeFinished.set(true)
        }
        harness.onReap = { _, _, _ ->
            if (!writeFinished.get()) reapedWhileWriting.set(true)
            0
        }

        val shell = harness.openShell()
        val sendDone = CountDownLatch(1)
        Thread {
            shell.send(byteArrayOf(0x61))
            sendDone.countDown()
        }.start()

        assertTrue(writeStarted.await(5, TimeUnit.SECONDS))
        shell.close()
        assertTrue(sendDone.await(5, TimeUnit.SECONDS))
        assertFalse("reap() closed fd before Created-phase send() finished", reapedWhileWriting.get())
    }

    @Test
    fun eofFlushesSuppressedDirtyFrameAndDoesNotDropFinalOutput() {
        val harness = FakePtyHarness()
        val step = AtomicInteger(0)
        val secondChunkConsumed = CountDownLatch(1)

        harness.onConsume = {
            when (step.getAndIncrement()) {
                0 -> 1 // chunk 0 publishes immediately
                1 -> {
                    harness.advanceMs(1) // 1 ms after chunk 0 -> suppressed as dirty
                    secondChunkConsumed.countDown()
                    1
                }
                else -> -1 // EOF immediately after suppressed chunk
            }
        }

        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }
        val framesAfterStart = shell.frames

        harness.pushPoll(1) // chunk 0 publishes immediately
        harness.pushPoll(1) // chunk 1 suppressed as dirty
        assertTrue(secondChunkConsumed.await(5, TimeUnit.SECONDS))
        assertEquals(framesAfterStart + 1, shell.frames)
        harness.pushPoll(1) // hits EOF -> must publish suppressed chunk 1 before exiting

        assertTrue(exited.await(5, TimeUnit.SECONDS))
        assertEquals(framesAfterStart + 2, shell.frames)
    }

    @Test
    fun sustainedConsumeMoreBurstYieldsLockForResizeAndCoalescesPublishes() {
        val harness = FakePtyHarness()
        val sliceIndex = AtomicInteger(0)
        val midBurst = CountDownLatch(1)
        val resizeCompleted = AtomicBoolean(false)
        val postResizeSlices = AtomicInteger(0)

        harness.onConsume = {
            val idx = sliceIndex.getAndIncrement()
            if (idx == 8) midBurst.countDown()
            if (!resizeCompleted.get()) {
                // Keep streaming CONSUME_MORE until resize() acquires lock between slices.
                2
            } else {
                // After resize succeeds, run 64 more 1 ms slices to verify 60 Hz frame pacing.
                harness.advanceMs(1)
                val n = postResizeSlices.getAndIncrement()
                when {
                    n < 63 -> 2 // CONSUME_MORE: skip poll, yield lock, keep draining
                    n == 63 -> 1 // drained to EAGAIN
                    else -> -1
                }
            }
        }

        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }
        val startFrames = shell.frames

        // Only ONE poll event needed to kick off the entire CONSUME_MORE burst!
        harness.pushPoll(1)
        assertTrue(midBurst.await(5, TimeUnit.SECONDS))
        shell.resize(Grid(100, 30))
        resizeCompleted.set(true)

        // Wait until the pump returns to poll after the burst drains, then send EOF.
        harness.awaitPollCount(2)
        harness.pushPoll(-1)
        assertTrue(exited.await(5, TimeUnit.SECONDS))

        // 64 ms burst must publish ~5-7 frames (resize + ~4 paced + eof), never 64+.
        val publishedDuringBurst = shell.frames - startFrames
        assertTrue("Expected coalesced frames (<= 10), got $publishedDuringBurst", publishedDuringBurst <= 10)
        assertTrue("Expected at least 3 publishes across 64 ms burst, got $publishedDuringBurst", publishedDuringBurst >= 3)
    }

    @Test
    fun twoChunkInteractiveRedrawFlushesViaShortQuietTimeoutNotSixteenMsSleep() {
        val harness = FakePtyHarness()
        val consumed = AtomicInteger(0)
        harness.onConsume = {
            when (consumed.getAndIncrement()) {
                0 -> 1 // chunk 1 at t = 20 ms after start -> publishes immediately
                1 -> 1 // chunk 2 at t = 21 ms -> dirty, requests 2 ms quiet timeout
                else -> -1
            }
        }

        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }
        val afterStart = shell.frames

        // Chunk 1 arrives after an idle gap -> publishes immediately, then returns to infinite poll.
        harness.advanceMs(20)
        harness.pushPoll(1)
        assertEquals(-1, harness.nextPollTimeout()) // initial poll
        assertEquals(-1, harness.nextPollTimeout()) // back to idle poll after immediate publish
        assertEquals(afterStart + 1, shell.frames)

        // Chunk 2 arrives 1 ms later -> suppressed as dirty, pump asks for 2 ms quiet timeout.
        harness.advanceMs(1)
        harness.pushPoll(1)
        assertEquals(2, harness.nextPollTimeout())
        assertEquals(afterStart + 1, shell.frames)

        // 2 ms of quiet passes -> timeout (ready = 0) flushes chunk 2 immediately and returns to idle.
        harness.advanceMs(2)
        harness.pushPoll(0)
        assertEquals(-1, harness.nextPollTimeout())
        assertEquals(afterStart + 2, shell.frames)

        shell.close()
        assertTrue(exited.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun naturalChildExitWhileSendInFlightWaitsBeforeReapingFdAndDropsLaterInput() {
        val harness = FakePtyHarness()
        val writeStarted = CountDownLatch(1)
        val allowWriteFinish = CountDownLatch(1)
        val writeFinished = AtomicBoolean(false)
        val reapedWhileWriting = AtomicBoolean(false)
        val reaped = CountDownLatch(1)

        harness.onConsume = { -1 } // child exits naturally (EOF)
        harness.onWriteFd = { _, _ ->
            writeStarted.countDown()
            assertTrue(allowWriteFinish.await(5, TimeUnit.SECONDS))
            writeFinished.set(true)
        }
        harness.onReap = { _, _, _ ->
            if (!writeFinished.get()) reapedWhileWriting.set(true)
            reaped.countDown()
            0
        }

        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }

        val sendDone = CountDownLatch(1)
        Thread {
            shell.send(byteArrayOf(0x61))
            sendDone.countDown()
        }.start()

        assertTrue(writeStarted.await(5, TimeUnit.SECONDS))
        // Trigger EOF while send() is still inside writeFd().
        harness.pushPoll(1)
        // Release writeFd() and confirm reap() ran only after writeFd() returned.
        allowWriteFinish.countDown()
        assertTrue(sendDone.await(5, TimeUnit.SECONDS))
        assertTrue(reaped.await(5, TimeUnit.SECONDS))
        assertTrue(exited.await(5, TimeUnit.SECONDS))
        assertFalse("reap() closed fd while natural-exit send() was in flight", reapedWhileWriting.get())

        // After natural exit, send() is a silent no-op and paste() returns false without calling writeFd.
        val lateWrite = AtomicBoolean(false)
        harness.onWriteFd = { _, _ -> lateWrite.set(true) }
        shell.send(byteArrayOf(0x62))
        assertFalse(shell.paste("late"))
        assertFalse(lateWrite.get())
    }

    @Test
    fun revealSettlesOnPromptOrQuietAndDoesNotPublishDeadChildOutput() {
        val harness = FakePtyHarness()
        val promptEvents = AtomicInteger(0)
        harness.onEvents = { promptEvents.getAndSet(0) }
        harness.onConsume = { 1 }

        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }

        // 1. Prompt mark settles immediately with Readiness.Event.
        val resyncResult = arrayOfNulls<dev.local.ghostterm.core.Resync>(1)
        val resyncDone = CountDownLatch(1)
        Thread {
            resyncResult[0] = shell.resync()
            resyncDone.countDown()
        }.start()

        harness.awaitWake()
        harness.advanceMs(5)
        promptEvents.set(Native.Prompt)
        harness.pushPoll(1)

        assertTrue(resyncDone.await(5, TimeUnit.SECONDS))
        assertEquals(Readiness.Event, resyncResult[0]?.ready)

        // 2. Quiet window settles with Readiness.Idle after 50 ms.
        val consumedQuietChunk = CountDownLatch(1)
        harness.onConsume = {
            consumedQuietChunk.countDown()
            1
        }
        val idleDone = CountDownLatch(1)
        val idleResult = arrayOfNulls<dev.local.ghostterm.core.Resync>(1)
        Thread {
            idleResult[0] = shell.resync()
            idleDone.countDown()
        }.start()

        harness.awaitWake()
        harness.awaitPollWithTimeout(33)
        harness.advanceMs(5)
        harness.pushPoll(1) // chunk arrived, no prompt
        assertTrue(consumedQuietChunk.await(5, TimeUnit.SECONDS))
        harness.awaitPollWithTimeout(33)
        harness.advanceMs(55)
        harness.pushPoll(0) // timeout -> settle(now) sees >= 50 ms quiet

        assertTrue(idleDone.await(5, TimeUnit.SECONDS))
        assertEquals(Readiness.Idle, idleResult[0]?.ready)

        // 3. Held screen + dead child during reveal does NOT publish error text.
        shell.hold()
        val framesWhileHeld = shell.frames
        harness.onConsume = { -1 }
        val deadDone = CountDownLatch(1)
        Thread {
            shell.resync()
            deadDone.countDown()
        }.start()
        harness.awaitWake()
        harness.pushPoll(1) // consume returns -1 (EOF) while revealing
        assertTrue(exited.await(5, TimeUnit.SECONDS))
        assertTrue(deadDone.await(5, TimeUnit.SECONDS))
        assertEquals(framesWhileHeld, shell.frames)
    }

    @Test
    fun pasteRejectsOversizeAndDroppedWriteReleasesWriteLock() {
        val harness = FakePtyHarness()
        val written = CopyOnWriteArrayList<ByteArray>()
        val failFirst = AtomicBoolean(true)
        harness.onWriteFd = { _, bytes ->
            if (failFirst.compareAndSet(true, false)) throw IOException("broken pipe")
            written += bytes
        }

        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }

        assertThrows(IllegalArgumentException::class.java) { shell.send(ByteArray(65_537)) }
        assertThrows(IllegalArgumentException::class.java) { shell.paste("x".repeat(65_537)) }

        // First write fails with IOException -> writeLock must be released so next write succeeds.
        assertThrows(IOException::class.java) { shell.send(byteArrayOf(1, 2, 3)) }
        shell.send(byteArrayOf(4, 5, 6))
        assertEquals(1, written.size)
        assertArrayEquals(byteArrayOf(4, 5, 6), written.single())

        shell.close()
        assertTrue(exited.await(5, TimeUnit.SECONDS))
        assertFalse(shell.paste("after close"))
        assertThrows(IllegalStateException::class.java) { shell.send(byteArrayOf(7)) }
    }

    @Test
    fun anExitedChildsDescriptorLeavesTheEngineBeforeItIsReaped() {
        val harness = FakePtyHarness()
        val order = CopyOnWriteArrayList<String>()
        harness.onConsume = { -1 }
        harness.onAttach = { fd -> order += "attach $fd" }
        harness.onReap = { fd, _, _ -> order += "reap $fd"; 0 }
        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }
        harness.pushPoll(1)
        assertTrue(exited.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("attach -1", "reap 10"), order)
        val last = shell.frame.value
        shell.repaint()
        assertTrue("an ended session still changes colour", shell.frame.value !== last)
        shell.close()
    }

    @Test
    fun repaintNeverRevealsAHeldFrameOrDelaysTheFirstOutput() {
        val harness = FakePtyHarness()
        harness.onConsume = { 1 }
        val shell = harness.openShell()
        val exited = CountDownLatch(1)
        shell.start { exited.countDown() }
        harness.nextPollTimeout()
        shell.repaint()
        val repainted = shell.frames
        harness.pushPoll(1)
        harness.nextPollTimeout()
        assertEquals("first output must not wait for the pacer", repainted + 1, shell.frames)
        shell.hold()
        shell.repaint()
        assertEquals(repainted + 1, shell.frames)
        shell.close()
        assertTrue(exited.await(5, TimeUnit.SECONDS))
    }

    private class FakePtyHarness(private val wakeFd: Int = 99) {
        private val nowNs = AtomicLong(1_000_000_000L)
        private val pollEvents = LinkedBlockingQueue<Int>()
        private val wakeSignals = LinkedBlockingQueue<Unit>()
        private val timeoutsSeen = LinkedBlockingQueue<Int>()
        val openedWakeFds = CopyOnWriteArrayList<Int>()
        val wokenWakeFds = CopyOnWriteArrayList<Int>()
        val closedWakeFds = CopyOnWriteArrayList<Int>()

        @Volatile var onConsume: () -> Int = { 0 }
        @Volatile var onEvents: () -> Int = { 0 }
        @Volatile var onAttach: (Int) -> Unit = {}
        @Volatile var onWriteFd: (Int, ByteArray) -> Unit = { _, _ -> }
        @Volatile var onStopProcess: (Int) -> Unit = {}
        @Volatile var onReap: (Int, Int, Boolean) -> Int = { _, _, _ -> 0 }

        fun advanceMs(ms: Long) {
            nowNs.addAndGet(ms * 1_000_000L)
        }

        fun pushPoll(result: Int) {
            pollEvents.put(result)
        }

        fun awaitWake() {
            assertTrue("Timed out waiting for wakePump", wakeSignals.poll(5, TimeUnit.SECONDS) != null)
        }

        fun nextPollTimeout(): Int {
            val seen = timeoutsSeen.poll(5, TimeUnit.SECONDS)
            assertTrue("Timed out waiting for poll()", seen != null)
            return seen!!
        }

        fun awaitPollCount(expected: Int) {
            repeat(expected) { nextPollTimeout() }
        }

        fun awaitPollWithTimeout(expectedTimeoutMs: Int) {
            repeat(100) {
                if (nextPollTimeout() == expectedTimeoutMs) return
            }
            error("Did not observe poll timeout $expectedTimeoutMs")
        }

        private val vtBackend = object : VtBackend {
            private var nextHandle = 1L
            private var generation = 0L
            override fun create(fd: Int, columns: Int, rows: Int): Long = nextHandle++
            override fun destroy(handle: Long) {}
            override fun attach(handle: Long, fd: Int) = onAttach(fd)
            override fun consume(handle: Long): Int = onConsume()
            override fun feed(handle: Long, bytes: ByteArray) {}
            override fun send(handle: Long, bytes: ByteArray) { error("PtyShell must use PtyIo.writeFd, not VtBackend.send") }
            override fun key(handle: Long, key: TerminalKey, modifiers: KeyModifiers) {}
            override fun bracketedPaste(handle: Long): Boolean = true
            override fun resize(handle: Long, grid: Grid) {}
            override fun scroll(handle: Long, lines: Int) {}
            override fun scrollInput(handle: Long, lines: Int, x: Float, y: Float): Boolean = false
            override fun tapInput(handle: Long, x: Float, y: Float, modifiers: KeyModifiers): Boolean = false
            override fun selectCell(handle: Long, column: Int, row: Int, edit: SelectionEdit): Boolean = false
            override fun selectRange(handle: Long, range: CellRange): Boolean = false
            override fun selectionText(handle: Long): String? = null
            override fun frame(handle: Long): Frame {
                val gen = ++generation
                return Frame(listOf(listOf(Cell("f$gen", 0, 0, 0, 1))), 0, null)
            }
            override fun events(handle: Long): Int = onEvents()
            override fun resync(handle: Long): Int = Native.ResetModes or Native.Repainted
            override fun counters(handle: Long): LongArray = longArrayOf(10, 10)
            override fun primary(handle: Long): Boolean = true
            override fun history(handle: Long, before: Boolean): List<String> = emptyList()
            override fun redraw(handle: Long) {}
        }

        private val io = object : PtyIo {
            override fun spawn(command: SessionCommand, grid: Grid): Pair<Int, Int> = 11 to 222
            override fun openWakeFd(): Int = wakeFd.also { openedWakeFds += it }
            override fun wakePump(wakeFd: Int) {
                wokenWakeFds += wakeFd
                wakeSignals.offer(Unit)
                pollEvents.offer(0)
            }
            override fun closeWakeFd(wakeFd: Int) {
                closedWakeFds += wakeFd
            }
            override fun pump(master: Int, wakeFd: Int, timeoutMs: Int): Int {
                timeoutsSeen.offer(timeoutMs)
                return pollEvents.take()
            }
            override fun writeFd(fd: Int, bytes: ByteArray) = onWriteFd(fd, bytes)
            override fun stopProcess(pid: Int) = onStopProcess(pid)
            override fun reap(fd: Int, pid: Int, stop: Boolean): Int = onReap(fd, pid, stop)
            override fun nanoTime(): Long = nowNs.get()
            override fun encodePaste(bytes: ByteArray, bracketed: Boolean): ByteArray =
                if (!bracketed) bytes else "\u001b[200~".encodeToByteArray() + bytes + "\u001b[201~".encodeToByteArray()
        }

        fun openShell(): PtyShell {
            val grid = Grid(80, 24)
            return PtyShell(
                command = SessionCommand(listOf("/bin/sh"), emptyMap()),
                fd = 10,
                pid = 111,
                vt = LiveVt.open(10, grid, vtBackend),
                grid = grid,
                io = io,
            )
        }
    }
}
