package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.RESYNC_TIMEOUT_MS
import dev.local.ghostterm.core.Readiness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A reveal is the gate between "the bytes started arriving" and "publish the frame". The numbers
 * it is built on were measured in findings/01 section 7: a paint can be split across two
 * `consume()` calls 16 ms apart, the pump sleeps 16 ms and polls for 33 ms, and a full repaint
 * becomes visible 19–21 ms after the write.
 */
class RevealTest {
    private val armed = 1_000_000_000L

    @Test
    fun holdsUntilTheQuietWindowAfterAPaint() {
        val reveal = Reveal(armed)
        assertNull(reveal.decision(armed))
        reveal.observed(armed + 5.millis, arrived = true, prompted = false)
        assertNull(reveal.decision(armed + 30.millis))
        assertEquals(Readiness.Idle, reveal.decision(armed + 60.millis))
    }

    @Test
    fun aPaintSplitInTwoSettlesOnceAfterTheLastChunk() {
        val reveal = Reveal(armed)
        reveal.observed(armed + 5.millis, arrived = true, prompted = false)
        reveal.observed(armed + 21.millis, arrived = true, prompted = false)
        assertNull(reveal.decision(armed + 40.millis))
        assertEquals(Readiness.Idle, reveal.decision(armed + 75.millis))
    }

    @Test
    fun aPromptMarkSettlesWithoutWaitingForQuiet() {
        val reveal = Reveal(armed)
        reveal.observed(armed + 5.millis, arrived = true, prompted = true)
        assertEquals(Readiness.Event, reveal.decision(armed + 5.millis))
    }

    @Test
    fun aPromptMarkOnALaterChunkStillSettles() {
        val reveal = Reveal(armed)
        reveal.observed(armed + 5.millis, arrived = true, prompted = false)
        reveal.observed(armed + 9.millis, arrived = true, prompted = true)
        assertEquals(Readiness.Event, reveal.decision(armed + 9.millis))
    }

    @Test
    fun aProgramThatNeverStopsWritingEndsAtTheDeadline() {
        val reveal = Reveal(armed)
        var now = armed
        while (now - armed < limit - 10.millis) {
            now += 10.millis
            reveal.observed(now, arrived = true, prompted = false)
            assertNull(reveal.decision(now))
        }
        assertEquals(Readiness.Timeout, reveal.decision(armed + limit))
    }

    @Test
    fun aRemoteThatPaintsNothingEndsAtTheDeadline() {
        val reveal = Reveal(armed)
        assertNull(reveal.decision(armed + limit - 1))
        assertEquals(Readiness.Timeout, reveal.decision(armed + limit))
    }

    @Test
    fun theQuietWindowClearsThePumpFloor() {
        // Thread.sleep(16) after a read and poll(33) for the next one: 49 ms is the floor a
        // half-painted screen can hide in, so the window has to be longer than that.
        assertTrue(Reveal.Idle > 49.millis)
        assertTrue(limit > Reveal.Idle)
    }

    /** The deadline the shell gives a reveal, as the nanoseconds its clock is in. */
    private val limit = RESYNC_TIMEOUT_MS * 1_000_000L

    private val Int.millis: Long get() = this * 1_000_000L
}
