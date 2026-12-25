package dev.local.ghostterm.link

import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkLifetime
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.RouteChanges
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.asCoroutineDispatcher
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
        val routeTasks = mutableListOf<Runnable>()
        val changes = RouteChanges<String, Boolean>(
            route = { routes.add(it) },
            changed = { checks++ },
            schedule = { tasks.add(it) },
            cancel = { tasks.remove(it) },
            scheduleRoute = { routeTasks.add(it) },
            cancelRoute = { routeTasks.remove(it) },
        )
        // Transition to Offline and let it settle.
        changes.select(null)
        routeTasks.single().run()
        routeTasks.clear()
        // Genuine Offline -> Online reconnects immediately (leading edge) with no pending timer.
        changes.select(1)
        assertTrue(changes.accepts(1))
        assertTrue(routeTasks.isEmpty())
        repeat(100) { changes.capabilities(1, true) }
        assertTrue(tasks.isEmpty())
        changes.links(1, "a")
        changes.links(1, "b")
        changes.capabilities(1, false)
        tasks.single().run()
        tasks.clear()
        // Switch to 2: accepts(2) is immediate, late lost(1) is ignored, close() cancels pending route.
        changes.select(2)
        assertTrue(changes.accepts(2))
        assertFalse(changes.accepts(1))
        changes.lost(1)
        assertTrue(changes.accepts(2))
        routeTasks.single().run()
        routeTasks.clear()
        changes.close()
        changes.lost(2)
        assertEquals(listOf(null, 1L, 2L), routes)
        assertEquals(1, checks)
        assertTrue(tasks.isEmpty())
        assertTrue(routeTasks.isEmpty())
    }

    @Test fun routeFlappingCoalescesIntoSingleNotificationWhileUpdatingAcceptsImmediately() {
        val routes = mutableListOf<Long?>()
        val routeTasks = mutableListOf<Runnable>()
        val changes = RouteChanges<String, Boolean>(
            route = { routes.add(it) },
            changed = {},
            schedule = { tasks.add(it) },
            cancel = { tasks.remove(it) },
            scheduleRoute = { routeTasks.add(it) },
            cancelRoute = { routeTasks.remove(it) },
        )
        // 50 rapid Online <-> Online handoffs coalesce to 1 notification.
        for (i in 1L..50L) {
            changes.select(i)
            assertTrue("accepts($i) must update immediately", changes.accepts(i))
            if (i > 1L) assertFalse(changes.accepts(i - 1L))
        }
        assertEquals(0, routes.size)
        assertEquals(1, routeTasks.size)
        routeTasks.removeFirst().run()
        assertEquals(listOf<Long?>(50L), routes)

        // 50 rapid Online <-> Offline <-> Online flaps ALSO coalesce to 1 notification.
        for (i in 1..50) {
            val next = if (i % 2 == 1) null else (100L + i)
            changes.select(next)
            if (next == null) assertFalse(changes.accepts(50L)) else assertTrue(changes.accepts(next))
        }
        assertEquals(1, routes.size)
        assertEquals(1, routeTasks.size)
        routeTasks.removeFirst().run()
        assertEquals(listOf<Long?>(50L, 150L), routes)
        changes.close()
    }

    @Test fun routeFlushCancelsSupersededLinkRefresh() {
        val routes = mutableListOf<Long?>()
        var checks = 0
        val routeTasks = mutableListOf<Runnable>()
        val changes = RouteChanges<String, Boolean>(
            route = { routes.add(it) },
            changed = { checks++ },
            schedule = { tasks.add(it) },
            cancel = { tasks.remove(it) },
            scheduleRoute = { routeTasks.add(it) },
            cancelRoute = { routeTasks.remove(it) },
        )
        changes.select(7L)
        changes.links(7L, "v4")
        changes.links(7L, "v4+v6")
        assertEquals(1, tasks.size)
        assertEquals(1, routeTasks.size)

        // When the debounced route flush runs, it supersedes the pending link refresh.
        routeTasks.removeFirst().run()
        assertEquals(listOf<Long?>(7L), routes)
        assertEquals(0, checks)
        assertTrue(tasks.isEmpty())
        changes.close()
    }

    @Test fun linkAccessDispatchesNetworkChangedOffCallerThreadAndCoalescesBursts() {
        val ioExecutor = Executors.newFixedThreadPool(2) { r -> Thread(r, "test-link-io").apply { isDaemon = true } }
        val io = ioExecutor.asCoroutineDispatcher()
        val callerThread = Thread.currentThread()
        val callEntered = CountDownLatch(1)
        val releaseCall = CountDownLatch(1)
        val firstNetworkEntered = CountDownLatch(1)
        val releaseFirstNetwork = CountDownLatch(1)
        val secondNetworkDone = CountDownLatch(1)
        val networkCalls = AtomicInteger(0)
        val networkThread = AtomicReference<Thread?>(null)
        val callsAfterClose = AtomicInteger(0)
        val isClosed = AtomicBoolean(false)

        val access = LinkAccess(
            seed = ByteArray(32) { 1 },
            io = io,
            invokeNative = { _, _, op, _, _, _, _ ->
                when (op) {
                    LinkOp.Open -> "77"
                    LinkOp.Close -> ""
                    LinkOp.Attach -> {
                        callEntered.countDown()
                        check(releaseCall.await(5, TimeUnit.SECONDS))
                        ""
                    }
                    LinkOp.Network -> {
                        if (isClosed.get()) callsAfterClose.incrementAndGet()
                        networkThread.set(Thread.currentThread())
                        val count = networkCalls.incrementAndGet()
                        if (count == 1) {
                            firstNetworkEntered.countDown()
                            check(releaseFirstNetwork.await(5, TimeUnit.SECONDS))
                        } else if (count == 2) {
                            secondNetworkDone.countDown()
                        }
                        ""
                    }
                    else -> ""
                }
            },
        )
        val activeCall = Thread {
            runCatching { access.call("ticket", LinkOp.Attach, "arg") }
        }.apply { start() }
        try {
            assertTrue(callEntered.await(5, TimeUnit.SECONDS))

            // Burst 20 route/address updates from callerThread while first JNI is blocked:
            // must return immediately off callerThread and coalesce the remaining 19 into 1 trailing call.
            access.updateRoute(1L)
            assertTrue(firstNetworkEntered.await(5, TimeUnit.SECONDS))
            assertNotSame("LinkOp.Network must run off caller thread", callerThread, networkThread.get())

            repeat(19) { access.addressesChanged() }
            releaseFirstNetwork.countDown()

            assertTrue(secondNetworkDone.await(5, TimeUnit.SECONDS))
            assertEquals("19 overlapping updates must coalesce into 1 trailing JNI call", 2, networkCalls.get())

            isClosed.set(true)
            access.close()
            access.updateRoute(2L)
            access.networkChanged()
            assertEquals(0, callsAfterClose.get())
        } finally {
            releaseFirstNetwork.countDown()
            releaseCall.countDown()
            access.close()
            activeCall.join(5_000)
            io.close()
            ioExecutor.shutdownNow()
        }
    }
}
