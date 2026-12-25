package dev.local.ghostterm.link

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkFailure
import java.io.IOException
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferWatcherTest {
    private class FakeClock(var nowMs: Long = 1_000L) : () -> Long {
        override fun invoke(): Long = nowMs
        fun advance(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        private class Entry(
            val fireAtMs: Long,
            val delayMs: Long,
            val task: () -> Unit,
            var cancelled: Boolean = false,
        )

        private val entries = mutableListOf<Entry>()
        val scheduledDelays = mutableListOf<Long>()

        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable {
            scheduledDelays += delayMs
            val entry = Entry(clock.nowMs + delayMs, delayMs, task)
            entries += entry
            return AutoCloseable { entry.cancelled = true }
        }

        fun pendingCount(): Int = entries.count { !it.cancelled }

        fun advanceAndFire(deltaMs: Long) {
            clock.advance(deltaMs)
            while (true) {
                val next = entries
                    .filter { !it.cancelled && it.fireAtMs <= clock.nowMs }
                    .minByOrNull { it.fireAtMs } ?: break
                next.cancelled = true
                next.task()
            }
        }
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        val isEmpty: Boolean get() = queue.isEmpty()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private class FakeOfferSource : HostOfferSource {
        var watchImpl: suspend (Host, (FileOffer?) -> Unit) -> Unit = { _, _ -> }
        var listImpl: suspend (Host) -> FileOffer? = { null }
        var watchCalls = 0
        var listCalls = 0

        override suspend fun watch(host: Host, onOffer: (FileOffer?) -> Unit) {
            watchCalls += 1
            watchImpl(host, onOffer)
        }

        override suspend fun list(host: Host): FileOffer? {
            listCalls += 1
            return listImpl(host)
        }
    }

    private class Harness {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val main = ManualDispatcher()
        val io = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val source = FakeOfferSource()
        val delivered = mutableListOf<Pair<Host, FileOffer?>>()
        val watcher = OfferWatcher(
            scope = scope,
            source = source,
            ioDispatcher = io,
            clock = clock,
            scheduler = scheduler,
            onOffer = { host, offer -> delivered += host to offer },
        )

        fun pump() {
            while (!main.isEmpty || !io.isEmpty) {
                main.drain()
                io.drain()
            }
        }

        fun close() {
            watcher.close()
            scope.cancel()
            pump()
        }
    }

    private fun host(id: String = "a".repeat(64), label: String = "Mac", ticket: String = "t1") =
        Host(id, label, ticket)

    private fun offer(name: String = "report.pdf", hashChar: Char = 'a') =
        FileOffer("""{"name":"$name","size":1024,"hash":"${hashChar.toString().repeat(64)}"}""", sending = false)

    @Test
    fun streamPushDeliversOffersAndDeduplicatesUnchangedFrames() {
        val h = Harness()
        try {
            val mac = host()
            val offerA = offer("a.pdf", 'a')
            val offerB = offer("b.pdf", 'b')
            val gate = CompletableDeferred<Unit>()
            lateinit var push: (FileOffer?) -> Unit
            h.source.watchImpl = { _, onOffer ->
                push = onOffer
                gate.await()
            }

            h.watcher.setHosts(listOf(mac))
            h.watcher.setVisible(true)
            h.pump()
            assertTrue(h.watcher.stateOf(mac.id) is HostWatchState.Streaming)

            push(null)
            push(null)
            push(offerA)
            push(offerA)
            push(offerB)
            push(null)
            push(null)

            assertEquals(
                listOf(mac to null, mac to offerA, mac to offerB, mac to null),
                h.delivered,
            )
            gate.complete(Unit)
            h.pump()
        } finally {
            h.close()
        }
    }

    @Test
    fun disconnectEscalatesBackoffAndResetsOnlyAfterHealthyStream() {
        val h = Harness()
        try {
            val mac = host()
            var attempt = 0
            val healthyGate = CompletableDeferred<Unit>()
            h.source.watchImpl = { _, onOffer ->
                attempt += 1
                when (attempt) {
                    1, 2 -> throw IOException("unreachable")
                    3 -> {
                        onOffer(null)
                        healthyGate.await()
                        throw IOException("dropped after healthy run")
                    }
                    else -> CompletableDeferred<Unit>().await()
                }
            }

            h.watcher.setHosts(listOf(mac))
            h.watcher.setVisible(true)
            h.pump()

            // First disconnect schedules 0ms fast retry.
            assertEquals(listOf(0L), h.scheduler.scheduledDelays)
            assertTrue(h.watcher.stateOf(mac.id) is HostWatchState.Backoff)

            h.scheduler.advanceAndFire(0L)
            h.pump()
            // Second disconnect without receiving any frame escalates to 1_000ms.
            assertEquals(listOf(0L, 1_000L), h.scheduler.scheduledDelays)

            h.scheduler.advanceAndFire(1_000L)
            h.pump()
            val streaming = h.watcher.stateOf(mac.id) as HostWatchState.Streaming
            assertTrue(streaming.receivedFrame)

            // Stay healthy for >= 15s, then drop: backoff resets to 0ms.
            h.clock.advance(15_000L)
            healthyGate.complete(Unit)
            h.pump()
            assertEquals(listOf(0L, 1_000L, 0L), h.scheduler.scheduledDelays)
        } finally {
            h.close()
        }
    }

    @Test
    fun unsupportedStreamFallsBackTo30sPollingAndTerminalUnsupported() {
        val h = Harness()
        try {
            val mac = host()
            val offerA = offer("legacy.txt", 'a')
            var pollCount = 0
            h.source.watchImpl = { _, _ -> throw LinkFailure(LinkError.Unsupported.code, "old ghostd") }
            h.source.listImpl = {
                pollCount += 1
                when (pollCount) {
                    1 -> offerA
                    else -> throw LinkFailure(LinkError.Unsupported.code, "no files support")
                }
            }

            h.watcher.setHosts(listOf(mac))
            h.watcher.setVisible(true)
            h.pump()

            assertEquals(1, h.source.watchCalls)
            assertEquals(1, h.source.listCalls)
            assertEquals(listOf(mac to offerA), h.delivered)
            assertEquals(listOf(OfferWatcher.POLL_INTERVAL_MS), h.scheduler.scheduledDelays)
            assertTrue(h.watcher.stateOf(mac.id) is HostWatchState.Backoff)

            // 30s poll returns Unsupported -> terminal HostWatchState.Unsupported.
            h.scheduler.advanceAndFire(OfferWatcher.POLL_INTERVAL_MS)
            h.pump()
            assertEquals(2, h.source.listCalls)
            assertEquals(HostWatchState.Unsupported, h.watcher.stateOf(mac.id))

            // Visibility toggle must not restart terminal Unsupported.
            h.watcher.setVisible(false)
            h.watcher.setVisible(true)
            h.pump()
            assertEquals(HostWatchState.Unsupported, h.watcher.stateOf(mac.id))
            assertEquals(1, h.source.watchCalls)
            assertEquals(2, h.source.listCalls)
        } finally {
            h.close()
        }
    }

    @Test
    fun deniedInStreamOrPollBecomesTerminalRevokedAcrossVisibilityChanges() {
        val h = Harness()
        try {
            val hostStream = host(id = "a".repeat(64), label = "StreamHost")
            val hostPoll = host(id = "b".repeat(64), label = "PollHost")
            h.source.watchImpl = { host, _ ->
                if (host.id == hostStream.id) {
                    throw LinkFailure(LinkError.Denied.code, "revoked")
                } else {
                    throw LinkFailure(LinkError.Unsupported.code, "poll")
                }
            }
            h.source.listImpl = { throw LinkFailure(LinkError.Denied.code, "revoked") }

            h.watcher.setHosts(listOf(hostStream, hostPoll))
            h.watcher.setVisible(true)
            h.pump()

            assertEquals(HostWatchState.Revoked, h.watcher.stateOf(hostStream.id))
            assertEquals(HostWatchState.Revoked, h.watcher.stateOf(hostPoll.id))

            val watchCallsBefore = h.source.watchCalls
            val listCallsBefore = h.source.listCalls
            h.watcher.setVisible(false)
            h.watcher.setVisible(true)
            h.pump()

            assertEquals(HostWatchState.Revoked, h.watcher.stateOf(hostStream.id))
            assertEquals(HostWatchState.Revoked, h.watcher.stateOf(hostPoll.id))
            assertEquals(watchCallsBefore, h.source.watchCalls)
            assertEquals(listCallsBefore, h.source.listCalls)
        } finally {
            h.close()
        }
    }

    @Test
    fun setVisibleFalseCancelsActiveWatchesAndTimersAndResumesOnVisibleTrue() {
        val h = Harness()
        try {
            val mac = host()
            val gates = mutableListOf<CompletableDeferred<Unit>>()
            var cancelled = 0
            h.source.watchImpl = { _, _ ->
                val gate = CompletableDeferred<Unit>()
                gates += gate
                try {
                    gate.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled += 1
                    throw e
                }
            }

            h.watcher.setHosts(listOf(mac))
            h.watcher.setVisible(true)
            h.pump()
            assertEquals(1, h.source.watchCalls)
            assertTrue(h.watcher.stateOf(mac.id) is HostWatchState.Streaming)

            h.watcher.setVisible(false)
            h.pump()
            assertEquals(1, cancelled)
            assertEquals(HostWatchState.Stopped(WatchMode.Stream), h.watcher.stateOf(mac.id))

            h.watcher.setVisible(true)
            h.pump()
            assertEquals(2, h.source.watchCalls)
            assertTrue(h.watcher.stateOf(mac.id) is HostWatchState.Streaming)
        } finally {
            h.close()
        }
    }

    @Test
    fun ticketChangeRestartsForgetCancelsAndCloseStaysTerminal() {
        val h = Harness()
        try {
            val macV1 = host(ticket = "ticket-1")
            val macRenamed = macV1.copy(label = "Mac Pro")
            val macV2 = macV1.copy(ticket = "ticket-2")
            val staleCallbacks = mutableListOf<(FileOffer?) -> Unit>()
            h.source.watchImpl = { _, onOffer ->
                staleCallbacks += onOffer
                CompletableDeferred<Unit>().await()
            }

            h.watcher.setHosts(listOf(macV1))
            h.watcher.setVisible(true)
            h.pump()
            assertEquals(1, h.source.watchCalls)

            // Label-only update keeps the same stream running.
            h.watcher.setHosts(listOf(macRenamed))
            h.pump()
            assertEquals(1, h.source.watchCalls)

            // Ticket change restarts the stream.
            h.watcher.setHosts(listOf(macV2))
            h.pump()
            assertEquals(2, h.source.watchCalls)

            // Late callback from old attempt is ignored.
            staleCallbacks.first().invoke(offer("stale.bin", 'c'))
            assertTrue(h.delivered.isEmpty())

            // Forget cancels immediately and ignores late callbacks.
            h.watcher.forgetHost(macV2.id)
            h.pump()
            assertNull(h.watcher.stateOf(macV2.id))
            staleCallbacks.last().invoke(offer("after-forget.bin", 'd'))
            assertTrue(h.delivered.isEmpty())

            // Close is terminal and rejects later setHosts / setVisible calls.
            h.watcher.close()
            h.watcher.setHosts(listOf(macV2))
            h.watcher.setVisible(true)
            h.pump()
            assertNull(h.watcher.stateOf(macV2.id))
            assertEquals(2, h.source.watchCalls)
            assertEquals(0, h.scheduler.pendingCount())
        } finally {
            h.close()
        }
    }
}
