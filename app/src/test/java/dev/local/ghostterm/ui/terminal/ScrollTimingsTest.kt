package dev.local.ghostterm.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class ScrollTimingsTest {
    private val Long.ms: Long get() = this * 1_000_000L

    @Test fun finishWithoutStartIsIgnored() {
        val sampler = ScrollTimingSampler()
        assertEquals(ScrollTimingSampler.INITIAL_LABEL, sampler.finish(100L.ms, reused = 10, rows = 20))
        assertEquals(ScrollTimingSampler.INITIAL_LABEL, sampler.label)
    }

    @Test fun reportsRollingStatsAcrossZeroAndNegativeNanoTimeClocks() {
        val sampler = ScrollTimingSampler()
        // First draw seeds the window at -500 ms (negative nanoTime is legal on the JVM).
        sampler.start(-502L.ms)
        assertEquals(ScrollTimingSampler.INITIAL_LABEL, sampler.finish(-500L.ms, reused = 5, rows = 10))

        // Two draws over 500 ms: 2 ms and 4 ms draw cost -> 3000 µs/draw, 4 draws/s, 75% reused.
        sampler.start(-252L.ms)
        assertEquals(ScrollTimingSampler.INITIAL_LABEL, sampler.finish(-250L.ms, reused = 6, rows = 10))

        sampler.start(-4L.ms)
        val reported = sampler.finish(0L, reused = 9, rows = 10)
        assertEquals("4 draws/s   3000 µs/draw   75% rows reused", reported)
    }

    @Test fun staleGapOverOneSecondResetsWindowWithoutCorruptingLabel() {
        val sampler = ScrollTimingSampler()
        sampler.start(0L)
        sampler.finish(1L.ms, reused = 1, rows = 1)

        // Next draw arrives 2 seconds later -> resets window, keeps prior label.
        sampler.start(2_000L.ms)
        assertEquals(ScrollTimingSampler.INITIAL_LABEL, sampler.finish(2_001L.ms, reused = 10, rows = 10))

        // 500 ms later with 1 frame taking 1 ms -> 2 draws/s, 1000 µs/draw, 50% rows reused.
        sampler.start(2_500L.ms)
        assertEquals(
            "2 draws/s   1000 µs/draw   50% rows reused",
            sampler.finish(2_501L.ms, reused = 5, rows = 10),
        )
    }
}
