package dev.local.ghostterm.ui.notices

import dev.local.ghostterm.async.NoticeQueue
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoticeSelectionTest {
    private class FakeClock(var nowMs: Long = 100L) {
        fun now(): Long = nowMs
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        private class ScheduledTask(val fireAtMs: Long, val task: () -> Unit, var cancelled: Boolean = false)

        private val tasks = mutableListOf<ScheduledTask>()

        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable {
            val entry = ScheduledTask(clock.nowMs + delayMs, task)
            tasks += entry
            return AutoCloseable { entry.cancelled = true }
        }

        fun advanceBy(deltaMs: Long) {
            val target = clock.nowMs + deltaMs
            while (true) {
                val next = tasks
                    .filter { !it.cancelled && it.fireAtMs <= target }
                    .minByOrNull { it.fireAtMs }
                    ?: break
                clock.nowMs = next.fireAtMs
                next.cancelled = true
                next.task()
            }
            clock.nowMs = target
        }
    }

    private fun newQueue(clock: FakeClock, scheduler: FakeScheduler): NoticeQueue<String> =
        NoticeQueue(clock = clock::now, scheduler = scheduler)

    private fun NoticeQueue<String>.candidate(
        source: NoticeSourceOrder,
        hostId: String = "",
        tone: NoticeTone = NoticeTone.Warning,
    ): NoticeCandidate? {
        val receipt: NoticeReceipt<String> = observe().value ?: return null
        return NoticeCandidate(
            id = receipt.id,
            admittedAtMs = receipt.admittedAtMs,
            source = source,
            hostId = hostId,
            text = receipt.value,
            tone = tone,
            omitted = receipt.omitted,
            dismiss = { dismiss(receipt.id) },
            present = ::present,
            hide = ::hide,
        )
    }

    @Test
    fun selectsOldestEligibleAcrossIndependentSourcesRegardlessOfListOrder() {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val paste = newQueue(clock, scheduler)
        val gap = newQueue(clock, scheduler)
        val hostA = newQueue(clock, scheduler)
        val hostB = newQueue(clock, scheduler)
        val feedback = newQueue(clock, scheduler)

        clock.nowMs = 1_010L
        paste.post("Paste warning", 6_000L)
        clock.nowMs = 1_005L
        hostA.post("Host A sent", 6_000L)
        clock.nowMs = 1_020L
        gap.post("History gap", 6_000L)
        clock.nowMs = 1_002L
        feedback.post("Action saved", 2_000L)
        clock.nowMs = 1_008L
        hostB.post("Host B failed", 6_000L)

        val candidates = listOfNotNull(
            paste.candidate(NoticeSourceOrder.PASTE),
            gap.candidate(NoticeSourceOrder.GAP),
            hostA.candidate(NoticeSourceOrder.TRANSFER, hostId = "host-a"),
            hostB.candidate(NoticeSourceOrder.TRANSFER, hostId = "host-b"),
            feedback.candidate(NoticeSourceOrder.ACTION_FEEDBACK),
        )

        assertEquals("Action saved", selectWinningNotice(candidates)?.text)
        assertEquals("Action saved", selectWinningNotice(candidates.reversed())?.text)
        assertEquals("Action saved", selectWinningNotice(candidates.shuffled())?.text)
    }

    @Test
    fun breaksIdenticalAdmissionTimeTiesBySourceThenHostThenId() {
        val clock = FakeClock(500L)
        val scheduler = FakeScheduler(clock)
        val paste = newQueue(clock, scheduler)
        val gap = newQueue(clock, scheduler)
        val hostB = newQueue(clock, scheduler)
        val hostA = newQueue(clock, scheduler)
        val feedback = newQueue(clock, scheduler)

        // All admitted at exact same monotonic timestamp.
        feedback.post("feedback", 2_000L)
        hostB.post("host-b", 6_000L)
        hostA.post("host-a", 6_000L)
        gap.post("gap", 6_000L)
        paste.post("paste", 6_000L)

        val all = listOfNotNull(
            feedback.candidate(NoticeSourceOrder.ACTION_FEEDBACK),
            hostB.candidate(NoticeSourceOrder.TRANSFER, hostId = "host-b"),
            hostA.candidate(NoticeSourceOrder.TRANSFER, hostId = "host-a"),
            gap.candidate(NoticeSourceOrder.GAP),
            paste.candidate(NoticeSourceOrder.PASTE),
        )
        assertEquals("paste", selectWinningNotice(all)?.text)

        val noPaste = all.filterNot { it.source == NoticeSourceOrder.PASTE }
        assertEquals("gap", selectWinningNotice(noPaste)?.text)

        val transfersOnly = all.filter { it.source == NoticeSourceOrder.TRANSFER }
        assertEquals("host-a", selectWinningNotice(transfersOnly)?.text)

        // Same source, same hostId, same admittedAtMs -> distinct NoticeId breaks tie stably.
        val hostA2 = newQueue(clock, scheduler)
        hostA2.post("host-a-second", 6_000L)
        val first = requireNotNull(hostA.candidate(NoticeSourceOrder.TRANSFER, hostId = "host-a"))
        val second = requireNotNull(hostA2.candidate(NoticeSourceOrder.TRANSFER, hostId = "host-a"))
        assertNotEquals(first.id, second.id)
        val expected = if (first.id.value < second.id.value) first else second
        assertEquals(expected.id, selectWinningNotice(listOf(second, first))?.id)
        assertEquals(expected.id, selectWinningNotice(listOf(first, second))?.id)
    }

    @Test
    fun separateQueuesEmitDistinctNoticeIdsEvenWithSameSequencePosition() {
        val clock = FakeClock(200L)
        val scheduler = FakeScheduler(clock)
        val queueOne = newQueue(clock, scheduler)
        val queueTwo = newQueue(clock, scheduler)

        val idOne = queueOne.post("Done", 2_000L)
        val idTwo = queueTwo.post("Done", 2_000L)

        assertNotNull(idOne)
        assertNotNull(idTwo)
        assertNotEquals(idOne, idTwo)
    }

    @Test
    fun losingHeadsAreNeverPresentedAndRetainFullRemainingTime() {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val older = newQueue(clock, scheduler)
        val newer = newQueue(clock, scheduler)
        val slot = NoticePresentationSlot()

        clock.nowMs = 1_000L
        older.post("Older warning", 6_000L)
        clock.nowMs = 1_200L
        newer.post("Newer warning", 4_000L)

        fun candidates() = listOfNotNull(
            older.candidate(NoticeSourceOrder.PASTE),
            newer.candidate(NoticeSourceOrder.TRANSFER, hostId = "h1"),
        )

        val winner = requireNotNull(selectWinningNotice(candidates()))
        assertEquals("Older warning", winner.text)
        assertNotNull(slot.update(winner, eligible = true))

        assertTrue(requireNotNull(older.observe().value).presenting)
        assertFalse(requireNotNull(newer.observe().value).presenting)

        scheduler.advanceBy(3_000L)
        assertTrue(requireNotNull(older.observe().value).presenting)
        assertFalse(requireNotNull(newer.observe().value).presenting)
        assertEquals(4_000L, requireNotNull(newer.observe().value).remainingMs)

        // Dismissing winner exposes the next eligible head immediately with full remaining time.
        winner.dismiss()
        val nextWinner = requireNotNull(selectWinningNotice(candidates()))
        assertEquals("Newer warning", nextWinner.text)
        assertNotNull(slot.update(nextWinner, eligible = true))
        assertTrue(requireNotNull(newer.observe().value).presenting)

        scheduler.advanceBy(3_999L)
        assertNotNull(newer.observe().value)
        scheduler.advanceBy(1L)
        assertNull(newer.observe().value)
    }

    @Test
    fun olderNewlyEligibleHeadInterruptsNewerWithoutLosingRemainingTime() {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val older = newQueue(clock, scheduler)
        val newer = newQueue(clock, scheduler)
        val slot = NoticePresentationSlot()

        // Both posted at different times, but only newer is initially eligible.
        clock.nowMs = 1_000L
        older.post("Older gap", 6_000L)
        clock.nowMs = 1_500L
        newer.post("Newer toast", 5_000L)

        val initialWinner = requireNotNull(newer.candidate(NoticeSourceOrder.ACTION_FEEDBACK))
        slot.update(initialWinner, eligible = true)
        scheduler.advanceBy(2_000L)
        assertEquals(5_000L, requireNotNull(newer.observe().value).remainingMs)

        // Older becomes eligible and interrupts newer.
        val interruptedWinner = requireNotNull(
            selectWinningNotice(
                listOfNotNull(
                    older.candidate(NoticeSourceOrder.GAP),
                    newer.candidate(NoticeSourceOrder.ACTION_FEEDBACK),
                ),
            ),
        )
        assertEquals("Older gap", interruptedWinner.text)
        slot.update(interruptedWinner, eligible = true)

        assertTrue(requireNotNull(older.observe().value).presenting)
        assertFalse(requireNotNull(newer.observe().value).presenting)
        assertEquals(3_000L, requireNotNull(newer.observe().value).remainingMs)

        // When older finishes, newer resumes only its remaining 3,000 ms.
        scheduler.advanceBy(6_000L)
        assertNull(older.observe().value)

        val resumedWinner = requireNotNull(newer.candidate(NoticeSourceOrder.ACTION_FEEDBACK))
        slot.update(resumedWinner, eligible = true)
        scheduler.advanceBy(2_999L)
        assertNotNull(newer.observe().value)
        scheduler.advanceBy(1L)
        assertNull(newer.observe().value)
    }

    @Test
    fun coverageAndInsufficientRoomPauseAllReceiptsWithFullRemainingTime() {
        val clock = FakeClock(100L)
        val scheduler = FakeScheduler(clock)
        val queue = newQueue(clock, scheduler)
        val slot = NoticePresentationSlot()

        queue.post("Saved", 2_000L)
        val candidate = requireNotNull(queue.candidate(NoticeSourceOrder.TRANSFER, hostId = "h1"))

        // Covered by picker/drawer/settings/preview/draft/library/Reader while Activity stays STARTED.
        assertNull(slot.update(candidate, eligible = false))
        assertFalse(requireNotNull(queue.observe().value).presenting)
        scheduler.advanceBy(10_000L)
        assertEquals(2_000L, requireNotNull(queue.observe().value).remainingMs)

        // Compact room too tight to render without obscuring reserved zones.
        val tinyRoom = NoticeSurfaceRoom(
            widthDp = 280f,
            heightDp = 120f,
            reserveTopStart = true,
            reserveTopEnd = true,
            reserveBottomCenter = true,
        )
        assertFalse(canRenderNotice(tinyRoom))
        assertNull(slot.update(candidate, eligible = canRenderNotice(tinyRoom)))
        scheduler.advanceBy(5_000L)
        assertEquals(2_000L, requireNotNull(queue.observe().value).remainingMs)

        // Sufficient room resumes and expires after full 2,000 ms.
        val roomy = NoticeSurfaceRoom(
            widthDp = 412f,
            heightDp = 640f,
            reserveTopStart = true,
            reserveTopEnd = false,
            reserveBottomCenter = true,
        )
        assertTrue(canRenderNotice(roomy))
        assertNotNull(slot.update(candidate, eligible = true))
        scheduler.advanceBy(2_000L)
        assertNull(queue.observe().value)
    }

    @Test
    fun rotationHandoffWithLateOldReleaseDoesNotHideNewPresentationOrDeductExtraTime() {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        val queue = newQueue(clock, scheduler)
        val oldSlot = NoticePresentationSlot()
        val newSlot = NoticePresentationSlot()

        queue.post("Transfer failed", 6_000L)
        val candidate = requireNotNull(queue.candidate(NoticeSourceOrder.TRANSFER, hostId = "h1"))

        val oldToken = oldSlot.update(candidate, eligible = true)
        assertNotNull(oldToken)
        scheduler.advanceBy(1_500L)

        // New Activity mounts and takes over with a fresh token before old Activity disposes.
        val newToken = newSlot.update(candidate, eligible = true)
        assertNotNull(newToken)
        assertNotEquals(oldToken, newToken)
        assertEquals(4_500L, requireNotNull(queue.observe().value).remainingMs)
        assertTrue(requireNotNull(queue.observe().value).presenting)

        // Late release from old Activity sends stale oldToken -> must be a no-op.
        oldSlot.release()
        assertTrue(requireNotNull(queue.observe().value).presenting)
        assertEquals(4_500L, requireNotNull(queue.observe().value).remainingMs)

        // New Activity stays presenting for exactly the remaining 4,500 ms.
        scheduler.advanceBy(4_499L)
        assertNotNull(queue.observe().value)
        assertTrue(requireNotNull(queue.observe().value).presenting)
        scheduler.advanceBy(1L)
        assertNull(queue.observe().value)
    }

    @Test
    fun presentationSlotDoesNotHideNewerOwnerWhenSwapping() {
        val clock = FakeClock(100L)
        val scheduler = FakeScheduler(clock)
        val first = newQueue(clock, scheduler)
        val second = newQueue(clock, scheduler)
        val slot = NoticePresentationSlot()

        val hiddenFirst = mutableListOf<PresentationToken>()
        val hiddenSecond = mutableListOf<PresentationToken>()

        first.post("First", 3_000L)
        second.post("Second", 3_000L)
        val r1 = requireNotNull(first.observe().value)
        val r2 = requireNotNull(second.observe().value)

        val c1 = NoticeCandidate(
            id = r1.id,
            admittedAtMs = r1.admittedAtMs,
            source = NoticeSourceOrder.PASTE,
            text = r1.value,
            tone = NoticeTone.Progress,
            dismiss = { first.dismiss(r1.id) },
            present = first::present,
            hide = { token ->
                hiddenFirst += token
                first.hide(token)
            },
        )
        val c2 = NoticeCandidate(
            id = r2.id,
            admittedAtMs = r2.admittedAtMs,
            source = NoticeSourceOrder.TRANSFER,
            text = r2.value,
            tone = NoticeTone.Warning,
            dismiss = { second.dismiss(r2.id) },
            present = second::present,
            hide = { token ->
                hiddenSecond += token
                second.hide(token)
            },
        )

        val t1 = requireNotNull(slot.update(c1, eligible = true))
        val t2 = requireNotNull(slot.update(c2, eligible = true))
        assertEquals(listOf(t1), hiddenFirst)
        assertTrue(hiddenSecond.isEmpty())
        assertFalse(requireNotNull(first.observe().value).presenting)
        assertTrue(requireNotNull(second.observe().value).presenting)

        slot.release()
        assertEquals(listOf(t2), hiddenSecond)
        assertFalse(requireNotNull(second.observe().value).presenting)
    }

    @Test
    fun groupLiveChipsCollapsesMultipleTransfersWhilePreservingReconnect() {
        var openedTransfers = 0
        val retryAction = NoticeAction("Retry") {}
        val reconnect = LiveChip(
            key = "reconnect",
            text = "Reconnecting…",
            detail = "Waiting for network",
            tone = NoticeTone.Progress,
            action = retryAction,
            source = NoticeSourceOrder.CONNECTION,
            isTransfer = false,
        )
        val t1 = LiveChip(
            key = "tx-1",
            text = "Sending report.pdf",
            detail = "1.2 / 2.4 MiB",
            progress = 0.5f,
            tone = NoticeTone.Progress,
            hostId = "alpha",
            source = NoticeSourceOrder.TRANSFER,
            isTransfer = true,
        )
        val t2 = LiveChip(
            key = "tx-2",
            text = "Receiving logs.tar",
            detail = "0.2 / 1.0 MiB",
            progress = 0.25f,
            tone = NoticeTone.Warning,
            hostId = "beta",
            source = NoticeSourceOrder.TRANSFER,
            isTransfer = true,
        )

        val normal = groupLiveChips(
            chips = listOf(t2, reconnect, t1),
            compact = false,
            onOpenTransfers = { openedTransfers += 1 },
        )
        assertEquals(2, normal.size)
        assertEquals("reconnect", normal[0].key)
        assertEquals("Waiting for network", normal[0].detail)
        assertEquals("Retry", normal[0].action?.label)

        val grouped = normal[1]
        assertEquals("transfers-summary", grouped.key)
        assertEquals("2 transfers", grouped.text)
        assertEquals("beta, alpha", grouped.detail)
        assertEquals(0.375f, requireNotNull(grouped.progress), 0.001f)
        assertEquals(NoticeTone.Warning, grouped.tone)
        assertEquals("Files", grouped.action?.label)
        grouped.action?.onClick?.invoke()
        assertEquals(1, openedTransfers)

        // Compact folding drops detail but keeps recovery and host-list access reachable.
        val compact = groupLiveChips(
            chips = listOf(t1, t2, reconnect),
            compact = true,
            onOpenTransfers = { openedTransfers += 1 },
        )
        assertEquals(2, compact.size)
        assertNull(compact[0].detail)
        assertEquals("Retry", compact[0].action?.label)
        assertNull(compact[1].detail)
        assertEquals("2 files", compact[1].text)
        assertEquals("Open", compact[1].action?.label)
        compact[1].action?.onClick?.invoke()
        assertEquals(2, openedTransfers)
    }

    @Test
    fun singleTransferChipStaysUncollapsedAndKeepsHostAccessFallback() {
        var opened = 0
        val single = LiveChip(
            key = "tx-only",
            text = "Sending archive.zip",
            detail = "400 KiB",
            progress = 0.4f,
            tone = NoticeTone.Progress,
            hostId = "laptop",
            source = NoticeSourceOrder.TRANSFER,
            isTransfer = true,
        )

        val compact = groupLiveChips(
            chips = listOf(single),
            compact = true,
            onOpenTransfers = { opened += 1 },
        )
        assertEquals(1, compact.size)
        assertEquals("tx-only", compact[0].key)
        assertNull(compact[0].detail)
        assertEquals("Files", compact[0].action?.label)
        compact[0].action?.onClick?.invoke()
        assertEquals(1, opened)
    }

    @Test
    fun noticeSurfaceRoomChecksReservedClearances() {
        val tightTop = NoticeSurfaceRoom(
            widthDp = 290f,
            heightDp = 600f,
            reserveTopStart = true,
            reserveTopEnd = true,
        )
        // 290 - 56 - 96 - 16 = 122 < 140
        assertFalse(canRenderNotice(tightTop))

        val tightBottom = NoticeSurfaceRoom(
            widthDp = 412f,
            heightDp = 140f,
            reserveBottomCenter = true,
        )
        // 140 - 72 - 16 = 52 < 56
        assertFalse(canRenderNotice(tightBottom))

        val compactButRenderable = NoticeSurfaceRoom(
            widthDp = 360f,
            heightDp = 400f,
            reserveTopStart = true,
        )
        assertTrue(canRenderNotice(compactButRenderable))
        assertTrue(isCompactNoticeRoom(compactButRenderable))

        val spacious = NoticeSurfaceRoom(widthDp = 600f, heightDp = 800f)
        assertTrue(canRenderNotice(spacious))
        assertFalse(isCompactNoticeRoom(spacious))
    }

    @Test
    fun groupLiveChipsPreservesDismissOnSingleTransferAndClearsOnMultiSummary() {
        var accepted = 0
        var declined = 0
        val incomingOne = LiveChip(
            key = "transfer-a",
            text = "Incoming report.pdf",
            detail = "1.5 MiB · Mac",
            tone = NoticeTone.Info,
            action = NoticeAction("Accept") { accepted += 1 },
            dismiss = { declined += 1 },
            dismissDescription = "Decline file",
            hostId = "host-a",
            source = NoticeSourceOrder.TRANSFER,
            isTransfer = true,
        )

        val singleNormal = groupLiveChips(listOf(incomingOne), compact = false, onOpenTransfers = {})
        assertEquals(1, singleNormal.size)
        assertEquals("Accept", singleNormal[0].action?.label)
        assertEquals("Decline file", singleNormal[0].dismissDescription)
        assertNotNull(singleNormal[0].dismiss)
        singleNormal[0].action?.onClick?.invoke()
        singleNormal[0].dismiss?.invoke()
        assertEquals(1, accepted)
        assertEquals(1, declined)

        val singleCompact = groupLiveChips(listOf(incomingOne), compact = true, onOpenTransfers = {})
        assertEquals(1, singleCompact.size)
        assertNull(singleCompact[0].detail)
        assertEquals("Accept", singleCompact[0].action?.label)
        assertNotNull(singleCompact[0].dismiss)

        val incomingTwo = incomingOne.copy(key = "transfer-b", hostId = "host-b")
        val summary = groupLiveChips(listOf(incomingOne, incomingTwo), compact = false, onOpenTransfers = {})
        assertEquals(1, summary.size)
        assertEquals("transfers-summary", summary[0].key)
        assertEquals("Files", summary[0].action?.label)
        assertNull(summary[0].dismiss)
    }
}
