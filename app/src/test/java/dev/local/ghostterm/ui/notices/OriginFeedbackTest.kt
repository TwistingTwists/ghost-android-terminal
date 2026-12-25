package dev.local.ghostterm.ui.notices

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.FeedbackTone
import dev.local.ghostterm.core.dictation.DictationCorrection
import dev.local.ghostterm.core.dictation.DictationDraft
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.ReviewTail
import dev.local.ghostterm.core.input.OpenImage
import dev.local.ghostterm.link.Attach
import dev.local.ghostterm.link.HubFeedbackState
import dev.local.ghostterm.link.LinkConnection
import dev.local.ghostterm.link.Vault
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.runtime.ModelInstallation
import dev.local.ghostterm.ui.input.IMAGE_READY_DURATION_MS
import dev.local.ghostterm.ui.input.IMAGE_READY_TEXT
import dev.local.ghostterm.ui.input.SharedImageState
import dev.local.ghostterm.ui.terminal.SessionWork
import dev.local.ghostterm.ui.terminal.SetupPromptState
import dev.local.ghostterm.ui.terminal.feedbackNoticeCandidate
import dev.local.ghostterm.ui.terminal.isDictationModalOpen
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginFeedbackTest {
    private class FakeClock(var nowMs: Long = 1_000L) {
        fun now(): Long = nowMs
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        private class Scheduled(val fireAtMs: Long, val task: () -> Unit, var cancelled: Boolean = false)
        private val tasks = mutableListOf<Scheduled>()

        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable {
            val entry = Scheduled(clock.nowMs + delayMs, task)
            tasks += entry
            return AutoCloseable { entry.cancelled = true }
        }

        fun advanceBy(deltaMs: Long) {
            val target = clock.nowMs + deltaMs
            while (true) {
                val next = tasks
                    .filter { !it.cancelled && it.fireAtMs <= target }
                    .minByOrNull { it.fireAtMs } ?: break
                clock.nowMs = next.fireAtMs
                next.cancelled = true
                next.task()
            }
            clock.nowMs = target
        }
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private class LinkFixture : AutoCloseable {
        val tempDir: File = Files.createTempDirectory("origin-feedback-test").toFile()
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val scope = CoroutineScope(SupervisorJob())
        val access = LinkAccess(ByteArray(32) { 5 })
        val vault = Vault(tempDir)
        val host = Host("host-1", "Mac", "ticket-1")
        val remoteA = Remote("remote-a", "Shell A", host.id)
        val remoteB = Remote("remote-b", "Shell B", host.id)

        fun openConnection(remote: Remote, work: SessionWork): LinkConnection = LinkConnection(
            scope = scope,
            access = access,
            vault = vault,
            cache = tempDir,
            initial = Attach(host, remote, create = false, cached = null),
            work = work,
            clock = clock::now,
            gapClock = clock::now,
            gapScheduler = scheduler,
            startTerminal = { _, _, _, _, _ -> },
        )

        override fun close() {
            scope.cancel()
            access.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun lateErrorFromClosedLocalSessionWorkDoesNotMigrateToNewShell() {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val scope = CoroutineScope(SupervisorJob())
        try {
            val shellA = SessionWork(scope, clock = clock::now, scheduler = scheduler)
            val shellB = SessionWork(scope, clock = clock::now, scheduler = scheduler)

            shellA.close()
            assertTrue(shellA.feedback.closed)
            assertFalse(shellB.feedback.closed)

            val lateId = shellA.feedback.report("late error from closed shell")
            assertNull(lateId)
            assertNull(shellA.feedback.observe().value)
            assertNull(shellB.feedback.observe().value)

            val bId = shellB.feedback.report("shell B notice")
            assertNotNull(bId)
            assertEquals("shell B notice", shellB.feedback.observe().value?.value?.message)
            assertNull(shellA.feedback.observe().value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lateErrorFromClosedOrReplacedLinkConnectionDoesNotLeakToReplacementOrHub() {
        LinkFixture().use { fixture ->
            val work = SessionWork(fixture.scope, clock = fixture.clock::now, scheduler = fixture.scheduler)
            val hubState = HubFeedbackState {
                Feedback(clock = fixture.clock::now, parentScope = fixture.scope, scheduler = fixture.scheduler)
            }
            hubState.onUnlock()
            val connA = fixture.openConnection(fixture.remoteA, work)
            connA.reportFeedback("old connection error")
            assertEquals("old connection error", connA.observeFeedback().value?.value?.message)

            // Replace connA with connB while keeping SessionWork alive (matches LinkWorkspace.select).
            connA.close()
            val connB = fixture.openConnection(fixture.remoteB, work)

            assertNull(connA.observeFeedback().value)
            assertNull(connA.reportFeedback("late error after replacement"))
            assertNull(connB.observeFeedback().value)
            assertNull(hubState.current.observe().value)

            // Verify connB and work remain independent and open.
            assertFalse(work.feedback.closed)
            connB.reportFeedback("conn B error")
            assertEquals("conn B error", connB.observeFeedback().value?.value?.message)
            assertNull(hubState.current.observe().value)
        }
    }

    @Test
    fun rememberShortcutFailureOnHubFeedbackSurvivesDetachAndClearsOnLockWithoutResurrection() {
        val clock = FakeClock(2_000L)
        val scheduler = FakeScheduler(clock)
        val scope = CoroutineScope(SupervisorJob())
        try {
            val hubState = HubFeedbackState {
                Feedback(clock = clock::now, parentScope = scope, scheduler = scheduler)
            }
            assertTrue(hubState.current.closed)
            assertNull(hubState.current.report("ignored while locked"))

            hubState.onUnlock()
            val unlockedQueue = hubState.current
            assertFalse(unlockedQueue.closed)

            // Simulate RememberShortcut Ended/Unavailable removal failure followed by onEnd() detach.
            val work = SessionWork(scope, clock = clock::now, scheduler = scheduler)
            unlockedQueue.perform("Couldn’t remove the ended shell.") {
                error("Couldn’t remove the ended shell.")
            }
            work.close() // Connection/session detached.

            assertEquals("Couldn’t remove the ended shell.", unlockedQueue.observe().value?.value?.message)
            assertFalse(unlockedQueue.closed)

            // Lock closes and clears hub feedback immediately.
            hubState.onLock()
            assertTrue(unlockedQueue.closed)
            assertNull(unlockedQueue.observe().value)

            // Re-unlock mints a fresh empty queue and never resurrects pre-lock receipts.
            hubState.onUnlock()
            assertNotEquals(unlockedQueue, hubState.current)
            assertFalse(hubState.current.closed)
            assertNull(hubState.current.observe().value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun localBurstCoalescesAdjacentIdenticalMessagesAndBreaksOnDifferenceOrTone() {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val feedback = Feedback(clock = clock::now, scheduler = scheduler)

        val first = feedback.report("timeout", FeedbackTone.Error)
        val dup = feedback.report("timeout", FeedbackTone.Error)
        assertEquals(first, dup)

        // Different tone breaks coalescing even with the same message.
        val warning = feedback.report("timeout", FeedbackTone.Warning)
        assertNotNull(warning)
        assertNotEquals(first, warning)

        // Adjacent duplicate warning coalesces against the waiting tail.
        val dupWarning = feedback.report("timeout", FeedbackTone.Warning)
        assertEquals(warning, dupWarning)

        // Different message breaks adjacency so a repeated earlier message is admitted anew.
        val other = feedback.report("other error", FeedbackTone.Error)
        // Dismiss head so "warning" is head and "other" is tail; now "timeout" Error breaks adjacency and is admitted anew.
        val headId = requireNotNull(feedback.observe().value?.id)
        feedback.dismiss(headId)
        assertEquals(FeedbackTone.Warning, feedback.observe().value?.value?.tone)

        val repeatAfterBreak = feedback.report("timeout", FeedbackTone.Error)
        assertNotNull(repeatAfterBreak)
        assertNotEquals(first, repeatAfterBreak)
        assertNotEquals(warning, repeatAfterBreak)
        assertNotEquals(other, repeatAfterBreak)

        feedback.dismiss(requireNotNull(warning))
        assertEquals("other error", feedback.observe().value?.value?.message)

        feedback.dismiss(requireNotNull(other))
        assertEquals("timeout", feedback.observe().value?.value?.message)
        assertEquals(FeedbackTone.Error, feedback.observe().value?.value?.tone)

        feedback.dismiss(requireNotNull(repeatAfterBreak))
        assertNull(feedback.observe().value)
    }

    @Test
    fun durationDefaultsUseSixSecondsForAlertsAndTwoSecondsForRoutineConfirmations() {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val feedback = Feedback(clock = clock::now, scheduler = scheduler)

        val infoId = requireNotNull(feedback.report("Saved", FeedbackTone.Info))
        assertEquals(2_000L, feedback.observe().value?.remainingMs)
        feedback.dismiss(infoId)

        val successId = requireNotNull(feedback.report("Done", FeedbackTone.Success))
        assertEquals(2_000L, feedback.observe().value?.remainingMs)
        feedback.dismiss(successId)

        val warnId = requireNotNull(feedback.report("Heads up", FeedbackTone.Warning))
        assertEquals(6_000L, feedback.observe().value?.remainingMs)
        feedback.dismiss(warnId)

        feedback.report("Failed", FeedbackTone.Error)
        assertEquals(6_000L, feedback.observe().value?.remainingMs)
    }

    @Test
    fun performRethrowsCancellationExceptionWithoutReportingReceipt() {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val feedback = Feedback(clock = clock::now, scheduler = scheduler)

        var threw = false
        try {
            feedback.perform("should not appear") {
                throw CancellationException("cancelled")
            }
        } catch (_: CancellationException) {
            threw = true
        }

        assertTrue(threw)
        assertNull(feedback.observe().value)
    }

    @Test
    fun overlappingSurfacesPauseHiddenReceiptAndPreserveRemainingTime() {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val terminalFeedback = Feedback(clock = clock::now, scheduler = scheduler)
        val managementFeedback = Feedback(clock = clock::now, scheduler = scheduler)
        val terminalSlot = NoticePresentationSlot()
        val managementSlot = NoticePresentationSlot()

        // Terminal error starts presenting for 1.5s.
        terminalFeedback.report("terminal failure")
        val terminalCandidate1 = feedbackNoticeCandidate(terminalFeedback, requireNotNull(terminalFeedback.observe().value))
        assertNotNull(terminalSlot.update(terminalCandidate1, eligible = true))
        scheduler.advanceBy(1_500L)

        // Switching to Distros/Control covers terminal and presents management receipt.
        terminalSlot.update(terminalCandidate1, eligible = false)
        assertEquals(4_500L, terminalFeedback.observe().value?.remainingMs)

        managementFeedback.report("control error")
        val mgmtCandidate1 = feedbackNoticeCandidate(managementFeedback, requireNotNull(managementFeedback.observe().value))
        assertNotNull(managementSlot.update(mgmtCandidate1, eligible = true))
        scheduler.advanceBy(2_000L)

        // Switching to Config/Dictation covers both surfaces; both stay paused.
        managementSlot.update(mgmtCandidate1, eligible = false)
        assertEquals(4_000L, managementFeedback.observe().value?.remainingMs)
        scheduler.advanceBy(10_000L)
        assertEquals(4_500L, terminalFeedback.observe().value?.remainingMs)
        assertEquals(4_000L, managementFeedback.observe().value?.remainingMs)

        // Returning to terminal resumes with exact 4.5s remaining.
        val terminalCandidate2 = feedbackNoticeCandidate(terminalFeedback, requireNotNull(terminalFeedback.observe().value))
        assertNotNull(terminalSlot.update(terminalCandidate2, eligible = true))
        scheduler.advanceBy(4_499L)
        assertNotNull(terminalFeedback.observe().value)
        scheduler.advanceBy(1L)
        assertNull(terminalFeedback.observe().value)
        assertEquals(4_000L, managementFeedback.observe().value?.remainingMs)

        // Returning to Management resumes its 4s remaining.
        val mgmtCandidate2 = feedbackNoticeCandidate(managementFeedback, requireNotNull(managementFeedback.observe().value))
        assertNotNull(managementSlot.update(mgmtCandidate2, eligible = true))
        scheduler.advanceBy(3_999L)
        assertNotNull(managementFeedback.observe().value)
        scheduler.advanceBy(1L)
        assertNull(managementFeedback.observe().value)
    }

    @Test
    fun sharedImageReadinessPausesWhileDialogOpenAndOnlyOneReceiptCountsDownAcrossSurfaces() {
        val clock = FakeClock(5_000L)
        val scheduler = FakeScheduler(clock)
        val dispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val images = SharedImageState<String>(
                scope = scope,
                ioDispatcher = dispatcher,
                clock = clock::now,
                scheduler = scheduler,
                onDispose = {},
                openStream = { OpenImage(ByteArrayInputStream(it.toByteArray()), "png") },
            )
            images.accept(hasValidIntent = true, resolve = { { "img-1" } })
            dispatcher.drain()

            val receipt = requireNotNull(images.observeNotice().value)
            assertEquals(IMAGE_READY_DURATION_MS, receipt.remainingMs)

            fun imageCandidate(): NoticeCandidate = NoticeCandidate(
                id = receipt.id,
                admittedAtMs = receipt.admittedAtMs,
                source = NoticeSourceOrder.IMAGE_READY,
                text = IMAGE_READY_TEXT,
                tone = NoticeTone.Success,
                dismiss = { images.dismissNotice(receipt.id) },
                present = images::presentNotice,
                hide = images::hideNotice,
            )

            // Trigger SharePrompt dialog (Replacing choice).
            images.accept(hasValidIntent = true, resolve = { { "img-2" } })
            dispatcher.drain()
            assertTrue(images.dialogOpen)

            val workspaceSlot = NoticePresentationSlot()
            val hubSlot = NoticePresentationSlot()
            val terminalSlot = NoticePresentationSlot()

            // Blocked behind dialog on all three surfaces.
            assertNull(workspaceSlot.update(imageCandidate(), eligible = !images.dialogOpen))
            assertNull(hubSlot.update(imageCandidate(), eligible = !images.dialogOpen))
            assertNull(terminalSlot.update(imageCandidate(), eligible = !images.dialogOpen))
            scheduler.advanceBy(5_000L)
            assertEquals(IMAGE_READY_DURATION_MS, images.observeNotice().value?.remainingMs)

            // Dismiss replacement dialog (keep original); present on WorkspaceScreen for 700ms.
            images.replace(accept = false)
            assertFalse(images.dialogOpen)
            assertNotNull(workspaceSlot.update(imageCandidate(), eligible = true))
            scheduler.advanceBy(700L)

            // Hand off to Hub (WorkspaceScreen releases); Hub shows remaining 1300ms.
            workspaceSlot.release()
            assertEquals(1_300L, images.observeNotice().value?.remainingMs)
            val hubToken = PresentationToken.next()
            assertTrue(images.presentNotice(receipt.id, hubToken))
            scheduler.advanceBy(600L)

            // Hand off to FocusTerminal; remaining is 700ms and stale workspace release is a no-op.
            images.hideNotice(hubToken)
            assertEquals(700L, images.observeNotice().value?.remainingMs)
            assertNotNull(terminalSlot.update(imageCandidate(), eligible = true))
            workspaceSlot.release()
            scheduler.advanceBy(699L)
            assertNotNull(images.observeNotice().value)
            scheduler.advanceBy(1L)
            assertNull(images.observeNotice().value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun dictationModalCoverageIncludesOfferSetupAndArchivePicker() {
        val draft = DictationDraft("ls", "ls", "rec-1")
        val closed = SetupPromptState.Closed
        val offeredPhonon = SetupPromptState.Offered("phonon")
        val offeredOther = SetupPromptState.Offered("other")
        val pickingPhonon = SetupPromptState.PickingArchive("phonon")
        val pickingOther = SetupPromptState.PickingArchive("other")

        assertFalse(isDictationModalOpen(DictationState.Idle, ModelInstallation.Installed, closed, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Idle, ModelInstallation.Absent, closed, "phonon"))
        assertTrue(isDictationModalOpen(DictationState.Idle, ModelInstallation.Absent, offeredPhonon, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Idle, ModelInstallation.Absent, offeredOther, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Idle, ModelInstallation.Installed, offeredPhonon, "phonon"))
        assertTrue(isDictationModalOpen(DictationState.Idle, ModelInstallation.Installed, pickingPhonon, "phonon"))
        assertTrue(isDictationModalOpen(DictationState.Idle, ModelInstallation.Installed, pickingOther, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Idle, ModelInstallation.Installing("dl", 0, 10), closed, "phonon"))
        assertTrue(isDictationModalOpen(DictationState.Idle, ModelInstallation.Installing("dl", 0, 10), offeredPhonon, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Idle, ModelInstallation.Failed("err"), closed, "phonon"))
        assertTrue(isDictationModalOpen(DictationState.Idle, ModelInstallation.Failed("err"), offeredPhonon, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Inserted("rec-1", "ls"), ModelInstallation.Installed, closed, "phonon"))
        assertTrue(isDictationModalOpen(DictationState.Inserted("rec-1", "ls"), ModelInstallation.Absent, offeredPhonon, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Inserted("rec-1", "ls"), ModelInstallation.Absent, offeredOther, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Recording(""), ModelInstallation.Installed, closed, "phonon"))
        assertTrue(isDictationModalOpen(DictationState.Recording(""), ModelInstallation.Installed, pickingOther, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Review(draft, tail = ReviewTail.Decoding), ModelInstallation.Installed, closed, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Review(draft, tail = ReviewTail.ArmedInsert), ModelInstallation.Installed, closed, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Review(draft, tail = ReviewTail.Ready), ModelInstallation.Installed, closed, "phonon"))
        assertTrue(isDictationModalOpen(DictationState.PermissionDenied, ModelInstallation.Installed, closed, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Failure.NoSpeech(), ModelInstallation.Installed, closed, "phonon"))
        assertFalse(isDictationModalOpen(DictationState.Saving(DictationCorrection(draft, "ls"), failed = true), ModelInstallation.Installed, closed, "phonon"))
        assertSame(DictationState.Idle, DictationState.Idle)
    }
}
