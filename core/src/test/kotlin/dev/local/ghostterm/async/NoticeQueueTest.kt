package dev.local.ghostterm.async

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NoticeQueueTest {
    private class FakeClock(var nowMs: Long = 1_000L) {
        fun read(): Long = nowMs
        fun advance(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    private class ScheduledTask(
        val id: Int,
        val delayMs: Long,
        val fireAtMs: Long,
        private val action: () -> Unit,
    ) : AutoCloseable {
        var cancelled: Boolean = false
            private set
        var closeCount: Int = 0
            private set

        override fun close() {
            closeCount += 1
            cancelled = true
        }

        fun fireEvenIfCancelled() = action()

        fun fireIfActive() {
            if (!cancelled) action()
        }
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        val scheduled = mutableListOf<ScheduledTask>()
        private var nextId = 1

        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable {
            val entry = ScheduledTask(
                id = nextId++,
                delayMs = delayMs,
                fireAtMs = clock.nowMs + delayMs,
                action = task,
            )
            scheduled += entry
            return entry
        }
    }

    @Test fun noTimerScheduledBeforePresentOrForWaitingEntries() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = scheduler)

        val first = checkNotNull(queue.post("first", 2_000L))
        val second = checkNotNull(queue.post("second", 3_000L))
        assertNotEquals(first, second)
        assertTrue(scheduler.scheduled.isEmpty())

        val head = checkNotNull(queue.observe().value)
        assertEquals(first, head.id)
        assertEquals("first", head.value)
        assertEquals(2_000L, head.remainingMs)
        assertEquals(0, head.omitted)
        assertFalse(head.presenting)

        val t1 = PresentationToken.next()
        assertTrue(queue.present(first, t1))
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(2_000L, scheduler.scheduled[0].delayMs)
        assertTrue(checkNotNull(queue.observe().value).presenting)

        // Waiting entry still has no timer; dismissing head promotes it as Pending.
        queue.dismiss(first)
        assertTrue(scheduler.scheduled[0].cancelled)
        assertEquals(1, scheduler.scheduled.size)
        val promoted = checkNotNull(queue.observe().value)
        assertEquals(second, promoted.id)
        assertEquals(3_000L, promoted.remainingMs)
        assertFalse(promoted.presenting)
    }

    @Test fun equalDistinctValuesPreservedWithoutCoalescing() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = scheduler)

        val a = checkNotNull(queue.post("same", 1_000L))
        val b = checkNotNull(queue.post("same", 1_000L))
        assertNotEquals(a, b)
        assertEquals(a, queue.observe().value?.id)

        queue.dismiss(a)
        assertEquals(b, queue.observe().value?.id)

        queue.dismiss(b)
        assertNull(queue.observe().value)
    }

    @Test fun coalescingMatchesHeadAndLastWaitingWithoutResettingTimer() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(
            clock = clock::read,
            scheduler = scheduler,
            coalesce = { existing, incoming -> existing == "blocked" && incoming == "blocked" },
        )

        val headId = checkNotNull(queue.post("blocked", 2_000L))
        val t1 = PresentationToken.next()
        assertTrue(queue.present(headId, t1))
        clock.advance(500L)

        // Matches head; returns headId and does not schedule a second timer.
        assertEquals(headId, queue.post("blocked", 9_000L))
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(2_000L, scheduler.scheduled[0].delayMs)

        // Matches head even after another entry is waiting; returns headId without resetting timer.
        val otherId = checkNotNull(queue.post("other", 1_500L))
        assertNotEquals(headId, otherId)
        assertEquals(headId, queue.post("blocked", 5_000L))
        assertEquals(1, scheduler.scheduled.size)

        // Advance so head is "other"; "blocked" now queues, then coalesces with last waiting.
        queue.dismiss(headId)
        assertEquals(otherId, queue.observe().value?.id)
        val blockedWaiting = checkNotNull(queue.post("blocked", 2_000L))
        assertNotEquals(headId, blockedWaiting)
        assertNotEquals(otherId, blockedWaiting)
        assertEquals(blockedWaiting, queue.post("blocked", 2_000L))

        // Separating entry breaks adjacency, so a subsequent "blocked" is queued distinctly.
        val thirdId = checkNotNull(queue.post("third", 1_000L))
        val blockedLater = checkNotNull(queue.post("blocked", 2_000L))
        assertNotEquals(blockedWaiting, blockedLater)

        queue.dismiss(otherId)
        assertEquals(blockedWaiting, queue.observe().value?.id)
        queue.dismiss(blockedWaiting)
        assertEquals(thirdId, queue.observe().value?.id)
        queue.dismiss(thirdId)
        assertEquals(blockedLater, queue.observe().value?.id)
        queue.dismiss(blockedLater)
        assertNull(queue.observe().value)
    }

    @Test fun headRetentionAndFifoOverflowTracksOmittedCountOnNextHead() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(maxWaiting = 2, clock = clock::read, scheduler = scheduler)

        val head = checkNotNull(queue.post("head", 5_000L))
        queue.post("w1", 1_000L)
        queue.post("w2", 1_000L)
        val w3 = checkNotNull(queue.post("w3", 2_000L))
        val w4 = checkNotNull(queue.post("w4", 3_000L))

        // Head retained with omitted = 0.
        assertEquals(head, queue.observe().value?.id)
        assertEquals(0, queue.observe().value?.omitted)

        // Dismiss head -> w3 promoted (w1 & w2 evicted => omitted = 2) with full duration.
        queue.dismiss(head)
        val promoted = checkNotNull(queue.observe().value)
        assertEquals(w3, promoted.id)
        assertEquals("w3", promoted.value)
        assertEquals(2_000L, promoted.remainingMs)
        assertEquals(2, promoted.omitted)
        assertFalse(promoted.presenting)

        // Dismiss w3 -> w4 promoted with omitted cleared to 0.
        queue.dismiss(w3)
        val last = checkNotNull(queue.observe().value)
        assertEquals(w4, last.id)
        assertEquals(0, last.omitted)

        // Expiry clears head cleanly.
        val t = PresentationToken.next()
        assertTrue(queue.present(w4, t))
        scheduler.scheduled.last().fireIfActive()
        assertNull(queue.observe().value)
    }

    @Test fun zeroMaxWaitingCountsDropsAndResetsWhenHeadEnds() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(maxWaiting = 0, clock = clock::read, scheduler = scheduler)

        val head = checkNotNull(queue.post("head", 1_000L))
        queue.post("dropped1", 1_000L)
        queue.post("dropped2", 1_000L)
        assertEquals(head, queue.observe().value?.id)

        queue.dismiss(head)
        assertNull(queue.observe().value)

        val next = checkNotNull(queue.post("fresh", 1_000L))
        assertEquals(next, queue.observe().value?.id)
        assertEquals(0, queue.observe().value?.omitted)
    }

    @Test fun tapVsExpiryRaceAdvancesExactlyOnce() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = scheduler)

        val id1 = checkNotNull(queue.post("first", 2_000L))
        val id2 = checkNotNull(queue.post("second", 2_000L))
        val id3 = checkNotNull(queue.post("third", 2_000L))

        assertTrue(queue.present(id1, PresentationToken.next()))
        val timer1 = scheduler.scheduled[0]

        // Tap dismisses id1; even if timer1 still fires afterward, id2 stays head.
        queue.dismiss(id1)
        assertTrue(timer1.cancelled)
        timer1.fireEvenIfCancelled()
        assertEquals(id2, queue.observe().value?.id)

        // Repeated dismiss of id1 is a no-op.
        queue.dismiss(id1)
        assertEquals(id2, queue.observe().value?.id)

        // Expiry of id2 wins; a late tap for id2 must not dismiss id3.
        assertTrue(queue.present(id2, PresentationToken.next()))
        val timer2 = scheduler.scheduled[1]
        timer2.fireIfActive()
        assertEquals(id3, queue.observe().value?.id)
        queue.dismiss(id2)
        assertEquals(id3, queue.observe().value?.id)
    }

    @Test fun oldExpiryIgnoredAfterPauseAndResumeEvenWithSameToken() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = scheduler)

        val id1 = checkNotNull(queue.post("first", 2_000L))
        val id2 = checkNotNull(queue.post("second", 2_000L))
        val token = PresentationToken.next()

        assertTrue(queue.present(id1, token))
        val firstTimer = scheduler.scheduled[0]
        clock.advance(750L)
        queue.hide(token)
        assertTrue(firstTimer.cancelled)
        assertEquals(1_250L, queue.observe().value?.remainingMs)
        assertFalse(checkNotNull(queue.observe().value).presenting)

        // Re-present same id with the same token -> remaining delay is 1_250ms.
        assertTrue(queue.present(id1, token))
        val secondTimer = scheduler.scheduled[1]
        assertEquals(1_250L, secondTimer.delayMs)

        // Late expiry from first lease must be ignored.
        firstTimer.fireEvenIfCancelled()
        assertEquals(id1, queue.observe().value?.id)

        // Current expiry advances to id2.
        secondTimer.fireIfActive()
        assertEquals(id2, queue.observe().value?.id)
        assertFalse(checkNotNull(queue.observe().value).presenting)
    }

    @Test fun rotationHandoffDeductsTimeAndIgnoresLateOldHideAndExpiry() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = scheduler)

        val id1 = checkNotNull(queue.post("first", 3_000L))
        val id2 = checkNotNull(queue.post("second", 2_000L))
        val t1 = PresentationToken.next()
        val t2 = PresentationToken.next()

        assertTrue(queue.present(id1, t1))
        val timer1 = scheduler.scheduled[0]
        clock.advance(1_200L)

        // Repeating present with same token is idempotent.
        assertTrue(queue.present(id1, t1))
        assertEquals(1, scheduler.scheduled.size)

        // Handoff to T2 deducts 1,200ms and cancels T1's timer.
        assertTrue(queue.present(id1, t2))
        assertTrue(timer1.cancelled)
        assertEquals(2, scheduler.scheduled.size)
        val timer2 = scheduler.scheduled[1]
        assertEquals(1_800L, timer2.delayMs)
        assertEquals(1_800L, queue.observe().value?.remainingMs)
        assertTrue(checkNotNull(queue.observe().value).presenting)

        // Late hide/expiry from T1 are complete no-ops.
        clock.advance(500L)
        queue.hide(t1)
        timer1.fireEvenIfCancelled()
        assertEquals(id1, queue.observe().value?.id)
        assertTrue(checkNotNull(queue.observe().value).presenting)
        assertFalse(timer2.cancelled)

        // Valid expiry from T2 advances to id2.
        timer2.fireIfActive()
        assertEquals(id2, queue.observe().value?.id)
    }

    @Test fun handoffOrHideAtZeroRemainingAdvancesWithoutScheduling() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = scheduler)

        val id1 = checkNotNull(queue.post("first", 1_000L))
        val id2 = checkNotNull(queue.post("second", 1_000L))
        val t1 = PresentationToken.next()
        val t2 = PresentationToken.next()

        assertTrue(queue.present(id1, t1))
        clock.advance(1_000L)
        assertFalse(queue.present(id1, t2))
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(id2, queue.observe().value?.id)

        assertTrue(queue.present(id2, t2))
        clock.advance(1_500L)
        queue.hide(t2)
        assertNull(queue.observe().value)
    }

    @Test fun parentJobCancellationClosesQueueAndRejectsLatePosts() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val job = SupervisorJob()
        val scope = CoroutineScope(job)
        val queue = NoticeQueue<String>(clock = clock::read, parentScope = scope, scheduler = scheduler)

        val id = checkNotNull(queue.post("hello", 2_000L))
        assertTrue(queue.present(id, PresentationToken.next()))
        val timer = scheduler.scheduled[0]

        scope.cancel()
        assertTrue(queue.closed)
        assertTrue(timer.cancelled)
        assertNull(queue.observe().value)
        assertNull(queue.post("late", 2_000L))
        assertFalse(queue.present(id, PresentationToken.next()))
    }

    @Test fun alreadyCancelledParentScopeClosesCleanlyAtConstruction() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val scope = CoroutineScope(SupervisorJob())
        scope.cancel()

        val queue = NoticeQueue<String>(clock = clock::read, parentScope = scope, scheduler = scheduler)
        assertTrue(queue.closed)
        assertNull(queue.observe().value)
        assertNull(queue.post("rejected", 1_000L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonPositiveZeroDurationRejected() {
        val clock = FakeClock()
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = FakeScheduler(clock))
        queue.post("bad", 0L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeDurationRejected() {
        val clock = FakeClock()
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = FakeScheduler(clock))
        queue.post("bad", -5L)
    }

    @Test fun closeIsIdempotentClearsStateAndStopsFutureWork() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(maxWaiting = 1, clock = clock::read, scheduler = scheduler)

        val id = checkNotNull(queue.post("head", 2_000L))
        queue.post("w1", 1_000L)
        queue.post("w2", 1_000L) // omitted = 1
        assertTrue(queue.present(id, PresentationToken.next()))
        val timer = scheduler.scheduled[0]

        queue.close()
        queue.close()
        assertTrue(queue.closed)
        assertEquals(1, timer.closeCount)
        assertNull(queue.observe().value)
        assertNull(queue.post("after-close", 1_000L))
        timer.fireEvenIfCancelled()
        queue.dismiss(id)
        queue.clear()
        assertNull(queue.observe().value)
    }

    @Test fun clearEmptiesQueueWithoutClosing() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(maxWaiting = 1, clock = clock::read, scheduler = scheduler)

        val id1 = checkNotNull(queue.post("head", 2_000L))
        queue.post("w1", 1_000L)
        queue.post("w2", 1_000L) // omitted = 1
        assertTrue(queue.present(id1, PresentationToken.next()))
        val timer = scheduler.scheduled[0]

        queue.clear()
        assertFalse(queue.closed)
        assertTrue(timer.cancelled)
        assertNull(queue.observe().value)

        val fresh = checkNotNull(queue.post("fresh", 1_500L))
        val receipt = checkNotNull(queue.observe().value)
        assertEquals(fresh, receipt.id)
        assertEquals(0, receipt.omitted)
        assertFalse(receipt.presenting)
    }

    @Test fun queuesAreIsolatedWithGloballyUniqueIdsAndTokens() {
        val clock = FakeClock()
        val schedulerA = FakeScheduler(clock)
        val schedulerB = FakeScheduler(clock)
        val queueA = NoticeQueue<String>(clock = clock::read, scheduler = schedulerA)
        val queueB = NoticeQueue<String>(clock = clock::read, scheduler = schedulerB)

        val idA = checkNotNull(queueA.post("a", 2_000L))
        val idB = checkNotNull(queueB.post("b", 2_000L))
        assertNotEquals(idA, idB)

        val tokenA = PresentationToken.next()
        val tokenB = PresentationToken.next()
        assertNotEquals(tokenA, tokenB)

        assertFalse(queueA.present(idB, tokenA))
        queueA.dismiss(idB)
        assertEquals(idB, queueB.observe().value?.id)

        assertTrue(queueB.present(idB, tokenB))
        queueA.close()
        assertTrue(queueA.closed)
        assertFalse(queueB.closed)
        assertEquals(idB, queueB.observe().value?.id)
        assertTrue(checkNotNull(queueB.observe().value).presenting)
    }

    @Test fun synchronousSchedulerFiringImmediatelyDoesNotDeadlockOrLeakHandle() {
        var returnedHandleClosed = false
        val immediateScheduler = NoticeScheduler { _, task ->
            task()
            AutoCloseable { returnedHandleClosed = true }
        }
        val clock = FakeClock()
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = immediateScheduler)

        val id1 = checkNotNull(queue.post("first", 1_000L))
        val id2 = checkNotNull(queue.post("second", 2_000L))

        assertTrue(queue.present(id1, PresentationToken.next()))
        assertTrue(returnedHandleClosed)
        val head = checkNotNull(queue.observe().value)
        assertEquals(id2, head.id)
        assertFalse(head.presenting)
    }

    @Test fun throwingSchedulerRevertsHeadToPending() {
        var shouldThrow = true
        val clock = FakeClock()
        val fake = FakeScheduler(clock)
        val flakyScheduler = NoticeScheduler { delayMs, task ->
            if (shouldThrow) error("scheduler boom")
            fake.schedule(delayMs, task)
        }
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = flakyScheduler)

        val id = checkNotNull(queue.post("retry-me", 2_000L))
        val failure = runCatching { queue.present(id, PresentationToken.next()) }.exceptionOrNull()
        assertEquals("scheduler boom", failure?.message)
        val afterFailure = checkNotNull(queue.observe().value)
        assertEquals(id, afterFailure.id)
        assertFalse(afterFailure.presenting)

        shouldThrow = false
        assertTrue(queue.present(id, PresentationToken.next()))
        assertTrue(checkNotNull(queue.observe().value).presenting)
        assertEquals(1, fake.scheduled.size)
    }

    @Test fun concurrentPostingIsSerializedWithoutLossOrCorruption() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val threads = 8
        val perThread = 25
        val total = threads * perThread
        val queue = NoticeQueue<Int>(maxWaiting = total, clock = clock::read, scheduler = scheduler)

        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until threads).map { t ->
                CompletableFuture.supplyAsync({
                    ready.countDown()
                    start.await()
                    (0 until perThread).map { i ->
                        checkNotNull(queue.post(t * perThread + i, 1_000L))
                    }
                }, pool)
            }
            ready.await()
            start.countDown()
            val allIds = futures.flatMap { it.get() }
            assertEquals(total, allIds.toSet().size)
        } finally {
            pool.shutdownNow()
        }

        val drained = mutableListOf<Int>()
        while (true) {
            val head = queue.observe().value ?: break
            drained += head.value
            queue.dismiss(head.id)
        }
        assertEquals(total, drained.size)
        assertEquals((0 until total).toSet(), drained.toSet())
    }

    @Test fun coroutineNoticeSchedulerCancelsPendingTask() = runBlocking {
        val fired = CompletableDeferred<Unit>()
        val scheduler = coroutineNoticeScheduler(this)
        val handle = scheduler.schedule(60_000L) { fired.complete(Unit) }
        yield()
        handle.close()
        yield()
        assertFalse(fired.isCompleted)
    }

    @Test fun monotonicMillisIsNonDecreasing() {
        val first = monotonicMillis()
        val second = monotonicMillis()
        assertNotNull(first)
        assertTrue(second >= first)
    }

    @Test fun observeReturnsStableCachedStateFlowInstance() {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val queue = NoticeQueue<String>(clock = clock::read, scheduler = scheduler)

        val initial = queue.observe()
        assertSame(initial, queue.observe())

        val id = checkNotNull(queue.post("ready", 1_000L))
        assertSame(initial, queue.observe())
        assertEquals("ready", initial.value?.value)

        val token = PresentationToken.next()
        assertTrue(queue.present(id, token))
        assertSame(initial, queue.observe())

        queue.hide(token)
        assertSame(initial, queue.observe())

        queue.dismiss(id)
        assertSame(initial, queue.observe())

        queue.close()
        assertSame(initial, queue.observe())
        assertNull(initial.value)
    }
}
