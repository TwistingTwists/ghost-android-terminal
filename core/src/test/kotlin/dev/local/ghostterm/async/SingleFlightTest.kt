package dev.local.ghostterm.async

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class SingleFlightTest {
    @Test fun rejectsConcurrentLaunchesAndDropsStaleCommits() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val commits = mutableListOf<String>()
        var cancelled = 0
        val runner = SingleFlight(this, Dispatchers.Unconfined)
        lateinit var first: SingleFlight.Attempt

        assertTrue(runner.launch(onCancel = { cancelled++ }) {
            first = this
            commit {
                commits += "live"
                started.complete(Unit)
            }
            gate.await()
        })
        assertTrue(runner.active)
        assertFalse(runner.launch { fail("must not run concurrently") })
        started.await()
        runner.cancel()
        runner.stop()
        assertEquals(1, cancelled)
        assertFalse(runner.active)

        // Late commit from the cancelled attempt is ignored even when a new attempt starts.
        first.commit { commits += "stale" }
        val secondDone = CompletableDeferred<Unit>()
        assertTrue(runner.launch {
            commit {
                commits += "second"
                secondDone.complete(Unit)
            }
            secondDone.await()
        })
        secondDone.await()
        yield()
        assertEquals(listOf("live", "second"), commits)
    }

    @Test fun errorReportsOnceAndReturnsToIdle() = runBlocking {
        val reported = CompletableDeferred<String>()
        val runner = SingleFlight(this, Dispatchers.Unconfined)
        assertTrue(runner.launch(onError = { reported.complete(it.message.orEmpty()) }) {
            error("boom")
        })
        assertEquals("boom", reported.await())
        yield()
        assertFalse(runner.active)
        val nextDone = CompletableDeferred<Unit>()
        assertTrue(runner.launch { nextDone.complete(Unit) })
        nextDone.await()
        yield()
        assertFalse(runner.active)
    }

    @Test fun closeIsTerminalAndSuppressesCancelCallback() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var cancelCalls = 0
        val runner = SingleFlight(this, Dispatchers.Unconfined)
        assertTrue(runner.launch(onCancel = { cancelCalls++ }) {
            started.complete(Unit)
            gate.await()
        })
        started.await()
        runner.close()
        assertTrue(runner.closed)
        assertFalse(runner.active)
        assertFalse(runner.launch { fail("closed runner must reject launch") })
        yield()
        assertEquals(0, cancelCalls)
    }
}
