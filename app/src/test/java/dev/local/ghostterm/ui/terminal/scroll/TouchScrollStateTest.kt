package dev.local.ghostterm.ui.terminal.scroll

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchScrollStateTest {
    @Test fun scrollDirectionMapsDragDeltaWithoutSentinels() {
        assertEquals(ScrollDirection.Older, ScrollDirection.fromDelta(-0.5f))
        assertEquals(-1, ScrollDirection.Older.sign)
        assertEquals(ScrollDirection.Newer, ScrollDirection.fromDelta(0.5f))
        assertEquals(1, ScrollDirection.Newer.sign)
        assertNull(ScrollDirection.fromDelta(0f))
    }

    @Test fun applicationStateAccumulatesSubRowRemainderAcrossDirections() {
        val start = TouchScrollState.Application()
        val (s1, l1) = start.advance(39f, rowHeight = 40)
        assertEquals(0, l1)
        assertEquals(39f, s1.wheel, 0.001f)

        val (s2, l2) = s1.advance(45f, rowHeight = 40)
        assertEquals(2, l2)
        assertEquals(4f, s2.wheel, 0.001f)

        val (s3, l3) = s2.advance(-44f, rowHeight = 40)
        assertEquals(-1, l3)
        assertEquals(0f, s3.wheel, 0.001f)
    }

    @Test fun consumesTapOnlyAppliesToActiveContactThatCaughtFling() {
        assertFalse(TouchScrollState.Stopped.consumesTap)
        assertFalse(TouchScrollState.Coasting(travelScale = 1f).consumesTap)
        assertFalse(TouchScrollState.History(caughtFling = false).consumesTap)
        assertTrue(TouchScrollState.History(caughtFling = true).consumesTap)
        assertFalse(TouchScrollState.Application(caughtFling = false).consumesTap)
        assertTrue(TouchScrollState.Application(caughtFling = true).consumesTap)
    }
}
