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
        var watchImpl: suspend (Host, Boolean, (List<FileOffer>) -> Unit) -> Unit = { _, _, _ -> }
        var listImpl: suspend (Host) -> List<FileOffer> = { emptyList() }
        val watchModes = mutableListOf<Boolean>()
        var watchCalls = 0
        var listCalls = 0

        override suspend fun watch(host: Host, all: Boolean, onOffers: (List<FileOffer>) -> Unit) {
            watchCalls += 1
            watchModes += all
            watchImpl(host, all, onOffers)
        }

        override suspend fun list(host: Host): List<FileOffer> {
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
        val delivered = mutableListOf<Pair<Host, List<FileOffer>>>()
        val watcher = OfferWatcher(
            scope = scope,
            source = source,
            ioDispatcher = io,
            clock = clock,
            scheduler = scheduler,
            onOffers = { host, offers -> delivered += host to offers },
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
    fun streamAllPushDeliversOfferListsAndDeduplicatesUnchangedFrames() {
        val h = Harness()
        try {
            val mac = host()
            val offerA = offer("a.pdf", 'a')
            val offerB = offer("b.pdf", 'b')
            val gate = CompletableDeferred<Unit>()
            lateinit var push: (List<FileOffer>) -> Unit
            h.source.watchImpl = { _, all, onOffers ->
                assertTrue(all)
                push = onOffers
                gate.await()
            }

            h.watcher.setHosts(listOf(mac))
            h.watcher.setVisible(true)
            h.pump()
            val streaming = h.watcher.stateOf(mac.id) as HostWatchState.Streaming
            assertEquals(WatchMode.StreamAll, streaming.mode)

            push(emptyList())
            push(emptyList())
            push(listOf(offerA))
            push(listOf(offerA))
            push(listOf(offerB, offerA))
            push(listOf(offerB, offerA))
            push(emptyList())
            push(emptyList())

            assertEquals(
                listOf(
                    mac to emptyList(),
                    mac to listOf(offerA),
                    mac to listOf(offerB, offerA),
                    mac to emptyList(),
                ),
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
            h.source.watchImpl = { _, _, onOffers ->
                attempt += 1
                when (attempt) {
                    1, 2 -> throw IOException("unreachable")
                    3 -> {
                        onOffers(emptyList())
                        healthyGate.await()
                        throw IOException("dropped after healthy run")
                    }
                    else -> CompletableDeferred<Unit>().await()
                }
            }

            h.watcher.setHosts(listOf(mac))
            h.watcher.setVisible(true)
            h.pump()

            assertEquals(listOf(0L), h.scheduler.scheduledDelays)
            assertTrue(h.watcher.stateOf(mac.id) is HostWatchState.Backoff)

            h.scheduler.advanceAndFire(0L)
            h.pump()
            assertEquals(listOf(0L, 1_000L), h.scheduler.scheduledDelays)

            h.scheduler.advanceAndFire(1_000L)
            h.pump()
            val streaming = h.watcher.stateOf(mac.id) as HostWatchState.Streaming
            assertTrue(streaming.receivedFrame)

            h.clock.advance(15_000L)
            healthyGate.complete(Unit)
            h.pump()
            assertEquals(listOf(0L, 1_000L, 0L), h.scheduler.scheduledDelays)
        } finally {
            h.close()
        }
    }

    @Test
    fun threeStepDowngradeStreamAllToStreamSingleToPollSingleToUnsupported() {
        val h = Harness()
        try {
            val mac = host()
            val offerA = offer("legacy.txt", 'a')
            var pollCount = 0
            h.source.watchImpl = { _, _, _ ->
                throw LinkFailure(LinkError.Unsupported.code, "old ghostd")
            }
            h.source.listImpl = {
                pollCount += 1
                when (pollCount) {
                    1 -> listOf(offerA)
                    else -> throw LinkFailure(LinkError.Unsupported.code, "no files support")
                }
            }

            h.watcher.setHosts(listOf(mac))
            h.watcher.setVisible(true)
            h.pump()

            assertEquals(listOf(true, false), h.source.watchModes)
            assertEquals(1, h.source.listCalls)
            assertEquals(listOf(mac to listOf(offerA)), h.delivered)
            assertEquals(listOf(OfferWatcher.POLL_INTERVAL_MS), h.scheduler.scheduledDelays)
            val backoff = h.watcher.stateOf(mac.id) as HostWatchState.Backoff
            assertEquals(WatchMode.PollSingle, backoff.mode)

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
            assertEquals(2, h.source.watchCalls)
            assertEquals(2, h.source.listCalls)
        } finally {
            h.close()
        }
    }

    @Test
    fun streamSinglePreservesModeAcrossVisibilityToggleAndReconnectBackoff() {
        val h = Harness()
        try {
            val mac = host()
            val offerA = offer("single.pdf", 'a')
            var singleAttempt = 0
            val gates = mutableListOf<CompletableDeferred<Unit>>()
            h.source.watchImpl = { _, all, onOffers ->
                if (all) throw LinkFailure(LinkError.Unsupported.code, "no watch-all")
                singleAttempt += 1
                when (singleAttempt) {
                    1 -> {
                        onOffers(listOf(offerA))
                        throw IOException("transient drop")
                    }
                    else -> {
                        val gate = CompletableDeferred<Unit>()
                        gates += gate
                        gate.await()
                    }
                }
            }

            h.watcher.setHosts(listOf(mac))
            h.watcher.setVisible(true)
            h.pump()

            // Downgraded from StreamAll to StreamSingle, delivered offerA, then entered Backoff(StreamSingle).
            assertEquals(listOf(true, false), h.source.watchModes)
            assertEquals(listOf(mac to listOf(offerA)), h.delivered)
            val backoff = h.watcher.stateOf(mac.id) as HostWatchState.Backoff
            assertEquals(WatchMode.StreamSingle, backoff.mode)

            // Backoff fires -> resumes StreamSingle directly without retrying StreamAll.
            h.scheduler.advanceAndFire(0L)
            h.pump()
            assertEquals(listOf(true, false, false), h.source.watchModes)
            val streaming = h.watcher.stateOf(mac.id) as HostWatchState.Streaming
            assertEquals(WatchMode.StreamSingle, streaming.mode)

            // Backgrounding stops in WatchMode.StreamSingle; foregrounding resumes StreamSingle directly.
            h.watcher.setVisible(false)
            h.pump()
            assertEquals(HostWatchState.Stopped(WatchMode.StreamSingle), h.watcher.stateOf(mac.id))

            h.watcher.setVisible(true)
            h.pump()
            assertEquals(listOf(true, false, false, false), h.source.watchModes)
            assertEquals(WatchMode.StreamSingle, (h.watcher.stateOf(mac.id) as HostWatchState.Streaming).mode)
        } finally {
            h.close()
        }
    }

    @Test
    fun deniedInStreamOrPollBecomesTerminalRevokedAcrossVisibilityChanges() {
        val h = Harness()
        try {
            val hostStreamAll = host(id = "a".repeat(64), label = "StreamAllHost")
            val hostStreamSingle = host(id = "b".repeat(64), label = "StreamSingleHost")
            val hostPoll = host(id = "c".repeat(64), label = "PollHost")
            h.source.watchImpl = { host, all, _ ->
                when (host.id) {
                    hostStreamAll.id -> throw LinkFailure(LinkError.Denied.code, "revoked")
                    hostStreamSingle.id -> if (all) {
                        throw LinkFailure(LinkError.Unsupported.code, "old")
                    } else {
                        throw LinkFailure(LinkError.Denied.code, "revoked")
                    }
                    else -> throw LinkFailure(LinkError.Unsupported.code, "poll")
                }
            }
            h.source.listImpl = { throw LinkFailure(LinkError.Denied.code, "revoked") }

            h.watcher.setHosts(listOf(hostStreamAll, hostStreamSingle, hostPoll))
            h.watcher.setVisible(true)
            h.pump()

            assertEquals(HostWatchState.Revoked, h.watcher.stateOf(hostStreamAll.id))
            assertEquals(HostWatchState.Revoked, h.watcher.stateOf(hostStreamSingle.id))
            assertEquals(HostWatchState.Revoked, h.watcher.stateOf(hostPoll.id))

            val watchCallsBefore = h.source.watchCalls
            val listCallsBefore = h.source.listCalls
            h.watcher.setVisible(false)
            h.watcher.setVisible(true)
            h.pump()

            assertEquals(HostWatchState.Revoked, h.watcher.stateOf(hostStreamAll.id))
            assertEquals(HostWatchState.Revoked, h.watcher.stateOf(hostStreamSingle.id))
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
            h.source.watchImpl = { _, _, _ ->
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
            assertEquals(HostWatchState.Stopped(WatchMode.StreamAll), h.watcher.stateOf(mac.id))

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
            val staleCallbacks = mutableListOf<(List<FileOffer>) -> Unit>()
            h.source.watchImpl = { _, _, onOffers ->
                staleCallbacks += onOffers
                CompletableDeferred<Unit>().await()
            }

            h.watcher.setHosts(listOf(macV1))
            h.watcher.setVisible(true)
            h.pump()
            assertEquals(1, h.source.watchCalls)

            h.watcher.setHosts(listOf(macRenamed))
            h.pump()
            assertEquals(1, h.source.watchCalls)

            h.watcher.setHosts(listOf(macV2))
            h.pump()
            assertEquals(2, h.source.watchCalls)

            staleCallbacks.first().invoke(listOf(offer("stale.bin", 'c')))
            assertTrue(h.delivered.isEmpty())

            h.watcher.forgetHost(macV2.id)
            h.pump()
            assertNull(h.watcher.stateOf(macV2.id))
            staleCallbacks.last().invoke(listOf(offer("after-forget.bin", 'd')))
            assertTrue(h.delivered.isEmpty())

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
