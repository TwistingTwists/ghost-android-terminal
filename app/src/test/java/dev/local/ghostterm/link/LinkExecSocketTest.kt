package dev.local.ghostterm.link

import dev.local.ghostterm.link.model.Host
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LinkExecSocketTest {
    private val hosts = listOf(
        Host("aaaa1111bbbb2222", "MacBook", "ticket-1"),
        Host("cccc3333dddd4444", "Devbox", "ticket-2"),
    )

    @Test
    fun resolvesByCaseInsensitiveLabelOrIdPrefix() {
        assertEquals("MacBook", resolveHost(hosts, "macbook").label)
        assertEquals("Devbox", resolveHost(hosts, "cccc3333").label)
    }

    @Test
    fun rejectsUnknownOrAmbiguousHost() {
        assertThrows(IllegalArgumentException::class.java) { resolveHost(hosts, "missing") }
        val dupes = listOf(
            Host("1111aaaa", "dev", "t1"),
            Host("1111bbbb", "dev", "t2"),
        )
        assertThrows(IllegalArgumentException::class.java) { resolveHost(dupes, "dev") }
        assertThrows(IllegalArgumentException::class.java) { resolveHost(dupes, "1111") }
    }
}
