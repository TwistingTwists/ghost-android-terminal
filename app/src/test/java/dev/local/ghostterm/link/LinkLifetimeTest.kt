package dev.local.ghostterm.link

import dev.local.ghostterm.link.transport.LinkLifetime
import dev.local.ghostterm.link.transport.RouteChanges
import org.junit.Assert.*
import org.junit.Test

class LinkLifetimeTest {
    private val tasks = mutableListOf<Runnable>()
    private val released = mutableListOf<Long>()
    private var handles = 0L
    private val link = LinkLifetime({ ++handles }, { released.add(it) },
        { task, delay -> assertEquals(120_000L, delay); tasks.add(task) }, { tasks.remove(it) })

    @Test fun silentReaderSurvivesOtherWorkAndStaleTimers() {
        link.useConnection { }
        val stale = tasks.single()
        link.useConnection { reader ->
            link.useConnection { assertEquals(reader, it) }
            assertTrue(tasks.isEmpty())
            stale.run()
            assertTrue(released.isEmpty())
        }
        stale.run()
        assertTrue(released.isEmpty())
        tasks.single().run()
        assertEquals(listOf(1L), released)
        link.ifOpen { fail() }
        link.useConnection { assertEquals(2L, it) }
    }

    @Test fun failureReleasesAndLockClosesImmediately() {
        runCatching { link.useConnection { error("failed") } }
        assertEquals(1, tasks.size)
        link.useConnection { link.close() }
        link.close()
        assertEquals(listOf(1L), released)
        assertTrue(tasks.isEmpty())
        assertTrue(runCatching { link.useConnection {} }.isFailure)
    }

    @Test fun routeNoiseAndLateCallbacksDoNotWakeLink() {
        val routes = mutableListOf<Long?>()
        var checks = 0
        val changes = RouteChanges<String, Boolean>({ routes.add(it) }, { checks++ },
            { tasks.add(it) }, { tasks.remove(it) })
        changes.select(null)
        changes.select(1)
        repeat(100) { changes.capabilities(1, true) }
        assertTrue(tasks.isEmpty())
        changes.links(1, "a")
        changes.links(1, "b")
        changes.capabilities(1, false)
        tasks.single().run()
        changes.select(2)
        changes.lost(1)
        changes.close()
        changes.lost(2)
        assertEquals(listOf(null, 1L, 2L), routes)
        assertEquals(1, checks)
        assertTrue(tasks.isEmpty())
    }
}
