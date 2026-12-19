package dev.local.ghostterm.async

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class SingleFlightTest {
    @Test fun failedStartFinishesOnceAndAllowsRetry() = runBlocking {
        val runner = SingleFlight(this)
        var finishes = 0
        val failure = runCatching {
            runner.launch<Unit>(onStart = { error("start failed") }, onFinish = { finishes++ }) {
                fail("Task entered after failed start")
            }
        }.exceptionOrNull()
        assertEquals("start failed", failure?.message)
        assertEquals(1, finishes)
        assertFalse(runner.active)
        assertTrue(runner.launch { Unit })
    }

    @Test fun rejectsConcurrentLaunchesAndDropsStaleCommits() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val commits = mutableListOf<String>()
        var starts = 0
        var cancelled = 0
        var finished = 0
        val runner = SingleFlight(this, Dispatchers.IO)
        lateinit var first: SingleFlight.Attempt

        assertTrue(runner.launch(
            onStart = { starts++ },
            onCancel = { cancelled++ },
            onFinish = { finished++ },
        ) {
            first = this
            commit {
                commits += "live"
                started.complete(Unit)
            }
            gate.await()
        })
        assertTrue(runner.active)
        assertFalse(runner.launch(onStart = { starts++ }) { fail("must not run concurrently") })
        assertEquals(1, starts)
        started.await()
        runner.cancel()
        // Immediately after cancel(), before unwinding completes, commits from first are dropped.
        assertFalse(first.isCurrent)
        first.commit { commits += "during-unwind" }
        runner.stop()
        assertEquals(1, cancelled)
        assertEquals(1, finished)
        assertFalse(runner.active)

        // Late commit from the cancelled attempt is ignored even when a new attempt starts.
        first.commit { commits += "stale" }
        val committed = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<String>()
        assertTrue(runner.launch(onSuccess = { secondDone.complete(it) }) {
            val value = io {
                commit {
                    commits += "from-io"
                    committed.complete(Unit)
                }
                committed.await()
                "second"
            }
            value
        })
        assertEquals("second", secondDone.await())
        yield()
        assertEquals(listOf("live", "from-io"), commits)
        assertFalse(runner.active)
    }

    @Test fun cancelBeforeFirstExecutionResetsStateAndRunsCallbacks() = runBlocking {
        var started = 0
        var cancelled = 0
        var finished = 0
        val runner = SingleFlight(this, Dispatchers.IO)

        // runBlocking queues the launched coroutine; stop() cancels it before it enters try.
        assertTrue(runner.launch(
            onStart = { started++ },
            onCancel = { cancelled++ },
            onFinish = { finished++ },
        ) {
            fail("cancelled before first execution")
        })
        runner.stop()
        assertEquals(1, started)
        assertEquals(1, cancelled)
        assertEquals(1, finished)
        assertFalse(runner.active)

        // Runner must remain usable after pre-execution cancel.
        val done = CompletableDeferred<Int>()
        assertTrue(runner.launch(onSuccess = { done.complete(it) }) { io { 42 } })
        assertEquals(42, done.await())
        yield()
        assertFalse(runner.active)
    }

    @Test fun cancelWhileTaskReturnsNormallyRunsCancelNotSuccess() = runBlocking {
        val inTask = CompletableDeferred<Unit>()
        var succeeded = 0
        var cancelled = 0
        var finished = 0
        val runner = SingleFlight(this, Dispatchers.IO)

        assertTrue(runner.launch(
            onSuccess = { succeeded++ },
            onCancel = { cancelled++ },
            onFinish = { finished++ },
        ) {
            inTask.complete(Unit)
            // Suspend once, swallow nothing — wait via a non-cancellable check by cancelling before return
            runner.cancel()
            "ignored-result"
        })
        inTask.await()
        yield()
        assertEquals(0, succeeded)
        assertEquals(1, cancelled)
        assertEquals(1, finished)
        assertFalse(runner.active)
    }

    @Test fun cancelledScopeRejectsLaunchWithoutOnStart() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.cancel()
        val runner = SingleFlight(scope, Dispatchers.IO)
        var started = 0
        var cancelled = 0
        var finished = 0

        assertFalse(runner.launch(
            onStart = { started++ },
            onCancel = { cancelled++ },
            onFinish = { finished++ },
        ) {
            fail("must not run on cancelled scope")
        })
        assertEquals(0, started)
        assertEquals(0, cancelled)
        assertEquals(0, finished)
        assertFalse(runner.active)
    }

    @Test fun errorReportsOnceAndReturnsToIdle() = runBlocking {
        val reported = CompletableDeferred<String>()
        var finished = 0
        val runner = SingleFlight(this, Dispatchers.IO)
        assertTrue(runner.launch(
            onError = { reported.complete(it.message.orEmpty()) },
            onFinish = { finished++ },
        ) {
            io { error("boom") }
        })
        assertEquals("boom", reported.await())
        yield()
        assertEquals(1, finished)
        assertFalse(runner.active)

        val nextDone = CompletableDeferred<String>()
        assertTrue(runner.launch(onSuccess = { nextDone.complete(it) }) { "ok" })
        assertEquals("ok", nextDone.await())
        yield()
        assertFalse(runner.active)
    }

    @Test fun closeIsTerminalSuppressesCancelButStillRunsFinish() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        var cancelCalls = 0
        var successCalls = 0
        val runner = SingleFlight(this, Dispatchers.IO)
        assertTrue(runner.launch(
            onSuccess = { successCalls++ },
            onCancel = { cancelCalls++ },
            onFinish = { finished.complete(Unit) },
        ) {
            started.complete(Unit)
            gate.await()
        })
        started.await()
        runner.close()
        assertTrue(runner.closed)
        assertFalse(runner.active)
        assertFalse(runner.launch { fail("closed runner must reject launch") })
        finished.await()
        assertEquals(0, cancelCalls)
        assertEquals(0, successCalls)
    }

    @Test fun closeBeforeFirstExecutionStillRunsFinish() = runBlocking {
        var cancelCalls = 0
        val finished = CompletableDeferred<Unit>()
        val runner = SingleFlight(this, Dispatchers.IO)
        assertTrue(runner.launch(
            onCancel = { cancelCalls++ },
            onFinish = { finished.complete(Unit) },
        ) {
            fail("closed before first execution")
        })
        runner.close()
        assertTrue(runner.closed)
        assertFalse(runner.active)
        finished.await()
        assertEquals(0, cancelCalls)
    }

    @Test fun closeAndJoinCancelsWaitsSkipsOnCancelAndIsIdempotent() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var unwound = false
        var cancelCalls = 0
        var finishCalls = 0
        val runner = SingleFlight(this, Dispatchers.IO)

        assertTrue(runner.launch(
            onCancel = { cancelCalls++ },
            onFinish = { finishCalls++ },
        ) {
            started.complete(Unit)
            try {
                gate.await()
            } finally {
                unwound = true
            }
        })
        started.await()
        runner.closeAndJoin()
        assertTrue(unwound)
        assertTrue(runner.closed)
        assertFalse(runner.active)
        assertEquals(0, cancelCalls)
        assertEquals(1, finishCalls)
        assertFalse(runner.launch { fail("closed runner must reject launch") })

        // Repeated closeAndJoin is safe.
        runner.closeAndJoin()
        assertEquals(0, cancelCalls)
        assertEquals(1, finishCalls)
    }

    @Test fun closeAndJoinWhenIdleClosesAndRejectsFutureLaunches() = runBlocking {
        val runner = SingleFlight(this)
        runner.closeAndJoin()
        assertTrue(runner.closed)
        assertFalse(runner.active)
        assertFalse(runner.launch { fail("closed runner must reject launch") })
    }
}
