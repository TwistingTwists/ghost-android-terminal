package dev.local.ghostterm.ui.components

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import org.junit.Assert.*
import org.junit.Test

class OperationStateTest {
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

    @Test fun clearErrorOnlyResetsFailedOperations() {
        assertEquals(OperationState.Idle, OperationState.Failed("boom").clear())
        assertEquals(OperationState.Running, OperationState.Running.clear())
        assertEquals(OperationState.Idle, OperationState.Idle.clear())
    }

    @Test fun exportConfirmationPreservedAcrossRotationWithRemainingVisibleTime() {
        val clock = FakeClock(2_000L)
        val scheduler = FakeScheduler(clock)
        val op = SettingsOperation(clock = clock::now, scheduler = scheduler)

        val session = op.beginDialogSession()
        val id = requireNotNull(op.reportExported(count = 4, sessionId = session))
        val initial = requireNotNull(op.observeNotice().value)
        assertEquals(DictationExportNotice(4), initial.value)
        assertEquals("Exported 4 dictations with audio.", initial.value.label())
        assertEquals(EXPORT_NOTICE_DURATION_MS, initial.remainingMs)
        assertEquals(2_000L, initial.remainingMs)

        val oldToken = PresentationToken.next()
        assertTrue(op.presentNotice(id, oldToken))
        scheduler.advanceBy(1_100L)

        // Rotation disposes the old Compose slot (hide) without invoking clearNotice().
        op.hideNotice(oldToken)
        val surviving = requireNotNull(op.observeNotice().value)
        assertEquals(id, surviving.id)
        assertEquals(900L, surviving.remainingMs)

        // New Activity presents the surviving receipt with a fresh token.
        val newToken = PresentationToken.next()
        assertTrue(op.presentNotice(id, newToken))
        // Stale hide from old Activity cannot pause the new presentation.
        op.hideNotice(oldToken)
        scheduler.advanceBy(900L)
        assertNull(op.observeNotice().value)
    }

    @Test fun clearNoticeClearsWithoutClosingQueueAndBlocksStaleInFlightExport() {
        val clock = FakeClock(3_000L)
        val scheduler = FakeScheduler(clock)
        val op = SettingsOperation(clock = clock::now, scheduler = scheduler)

        val firstSession = op.beginDialogSession()
        assertNotNull(op.reportExported(count = 2, sessionId = firstSession))
        assertNotNull(op.observeNotice().value)

        // Explicit onDismiss calls clearNotice(): clears head and invalidates firstSession.
        op.clearNotice()
        assertNull(op.observeNotice().value)

        // An export started in firstSession finishing after dismissal must not resurrect.
        assertNull(op.reportExported(count = 2, sessionId = firstSession))
        assertNull(op.observeNotice().value)

        // Reopening the dialog in the same Activity still accepts new confirmations.
        val secondSession = op.beginDialogSession()
        // Stale export from firstSession still rejected even after reopen.
        assertNull(op.reportExported(count = 2, sessionId = firstSession))

        assertNotNull(op.reportExported(count = 7, sessionId = secondSession))
        assertEquals(DictationExportNotice(7), op.observeNotice().value?.value)
    }

    @Test fun closePermanentlyClosesQueueAndRejectsLateExports() {
        val clock = FakeClock(4_000L)
        val scheduler = FakeScheduler(clock)
        val op = SettingsOperation(clock = clock::now, scheduler = scheduler)

        val session = op.beginDialogSession()
        assertNotNull(op.reportExported(count = 3, sessionId = session))
        op.close()
        assertNull(op.observeNotice().value)

        val afterClose = op.beginDialogSession()
        assertNull(op.reportExported(count = 5, sessionId = afterClose))
        assertNull(op.observeNotice().value)
    }
}
