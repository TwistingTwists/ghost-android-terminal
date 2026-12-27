package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.ui.workspace.ImeGridGate.Insets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class KeyboardGateTest {
    @Test fun coveredWithoutKeyboardNeverRequestsOne() = runBlocking {
        val gate = KeyboardGate()
        gate.cover(0)
        gate.restore({ fail() }, { fail() }, { fail() })
        assertTrue(gate.ready)
    }

    @Test fun nestedCoversKeepTheReaderHeightAndSuppressStaleDelivery() = runBlocking {
        val gate = KeyboardGate()
        gate.cover(342)
        gate.cover(0)
        gate.restore({}, { minimum ->
            assertEquals(342, minimum)
            gate.cover(1)
        }, { fail("Covered views must not resize the shell") })
        assertFalse(gate.ready)
        var deliveries = 0
        gate.restore({}, { assertEquals(342, it) }, { deliveries++ })
        gate.restore({ fail() }, { fail() }, { deliveries++ })
        assertTrue(gate.ready)
        assertEquals(1, deliveries)
    }

    @Test fun dismissingDuringRestoreClearsThePendingTarget() = runBlocking {
        val gate = KeyboardGate()
        gate.cover(211)
        val started = CompletableDeferred<Unit>()
        val job = launch {
            gate.restore({ started.complete(Unit) }, { awaitCancellation() }, { fail() })
        }
        started.await()
        gate.dismiss()
        job.cancelAndJoin()
        assertTrue(gate.ready)
        gate.restore({ fail() }, { fail() }, { fail() })
    }

    @Test fun cancelledRestoreLeavesTheOriginalTargetForTheNextView() = runBlocking {
        val gate = KeyboardGate()
        gate.cover(211)
        val started = CompletableDeferred<Unit>()
        val job = launch {
            gate.restore({ started.complete(Unit) }, { awaitCancellation() }, { fail() })
        }
        started.await()
        job.cancelAndJoin()
        assertFalse(gate.ready)
        val recreated = KeyboardGate(gate.pendingHeight)
        recreated.restore({}, { assertEquals(211, it) }, {})
        assertTrue(recreated.ready)
    }
}

class ImeGridGateTest {
    private val insets = MutableStateFlow(Insets(0, 0))
    private val gate = ImeGridGate { insets.value }
    private val layouts = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
    private val reports = Channel<Insets>(Channel.UNLIMITED)

    private suspend fun observe() {
        gate.observe(insets, awaitLayout = { moving ->
            assertEquals(insets.value.bottom != insets.value.target, moving)
            val layout = CompletableDeferred<Unit>()
            layouts.send(layout)
            layout.await()
        }, reportGrid = {
            assertTrue(gate.ready)
            reports.trySend(insets.value)
        })
    }

    private suspend fun change(height: Int, target: Int): CompletableDeferred<Unit> {
        insets.value = Insets(height, target)
        assertFalse(gate.ready)
        return layouts.receive()
    }

    private suspend fun settle(layout: CompletableDeferred<Unit>) {
        layout.complete(Unit)
        assertEquals(insets.value, reports.receive())
        assertTrue(gate.ready)
    }

    @Test fun openAndCloseOnlyReportTheFinalLayout() = runBlocking {
        val observer = launch { observe() }
        settle(layouts.receive())
        val opening = change(20, 320)
        val shown = change(320, 320)
        opening.complete(Unit)
        settle(shown)
        change(180, 0)
        settle(change(0, 0))
        observer.cancelAndJoin()
        assertFalse(gate.ready)
        assertTrue(reports.tryReceive().isFailure)
    }

    @Test fun reversalCancelsPendingLayoutAndDetachCancelsTheLastOne() = runBlocking {
        val observer = launch { observe() }
        settle(layouts.receive())
        val obsolete = change(320, 320)
        change(180, 0)
        obsolete.complete(Unit)
        val closing = change(0, 0)
        observer.cancelAndJoin()
        closing.complete(Unit)
        assertFalse(gate.ready)
        assertTrue(reports.tryReceive().isFailure)
    }

    @Test fun interruptedAnimationCanSettleBelowItsTarget() = runBlocking {
        val observer = launch { observe() }
        settle(layouts.receive())
        settle(change(210, 320))
        // The platform can update the target before the observer sees the next sample.
        insets.value = Insets(210, 210)
        assertFalse(gate.ready)
        settle(layouts.receive())
        observer.cancelAndJoin()
    }
}
