package dev.local.ghostterm.ui.workspace

import kotlinx.coroutines.CompletableDeferred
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
