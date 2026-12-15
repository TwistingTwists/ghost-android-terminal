package dev.local.ghostterm.runtime

import org.junit.Assert.*
import org.junit.Test

class PtyPhaseTest {
    @Test fun stoppingDefersDestructionOnlyWhilePumpOwnsEngine() {
        val running = PtyPhase.Created.start()
        assertEquals(PtyPhase.Destroyed, running.stop().stop().finish())
        assertEquals(PtyPhase.Destroyed, PtyPhase.Created.stop())
        assertEquals(PtyPhase.Destroyed, running.finish().restart().stop())
        assertThrows(IllegalStateException::class.java) { running.restart() }
        assertThrows(IllegalStateException::class.java) { running.finish().restart().restart() }
        assertThrows(IllegalStateException::class.java) { PtyPhase.Destroyed.start() }
    }
}
