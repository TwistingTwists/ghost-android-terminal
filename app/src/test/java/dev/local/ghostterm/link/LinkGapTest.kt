package dev.local.ghostterm.link

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.CommittedSync
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkProgress
import dev.local.ghostterm.link.transport.ResumeScreen
import dev.local.ghostterm.link.transport.SyncHeader
import dev.local.ghostterm.ui.link.linkGapCandidate
import dev.local.ghostterm.ui.notices.NoticePresentationSlot
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import dev.local.ghostterm.ui.terminal.SessionWork
import dev.local.ghostterm.vt.DetachedVt
import dev.local.ghostterm.vt.VtBackend
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkGapTest {
    private val genA = "A".repeat(43)
    private val genB = "B".repeat(43)

    private class FakeVtBackend : VtBackend {
        private var next = 0L
        override fun create(fd: Int, columns: Int, rows: Int): Long = ++next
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
        override fun frame(handle: Long): Frame? = null
        override fun events(handle: Long): Int = 0
        override fun resync(handle: Long): Int = 0
        override fun counters(handle: Long): LongArray = LongArray(2)
        override fun primary(handle: Long): Boolean = true
        override fun history(handle: Long, before: Boolean): List<String> = emptyList()
        override fun redraw(handle: Long) {}
    }

    private class ScheduledTask(val delayMs: Long, val task: () -> Unit, var cancelled: Boolean = false)

    private class FakeScheduler : NoticeScheduler {
        val tasks = mutableListOf<ScheduledTask>()
        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable {
            val entry = ScheduledTask(delayMs, task)
            tasks += entry
            return AutoCloseable { entry.cancelled = true }
        }

        fun fireLatest() {
            val entry = tasks.lastOrNull { !it.cancelled } ?: return
            entry.task()
        }
    }

    private inner class Harness : AutoCloseable {
        val tempDir: File = Files.createTempDirectory("link-gap-test").toFile()
        val nowMs = AtomicLong(1_000L)
        val scheduler = FakeScheduler()
        val scope = CoroutineScope(SupervisorJob())
        val access = LinkAccess(ByteArray(32) { 7 })
        val vault = Vault(tempDir)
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
            clock = { nowMs.get() },
            gapClock = { nowMs.get() },
            gapScheduler = scheduler,
            startTerminal = { _, _, _, _, _ -> },
        )

        fun commit(flags: Int, offset: Long, generation: String = genA, terminal: RemoteTerminal = connection.session): CommittedSync {
            val progress = LinkProgress(null) { cols, rows -> DetachedVt.create(cols, rows, FakeVtBackend()) }
            val incoming = progress.prepare(11, syncFrame(flags, offset, generation))
            val committed = checkNotNull(progress.replayed())
            incoming.engine.close()
            connection.acceptCommittedSync(terminal, committed)
            return committed
        }

        fun drainNotices(): List<LinkGapNotice> {
            val seen = mutableListOf<LinkGapNotice>()
            while (true) {
                val head = connection.observeGap().value ?: break
                seen += head.value
                connection.dismissGap(head.id)
            }
            return seen
        }

        override fun close() {
            connection.close()
            work.close()
            access.close()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    private fun syncFrame(
        flags: Int,
        offset: Long,
        generation: String = genA,
        cols: Short = 80,
        rows: Short = 24,
        payload: ByteArray = byteArrayOf(),
    ): ByteArray = ByteBuffer.allocate(SyncHeader.SIZE + payload.size)
        .put(flags.toByte())
        .putLong(offset)
        .put(generation.encodeToByteArray())
        .putShort(cols)
        .putShort(rows)
        .put(payload)
        .array()

    @Test fun abortedReplayLeavesMetricsAndUnreadUnchanged() {
        Harness().use { harness ->
            val backend = FakeVtBackend()
            val resume = ResumeScreen()
            val progress = LinkProgress(resume) { cols, rows -> DetachedVt.create(cols, rows, backend) }

            // Initial clean commit populates metrics and clears unread.
            val initial = progress.prepare(11, syncFrame(flags = 0, offset = 10L, generation = genA))
            val committed = progress.replayed()
            assertEquals(CommittedSync(genA, 10L, 0), committed)
            val before = progress.observeMetrics().value
            assertFalse(before.gap)
            assertEquals(10L, before.local)
            assertEquals(10L, before.server)
            assertEquals("Full screen", before.sync)
            assertFalse(progress.observeUnread().value)

            // Abort a gap-flagged full refresh: metrics and unread must remain untouched.
            val abortedGap = progress.prepare(11, syncFrame(flags = 0x03, offset = 99L, generation = genB))
            assertEquals(before, progress.observeMetrics().value)
            assertFalse(progress.observeUnread().value)
            progress.abortReplay()
            abortedGap.engine.close()
            assertEquals(before, progress.observeMetrics().value)
            assertFalse(progress.observeUnread().value)

            // Abort a legacy tag-4 refresh while Live: sync mode stays untouched.
            val legacyBytes = ByteBuffer.allocate(4).putShort(80).putShort(24).array()
            val abortedLegacy = progress.prepare(4, legacyBytes)
            assertEquals(before.sync, progress.observeMetrics().value.sync)
            progress.abortReplay()
            abortedLegacy.engine.close()
            assertEquals(before.sync, progress.observeMetrics().value.sync)

            // Park and abort a delta with unread payload: unread must stay false.
            val live = initial.engine.attach(3)
            assertTrue(progress.park(live, Grid(80, 24)))
            val deltaProgress = LinkProgress(resume) { cols, rows -> DetachedVt.create(cols, rows, backend) }
            val abortedDelta = deltaProgress.prepare(
                12,
                syncFrame(flags = 0x02, offset = 12L, generation = genA, payload = byteArrayOf(1, 2)),
            )
            assertFalse(deltaProgress.observeMetrics().value.gap)
            assertFalse(deltaProgress.observeUnread().value)
            deltaProgress.abortReplay()
            abortedDelta.engine.close()
            assertFalse(deltaProgress.observeMetrics().value.gap)
            assertFalse(deltaProgress.observeUnread().value)

            // Commit a legacy tag-4 refresh: updates sync label and returns null metadata.
            val legacyProgress = LinkProgress(null) { cols, rows -> DetachedVt.create(cols, rows, backend) }
            val legacy = legacyProgress.prepare(4, legacyBytes)
            assertEquals("Connecting", legacyProgress.observeMetrics().value.sync)
            assertNull(legacyProgress.replayed())
            assertEquals("Full screen · legacy host", legacyProgress.observeMetrics().value.sync)
            legacy.engine.close()

            // Nothing was emitted to LinkConnection throughout aborted replays.
            assertNull(harness.connection.observeGap().value)
        }
    }

    @Test fun repeatedTruncationAtSameCursorEmitsOnce() {
        Harness().use { harness ->
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 100L)
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 100L)
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED or 0x04, offset = 100L)

            assertEquals(
                listOf(LinkGapNotice(cursorLost = false, truncated = true)),
                harness.drainNotices(),
            )
        }
    }

    @Test fun bothBitsEmitOneWarningAndSuppressTruncationOnlyRefreshAtSameCursor() {
        Harness().use { harness ->
            harness.commit(flags = SyncHeader.FLAG_GAP_MASK, offset = 200L)
            // Follow-up truncation-only refresh at exact same (generation, offset) is suppressed.
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 200L)

            assertEquals(
                listOf(LinkGapNotice(cursorLost = true, truncated = true)),
                harness.drainNotices(),
            )
        }
    }

    @Test fun cleanCommitResetsSuppressionAtSameCursor() {
        Harness().use { harness ->
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 50L)
            harness.commit(flags = 0, offset = 50L)
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 50L)

            assertEquals(
                listOf(
                    LinkGapNotice(cursorLost = false, truncated = true),
                    LinkGapNotice(cursorLost = false, truncated = true),
                ),
                harness.drainNotices(),
            )
        }
    }

    @Test fun changedOffsetOrGenerationWithTruncationEmitsNewWarning() {
        Harness().use { harness ->
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 10L, generation = genA)
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 20L, generation = genA)
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 20L, generation = genB)

            assertEquals(
                listOf(
                    LinkGapNotice(cursorLost = false, truncated = true),
                    LinkGapNotice(cursorLost = false, truncated = true),
                    LinkGapNotice(cursorLost = false, truncated = true),
                ),
                harness.drainNotices(),
            )
        }
    }

    @Test fun consecutiveCursorLossesAtUnchangedGenerationEachEmitNewEpisode() {
        Harness().use { harness ->
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 40L, generation = genA)
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 40L, generation = genA)

            assertEquals(
                listOf(
                    LinkGapNotice(cursorLost = true, truncated = false),
                    LinkGapNotice(cursorLost = true, truncated = false),
                ),
                harness.drainNotices(),
            )
        }
    }

    @Test fun cursorLossOnlyDoesNotSuppressFollowingTruncationAtSameCursor() {
        Harness().use { harness ->
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 40L, generation = genA)
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 40L, generation = genA)

            assertEquals(
                listOf(
                    LinkGapNotice(cursorLost = true, truncated = false),
                    LinkGapNotice(cursorLost = false, truncated = true),
                ),
                harness.drainNotices(),
            )
        }
    }

    @Test fun dismissalDoesNotResetSuppression() {
        Harness().use { harness ->
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 75L)
            val first = checkNotNull(harness.connection.observeGap().value)
            harness.connection.dismissGap(first.id)
            assertNull(harness.connection.observeGap().value)

            // Same (generation, offset) truncation refresh after dismissal must stay suppressed.
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 75L)
            assertNull(harness.connection.observeGap().value)
        }
    }

    @Test fun staleTerminalDeliveryAfterReconnectIsIgnoredAndSuppressionPersists() {
        Harness().use { harness ->
            val oldTerminal = harness.connection.session
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 88L, terminal = oldTerminal)
            val first = checkNotNull(harness.connection.observeGap().value)
            harness.connection.dismissGap(first.id)

            // Move old terminal off Connecting so retry() performs a real reconnect().
            oldTerminal.offline()
            harness.connection.retry()
            val newTerminal = harness.connection.session
            assertNotSame(oldTerminal, newTerminal)

            // Late callback from superseded terminal must be ignored even for cursor loss.
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 99L, terminal = oldTerminal)
            assertNull(harness.connection.observeGap().value)

            // Identical truncation replay on the new terminal remains suppressed across reconnect.
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 88L, terminal = newTerminal)
            assertNull(harness.connection.observeGap().value)

            // A new gap episode on the active terminal is accepted.
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 95L, terminal = newTerminal)
            assertEquals(
                listOf(LinkGapNotice(cursorLost = false, truncated = true)),
                harness.drainNotices(),
            )
        }
    }

    @Test fun gapQueueUsesInjectedClockAndSchedulerAndCloseClearsState() {
        Harness().use { harness ->
            harness.nowMs.set(5_000L)
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 1L)
            val head = checkNotNull(harness.connection.observeGap().value)
            assertEquals(5_000L, head.admittedAtMs)
            assertEquals(6_000L, head.remainingMs)

            val token = PresentationToken.next()
            assertTrue(harness.connection.presentGap(head.id, token))
            assertEquals(1, harness.scheduler.tasks.size)
            assertEquals(6_000L, harness.scheduler.tasks.single().delayMs)

            // Pause after 2,500 ms visible time -> 3,500 ms remains.
            harness.nowMs.set(7_500L)
            harness.connection.hideGap(token)
            val paused = checkNotNull(harness.connection.observeGap().value)
            assertEquals(3_500L, paused.remainingMs)
            assertTrue(harness.scheduler.tasks.single().cancelled)

            // Resume schedules remaining 3,500 ms and expiry clears the receipt.
            val token2 = PresentationToken.next()
            assertTrue(harness.connection.presentGap(head.id, token2))
            assertEquals(3_500L, harness.scheduler.tasks.last().delayMs)
            harness.scheduler.fireLatest()
            assertNull(harness.connection.observeGap().value)

            // Closing clears pending state and rejects late deliveries from old active terminal.
            val terminal = harness.connection.session
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 2L)
            assertNotNull(harness.connection.observeGap().value)
            harness.connection.close()
            assertNull(harness.connection.observeGap().value)
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 3L, terminal = terminal)
            assertNull(harness.connection.observeGap().value)
        }
    }

    @Test fun concurrentAcceptCommittedSyncVsReconnectAndCloseNeverThrowsOrLeaksPostClose() {
        val failure = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(2)
        try {
            Harness().use { harness ->
                val iterations = 200
                val ready = CountDownLatch(2)
                val done = CountDownLatch(2)
                val offset = AtomicLong(0L)
                val accepted = AtomicInteger(0)
                val sawSameSession = AtomicBoolean(false)

                pool.execute {
                    ready.countDown()
                    ready.await()
                    try {
                        for (i in 0 until iterations) {
                            val current = harness.connection.session
                            harness.connection.acceptCommittedSync(
                                current,
                                CommittedSync(genA, offset.incrementAndGet(), SyncHeader.FLAG_CURSOR_LOST),
                            )
                            accepted.incrementAndGet()
                        }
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
                        for (i in 0 until 20) {
                            val current = harness.connection.session
                            current.offline()
                            harness.connection.retry()
                            if (current === harness.connection.session) {
                                sawSameSession.set(true)
                            }
                        }
                        harness.connection.close()
                    } catch (error: Exception) {
                        failure.compareAndSet(null, error)
                    } finally {
                        done.countDown()
                    }
                }

                assertTrue(done.await(10, TimeUnit.SECONDS))
                assertNull(failure.get())
                assertFalse(sawSameSession.get())
                assertNull(harness.connection.observeGap().value)
                assertTrue(accepted.get() > 0)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun linkGapCandidateMapsAllThreeGapBitCombinationsAndNullReceipt() {
        Harness().use { harness ->
            assertNull(linkGapCandidate(null, harness.host.id, harness.connection))

            harness.nowMs.set(2_000L)
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 10L)
            val cursorReceipt = checkNotNull(harness.connection.observeGap().value)
            val cursorCandidate = checkNotNull(linkGapCandidate(cursorReceipt, harness.host.id, harness.connection))
            assertEquals(NoticeSourceOrder.GAP, cursorCandidate.source)
            assertEquals(NoticeTone.Warning, cursorCandidate.tone)
            assertEquals(harness.host.id, cursorCandidate.hostId)
            assertEquals(2_000L, cursorCandidate.admittedAtMs)
            assertEquals("Earlier output may be missing", cursorCandidate.text)
            assertEquals("Cursor expired or session changed", cursorCandidate.detail)
            cursorCandidate.dismiss()

            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 20L)
            val truncReceipt = checkNotNull(harness.connection.observeGap().value)
            val truncCandidate = checkNotNull(linkGapCandidate(truncReceipt, harness.host.id, harness.connection))
            assertEquals("History truncated", truncCandidate.text)
            assertEquals("Earlier output may be missing", truncCandidate.detail)
            truncCandidate.dismiss()

            harness.commit(flags = SyncHeader.FLAG_GAP_MASK, offset = 30L)
            val bothReceipt = checkNotNull(harness.connection.observeGap().value)
            val bothCandidate = checkNotNull(linkGapCandidate(bothReceipt, harness.host.id, harness.connection))
            assertEquals("Output gap · cursor lost & truncated", bothCandidate.text)
            assertEquals("Earlier output may be missing", bothCandidate.detail)

            assertEquals(
                3,
                setOf(cursorCandidate.text, truncCandidate.text, bothCandidate.text).size,
            )
        }
    }

    @Test fun earlyDismissalAdvancesOnceWithoutAdvancingNextHeadOrResettingSuppression() {
        Harness().use { harness ->
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 75L)
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 76L)
            val firstReceipt = checkNotNull(harness.connection.observeGap().value)
            val firstCandidate = checkNotNull(linkGapCandidate(firstReceipt, harness.host.id, harness.connection))

            // Repeated dismissal of the first receipt must advance only once.
            firstCandidate.dismiss()
            val secondReceipt = checkNotNull(harness.connection.observeGap().value)
            assertNotEquals(firstReceipt.id, secondReceipt.id)
            assertEquals(LinkGapNotice(cursorLost = false, truncated = true), secondReceipt.value)

            firstCandidate.dismiss()
            assertEquals(secondReceipt.id, checkNotNull(harness.connection.observeGap().value).id)

            val secondCandidate = checkNotNull(linkGapCandidate(secondReceipt, harness.host.id, harness.connection))
            secondCandidate.dismiss()
            assertNull(harness.connection.observeGap().value)

            // Same (generation, offset) truncation refresh after early dismissal stays suppressed.
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 76L)
            assertNull(harness.connection.observeGap().value)
        }
    }

    @Test fun fullSixSecondVisibleTimeSurvivesPauseAndResumeInSettingsOrReader() {
        Harness().use { harness ->
            harness.nowMs.set(10_000L)
            harness.commit(flags = SyncHeader.FLAG_HISTORY_TRUNCATED, offset = 41L)
            val slot = NoticePresentationSlot()
            val initial = checkNotNull(linkGapCandidate(harness.connection.observeGap().value, harness.host.id, harness.connection))

            val firstToken = checkNotNull(slot.update(initial, eligible = true))
            assertEquals(6_000L, harness.scheduler.tasks.single().delayMs)

            // Visible for 2,000 ms, then covered by settings / pinned Reader for 30,000 ms.
            harness.nowMs.set(12_000L)
            assertNull(slot.update(initial, eligible = false))
            assertTrue(harness.scheduler.tasks.single().cancelled)
            val paused = checkNotNull(harness.connection.observeGap().value)
            assertEquals(4_000L, paused.remainingMs)

            harness.nowMs.set(42_000L)
            val resumed = checkNotNull(linkGapCandidate(paused, harness.host.id, harness.connection))
            val secondToken = checkNotNull(slot.update(resumed, eligible = true))
            assertNotEquals(firstToken, secondToken)
            assertEquals(2, harness.scheduler.tasks.size)
            assertEquals(4_000L, harness.scheduler.tasks.last().delayMs)

            // Full remaining 4,000 ms expires cleanly.
            harness.nowMs.set(46_000L)
            harness.scheduler.fireLatest()
            assertNull(harness.connection.observeGap().value)
        }
    }

    @Test fun collectorRecreationAndRotationHandoffIgnoreLateHideFromOldSlot() {
        Harness().use { harness ->
            harness.nowMs.set(1_000L)
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 55L)
            val oldSlot = NoticePresentationSlot()
            val newSlot = NoticePresentationSlot()
            val candidate = checkNotNull(linkGapCandidate(harness.connection.observeGap().value, harness.host.id, harness.connection))

            val oldToken = checkNotNull(oldSlot.update(candidate, eligible = true))
            harness.nowMs.set(2_500L)
            val newToken = checkNotNull(newSlot.update(candidate, eligible = true))
            assertNotEquals(oldToken, newToken)
            assertTrue(harness.scheduler.tasks[0].cancelled)
            assertFalse(harness.scheduler.tasks[1].cancelled)
            assertEquals(4_500L, harness.scheduler.tasks[1].delayMs)

            // Late hide from the recreated collector / previous Activity must not pause the new slot.
            oldSlot.release()
            assertFalse(harness.scheduler.tasks[1].cancelled)
            assertEquals(candidate.id, checkNotNull(harness.connection.observeGap().value).id)

            harness.nowMs.set(7_000L)
            harness.scheduler.fireLatest()
            assertNull(harness.connection.observeGap().value)
        }
    }

    @Test fun activeGapReceiptSurvivesReconnectAndSecondCommittedLossEmitsNewWarning() {
        Harness().use { harness ->
            val oldTerminal = harness.connection.session
            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 10L, terminal = oldTerminal)
            val first = checkNotNull(harness.connection.observeGap().value)

            oldTerminal.offline()
            harness.connection.retry()
            val newTerminal = harness.connection.session
            assertNotSame(oldTerminal, newTerminal)

            // Active gap receipt survives transport replacement intact.
            val afterReconnect = checkNotNull(harness.connection.observeGap().value)
            assertEquals(first.id, afterReconnect.id)
            assertEquals(first.value, afterReconnect.value)

            // After dismissal/expiry, a second committed loss produces a new receipt.
            harness.connection.dismissGap(afterReconnect.id)
            assertNull(harness.connection.observeGap().value)

            harness.commit(flags = SyncHeader.FLAG_CURSOR_LOST, offset = 10L, terminal = newTerminal)
            val second = checkNotNull(harness.connection.observeGap().value)
            assertNotEquals(first.id, second.id)
            assertEquals(LinkGapNotice(cursorLost = true, truncated = false), second.value)
        }
    }

    private fun assertNotNull(value: Any?) {
        assertTrue("Expected non-null value", value != null)
    }
}
