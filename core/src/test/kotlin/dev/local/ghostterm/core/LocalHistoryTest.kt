package dev.local.ghostterm.core

import org.junit.Assert.*
import org.junit.Test

class LocalHistoryTest {
    @Test fun readingSurvivesRetriesAndFailedRefresh() {
        var captures = 0
        var ready = false
        val history = LocalHistory({
            captures++
            ReadingPage(listOf("first", "second", "third"), 2)
        }, { ready })
        history.freeze()
        val page = requireNotNull(history.observe().value)
        page.anchor(1, 17)
        history.freeze()
        assertFalse(history.refresh())
        assertSame(page, history.observe().value)
        assertEquals(1, page.row)
        assertEquals(17, page.offset)
        assertEquals(1, captures)
        ready = true
        assertTrue(history.refresh())
        assertNull(history.observe().value)
        history.freeze()
        assertEquals(2, captures)
        history.dismiss()
        assertNull(history.observe().value)
    }
}
