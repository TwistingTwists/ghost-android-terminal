package dev.local.ghostterm.link

import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkLifetime
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.RouteChanges
import dev.local.ghostterm.ui.terminal.SessionWork
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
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

    @Test fun linkAccessPushesRecoveryOnOpenAndChangeAndResumeOnlyWhenOpen() {
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-link-local").apply { isDaemon = true } }
        val io = ioExecutor.asCoroutineDispatcher()
        val calls = java.util.Collections.synchronizedList(mutableListOf<Triple<LinkOp, String, Long>>())
        val openedRecovery = CountDownLatch(1)
        val disabledRecovery = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val suspended = CountDownLatch(1)
        val attachEntered = CountDownLatch(1)
        val releaseAttach = CountDownLatch(1)
        val access = LinkAccess(
            seed = ByteArray(32) { 2 },
            io = io,
            invokeNative = { _, _, op, argument, _, _, scope ->
                calls += Triple(op, argument, scope)
                when (op) {
                    LinkOp.Open -> "9"
                    LinkOp.Attach -> {
                        attachEntered.countDown()
                        check(releaseAttach.await(5, TimeUnit.SECONDS))
                        ""
                    }
                    LinkOp.Recovery -> {
                        if (argument == "1") openedRecovery.countDown()
                        if (argument == "0") disabledRecovery.countDown()
                        ""
                    }
                    LinkOp.Resume -> {
                        resumed.countDown()
                        ""
                    }
                    LinkOp.Suspend -> {
                        suspended.countDown()
                        ""
                    }
                    else -> ""
                }
            },
        )
        fun drain() {
            val idle = CountDownLatch(1)
            ioExecutor.execute { idle.countDown() }
            assertTrue(idle.await(5, TimeUnit.SECONDS))
        }
        var activeCall: Thread? = null
        try {
            // Before Open, both settings are remembered and local ops are no-ops on the wire.
            access.recovery(true)
            access.resume()
            access.suspend()
            drain()
            assertTrue("No local op may run before Open: $calls", calls.isEmpty())

            activeCall = Thread {
                runCatching { access.call("ticket", LinkOp.Attach, "arg") }
            }.apply { start() }
            assertTrue(attachEntered.await(5, TimeUnit.SECONDS))
            assertTrue("Open must push stored adaptive recovery=1", openedRecovery.await(5, TimeUnit.SECONDS))
            assertEquals(LinkOp.Open, calls.first().first)
            val recovery = calls.first { it.first == LinkOp.Recovery }
            assertEquals("1", recovery.second)
            assertEquals(9L, recovery.third)

            access.recovery(false)
            assertTrue(disabledRecovery.await(5, TimeUnit.SECONDS))
            assertTrue(calls.any { it.first == LinkOp.Recovery && it.second == "0" && it.third == 9L })

            access.resume()
            assertTrue(resumed.await(5, TimeUnit.SECONDS))
            assertTrue(calls.any { it.first == LinkOp.Resume && it.third == 9L })

            access.suspend()
            assertTrue(suspended.await(5, TimeUnit.SECONDS))
            assertTrue(calls.any { it.first == LinkOp.Suspend && it.third == 9L })

            val beforeClose = calls.size
            access.close()
            access.recovery(true)
            access.resume()
            access.suspend()
            drain()
            assertEquals(beforeClose + 1, calls.size)
            assertEquals(LinkOp.Close, calls.last().first)
        } finally {
            access.close()
            releaseAttach.countDown()
            activeCall?.join(5_000)
            io.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test fun linkAccessCoalescesResumeAndRecoveryOnSerializedDispatcher() {
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-link-coalesce").apply { isDaemon = true } }
        val io = ioExecutor.asCoroutineDispatcher()
        val attachEntered = CountDownLatch(1)
        val releaseAttach = CountDownLatch(1)
        val resumeEntered = CountDownLatch(1)
        val releaseResume = CountDownLatch(1)
        val suspendEntered = CountDownLatch(1)
        val releaseSuspend = CountDownLatch(1)
        val recoveryEntered = CountDownLatch(1)
        val releaseRecovery = CountDownLatch(1)
        val openedRecovery = CountDownLatch(1)
        val blockNextRecovery = AtomicBoolean(false)
        val resumes = AtomicInteger(0)
        val suspends = AtomicInteger(0)
        val recoveries = java.util.Collections.synchronizedList(mutableListOf<String>())
        val access = LinkAccess(
            seed = ByteArray(32) { 4 },
            io = io,
            invokeNative = { _, _, op, argument, _, _, _ ->
                when (op) {
                    LinkOp.Open -> "12"
                    LinkOp.Attach -> {
                        attachEntered.countDown()
                        check(releaseAttach.await(5, TimeUnit.SECONDS))
                        ""
                    }
                    LinkOp.Resume -> {
                        if (resumes.incrementAndGet() == 1) {
                            resumeEntered.countDown()
                            check(releaseResume.await(5, TimeUnit.SECONDS))
                        }
                        ""
                    }
                    LinkOp.Suspend -> {
                        if (suspends.incrementAndGet() == 1) {
                            suspendEntered.countDown()
                            check(releaseSuspend.await(5, TimeUnit.SECONDS))
                        }
                        ""
                    }
                    LinkOp.Recovery -> {
                        recoveries += argument
                        openedRecovery.countDown()
                        if (blockNextRecovery.getAndSet(false)) {
                            recoveryEntered.countDown()
                            check(releaseRecovery.await(5, TimeUnit.SECONDS))
                        }
                        ""
                    }
                    else -> ""
                }
            },
        )
        fun drain() {
            val idle = CountDownLatch(1)
            ioExecutor.execute { idle.countDown() }
            assertTrue(idle.await(5, TimeUnit.SECONDS))
        }
        val activeCall = Thread {
            runCatching { access.call("ticket", LinkOp.Attach, "arg") }
        }.apply { start() }
        try {
            assertTrue(attachEntered.await(5, TimeUnit.SECONDS))
            assertTrue("Open pushes the initial recovery value", openedRecovery.await(5, TimeUnit.SECONDS))
            drain()

            // 20 resumes while the first is blocked coalesce into the first and one trailing call.
            access.resume()
            assertTrue(resumeEntered.await(5, TimeUnit.SECONDS))
            repeat(19) { access.resume() }
            releaseResume.countDown()
            drain()
            assertEquals("Burst resumes must coalesce to first + one trailing", 2, resumes.get())

            // 20 suspends while the first is blocked coalesce into the first and one trailing call.
            access.suspend()
            assertTrue(suspendEntered.await(5, TimeUnit.SECONDS))
            repeat(19) { access.suspend() }
            releaseSuspend.countDown()
            drain()
            assertEquals("Burst suspends must coalesce to first + one trailing", 2, suspends.get())

            // Recovery toggles while one is blocked also coalesce, keeping the latest value.
            val before = recoveries.size
            blockNextRecovery.set(true)
            access.recovery(true)
            assertTrue(recoveryEntered.await(5, TimeUnit.SECONDS))
            access.recovery(false)
            access.recovery(true)
            access.recovery(false)
            releaseRecovery.countDown()
            drain()
            assertEquals(2, recoveries.size - before)
            assertEquals("0", recoveries.last())
        } finally {
            releaseResume.countDown()
            releaseSuspend.countDown()
            releaseRecovery.countDown()
            access.close()
            releaseAttach.countDown()
            activeCall.join(5_000)
            io.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test fun rapidForegroundFlappingDeliversLatestStateAndNeverSticks() {
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-link-foreground").apply { isDaemon = true } }
        val io = ioExecutor.asCoroutineDispatcher()
        val attachEntered = CountDownLatch(1)
        val releaseAttach = CountDownLatch(1)
        val firstSuspendEntered = CountDownLatch(1)
        val releaseFirstSuspend = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val suspends = AtomicInteger(0)
        val ops = java.util.Collections.synchronizedList(mutableListOf<LinkOp>())
        val access = LinkAccess(
            seed = ByteArray(32) { 7 },
            io = io,
            invokeNative = { _, _, op, _, _, _, _ ->
                when (op) {
                    LinkOp.Open -> "51"
                    LinkOp.Attach -> {
                        attachEntered.countDown()
                        check(releaseAttach.await(5, TimeUnit.SECONDS))
                        ""
                    }
                    LinkOp.Suspend -> {
                        ops += LinkOp.Suspend
                        if (suspends.incrementAndGet() == 1) {
                            firstSuspendEntered.countDown()
                            check(releaseFirstSuspend.await(5, TimeUnit.SECONDS))
                        }
                        ""
                    }
                    LinkOp.Resume -> {
                        ops += LinkOp.Resume
                        resumed.countDown()
                        ""
                    }
                    else -> ""
                }
            },
        )
        fun drain() {
            val idle = CountDownLatch(1)
            ioExecutor.execute { idle.countDown() }
            assertTrue(idle.await(5, TimeUnit.SECONDS))
        }
        val activeCall = Thread {
            runCatching { access.call("ticket", LinkOp.Attach, "arg") }
        }.apply { start() }
        try {
            assertTrue(attachEntered.await(5, TimeUnit.SECONDS))
            drain()

            // background -> foreground -> background while the first suspend is still on the wire.
            access.suspend()
            assertTrue(firstSuspendEntered.await(5, TimeUnit.SECONDS))
            access.resume()
            access.suspend()
            releaseFirstSuspend.countDown()
            drain()
            assertEquals(
                "Latest background must win over the intermediate resume, with no stuck state",
                listOf(LinkOp.Suspend, LinkOp.Suspend),
                ops.toList(),
            )

            // A later foreground transition still delivers, proving the worker never sticks.
            access.resume()
            assertTrue("Foreground after the flap must still reach Rust", resumed.await(5, TimeUnit.SECONDS))
            drain()
            assertEquals(listOf(LinkOp.Suspend, LinkOp.Suspend, LinkOp.Resume), ops.toList())
        } finally {
            releaseFirstSuspend.countDown()
            access.close()
            releaseAttach.countDown()
            activeCall.join(5_000)
            io.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test fun freshOpenPushesRecoveryWhenConcurrentRecoveryDispatchIsPendingOrDropped() {
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-link-race").apply { isDaemon = true } }
        val io = ioExecutor.asCoroutineDispatcher()
        val recovered = CountDownLatch(1)
        val attachEntered = CountDownLatch(1)
        val releaseAttach = CountDownLatch(1)
        val recoveries = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
        val calls = java.util.Collections.synchronizedList(mutableListOf<Pair<LinkOp, Long>>())
        lateinit var access: LinkAccess
        access = LinkAccess(
            seed = ByteArray(32) { 6 },
            io = io,
            invokeNative = { _, _, op, argument, _, _, scope ->
                calls += op to scope
                when (op) {
                    // Flip adaptive recovery exactly as useConnection opens a fresh scope.
                    LinkOp.Open -> {
                        access.recovery(true)
                        "31"
                    }
                    LinkOp.Recovery -> {
                        recoveries += argument to scope
                        recovered.countDown()
                        ""
                    }
                    LinkOp.Attach -> {
                        attachEntered.countDown()
                        check(releaseAttach.await(5, TimeUnit.SECONDS))
                        ""
                    }
                    else -> ""
                }
            },
        )
        val blockerEntered = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        ioExecutor.execute {
            blockerEntered.countDown()
            releaseBlocker.await(5, TimeUnit.SECONDS)
        }
        val activeCall = Thread {
            runCatching { access.call("ticket", LinkOp.Attach, "arg") }
        }.apply { start() }
        try {
            assertTrue(blockerEntered.await(5, TimeUnit.SECONDS))
            // The coalesced recovery() coroutine cannot run while the serialized local
            // dispatcher is blocked; the open hook must still deliver the value to the new scope.
            assertTrue("Fresh scope must receive adaptive recovery=1", recovered.await(5, TimeUnit.SECONDS))
            assertTrue(attachEntered.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("1" to 31L), recoveries.toList())
            assertEquals(
                listOf(LinkOp.Open to 0L, LinkOp.Recovery to 31L, LinkOp.Attach to 31L),
                calls.toList(),
            )
        } finally {
            access.close()
            releaseAttach.countDown()
            releaseBlocker.countDown()
            activeCall.join(5_000)
            io.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test fun linkConnectionVisibleTransitionsResumeAndSuspendOnlyOnChanges() {
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-link-visible").apply { isDaemon = true } }
        val io = ioExecutor.asCoroutineDispatcher()
        val ops = java.util.Collections.synchronizedList(mutableListOf<Pair<LinkOp, Long>>())
        val firstResume = CountDownLatch(1)
        val secondResume = CountDownLatch(1)
        val suspended = CountDownLatch(1)
        val resumeCount = AtomicInteger(0)
        val attachEntered = CountDownLatch(1)
        val releaseAttach = CountDownLatch(1)
        val access = LinkAccess(
            seed = ByteArray(32) { 8 },
            io = io,
            invokeNative = { _, _, op, _, _, _, scope ->
                when (op) {
                    LinkOp.Open -> "44"
                    LinkOp.Attach -> {
                        attachEntered.countDown()
                        check(releaseAttach.await(5, TimeUnit.SECONDS))
                        ""
                    }
                    LinkOp.Resume -> {
                        ops += LinkOp.Resume to scope
                        if (resumeCount.incrementAndGet() == 1) firstResume.countDown()
                        else secondResume.countDown()
                        ""
                    }
                    LinkOp.Suspend -> {
                        ops += LinkOp.Suspend to scope
                        suspended.countDown()
                        ""
                    }
                    else -> ""
                }
            },
        )
        fun drain() {
            val idle = CountDownLatch(1)
            ioExecutor.execute { idle.countDown() }
            assertTrue(idle.await(5, TimeUnit.SECONDS))
        }
        val tempDir = Files.createTempDirectory("link-visible-test").toFile()
        val scope = CoroutineScope(SupervisorJob())
        val host = Host("host-1", "Dev Box", "ticket-1")
        val remote = Remote("remote-1", "Shell", host.id)
        // Keep the lifetime lease open on another thread so local ops reach invokeNative.
        val activeCall = Thread {
            runCatching { access.call("ticket", LinkOp.Attach, "arg") }
        }.apply { start() }
        assertTrue(attachEntered.await(5, TimeUnit.SECONDS))
        val connection = LinkConnection(
            scope = scope,
            access = access,
            vault = Vault(tempDir),
            cache = tempDir,
            initial = Attach(host, remote, create = false, cached = null),
            work = SessionWork(scope),
            startTerminal = { _, _, _, _, _ -> },
        )
        try {
            connection.visible(true)
            assertTrue("ops=$ops", firstResume.await(5, TimeUnit.SECONDS))
            drain()
            connection.visible(true)
            connection.visible(false)
            assertTrue("ops=$ops", suspended.await(5, TimeUnit.SECONDS))
            drain()
            connection.visible(false)
            connection.visible(true)
            assertTrue("ops=$ops", secondResume.await(5, TimeUnit.SECONDS))
            drain()
            assertEquals(
                listOf(LinkOp.Resume to 44L, LinkOp.Suspend to 44L, LinkOp.Resume to 44L),
                ops.toList(),
            )
        } finally {
            connection.close()
            access.close()
            releaseAttach.countDown()
            activeCall.join(5_000)
            scope.cancel()
            tempDir.deleteRecursively()
            io.close()
            ioExecutor.shutdownNow()
        }
    }
}
