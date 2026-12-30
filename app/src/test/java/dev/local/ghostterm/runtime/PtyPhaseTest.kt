package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Readiness
import org.junit.Assert.*
import org.junit.Test

class PtyPhaseTest {
    @Test fun stoppingDefersDestructionOnlyWhilePumpOwnsEngine() {
        val running = PtyPhase.Created.start(wakeFd = 7)
        assertEquals(7, running.wakeFd)
        val stopping = running.stop()
        assertEquals(PtyPhase.Stopping(7), stopping)
        assertEquals(PtyPhase.Destroyed, stopping.stop().finish())
        assertEquals(PtyPhase.Destroyed, PtyPhase.Created.stop())
        assertEquals(PtyPhase.Destroyed, running.finish().restart().stop())
        assertThrows(IllegalStateException::class.java) { running.restart() }
        assertThrows(IllegalStateException::class.java) { running.finish().restart().restart() }
        assertThrows(IllegalStateException::class.java) { PtyPhase.Destroyed.start(wakeFd = 9) }
    }

    @Test fun frameGateKeepsHeldScreenOnTimeoutOrExitedChild() {
        val boundary = RepaintBoundary(10L, 0)
        val held = FrameGate.Live().hold()
        assertTrue(held is FrameGate.Held)
        val restartReveal = held.arm(Reveal(10L), boundary, fromRestart = true)
        assertTrue(restartReveal.holding)
        assertFalse((restartReveal.claimRestart() as FrameGate.Revealing).fromRestart)
        val (timedOut, publishTimeout) = restartReveal.settle(Readiness.Timeout, childAlive = true)
        assertTrue(timedOut is FrameGate.Held)
        assertFalse(publishTimeout)
        val (dead, publishDead) = restartReveal.settle(Readiness.Event, childAlive = false)
        assertTrue(dead is FrameGate.Held)
        assertFalse(publishDead)
        val (live, publishLive) = restartReveal.settle(Readiness.Idle, childAlive = true)
        assertTrue(live is FrameGate.Live)
        assertEquals(Readiness.Idle, live.verdict)
        assertTrue(publishLive)
        val liveReveal = FrameGate.Live().arm(Reveal(20L), boundary, fromRestart = false)
        val (stillLive, publishLiveTimeout) = liveReveal.settle(Readiness.Timeout, childAlive = true)
        assertTrue(stillLive is FrameGate.Live)
        assertFalse(publishLiveTimeout)
    }
}
