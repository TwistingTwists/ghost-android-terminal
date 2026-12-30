package dev.local.ghostterm.link

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferHubTest {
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

    private class FakeScheduler : NoticeScheduler {
        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable = AutoCloseable {}
    }

    private class FakeTransferIo : HostTransferIo {
        override fun pending(): FileOffer? = null
        override fun ready(offer: FileOffer): Boolean = false
        override fun offered(): FileOffer? = null
        override suspend fun prepare(source: TransferTarget): FileOffer = error("unused")
        override suspend fun transfer(offer: FileOffer, onProgress: (Long) -> Unit) = Unit
        override fun export(destination: TransferTarget) = Unit
        override fun discard(offer: FileOffer) = Unit
        override fun notifyDiscard(offer: FileOffer) = Unit
    }

    private class FakeOfferSource : HostOfferSource {
        val callbacks = mutableMapOf<String, (List<FileOffer>) -> Unit>()
        override suspend fun watch(host: Host, all: Boolean, onOffers: (List<FileOffer>) -> Unit) {
            callbacks[host.id] = onOffers
            CompletableDeferred<Unit>().await()
        }
        override suspend fun list(host: Host): List<FileOffer> = emptyList()
    }

    private fun host(id: String = "a".repeat(64), label: String = "Mac", ticket: String = "t1") =
        Host(id, label, ticket)

    private fun offer(name: String = "notes.txt", hashChar: Char = 'a') =
        FileOffer("""{"name":"$name","size":128,"hash":"${hashChar.toString().repeat(64)}"}""", sending = false)

    @Test
    fun lockedHubRejectsForHostAndIgnoresStaleOffersAfterLock() {
        val main = ManualDispatcher()
        val io = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val source = FakeOfferSource()
        var clockNow = 1_000L
        val hub = TransferHub(
            scope = scope,
            createTransfer = { _, _ ->
                HostTransfer(scope, FakeTransferIo(), io, clock = { clockNow }, scheduler = FakeScheduler())
            },
            createWatcher = { _, onOffers ->
                OfferWatcher(
                    scope = scope,
                    source = source,
                    ioDispatcher = io,
                    clock = { clockNow },
                    scheduler = FakeScheduler(),
                    onOffers = onOffers,
                )
            },
        )
        val access = LinkAccess(ByteArray(32) { 3 }, io = io)
        val mac = host()
        val incoming = offer()

        fun pump() {
            while (!main.isEmpty || !io.isEmpty) {
                main.drain()
                io.drain()
            }
        }

        try {
            // Locked initially: forHost throws cleanly, existing is null, setHosts is ignored.
            val lockedErr = assertThrows(IllegalStateException::class.java) { hub.forHost(mac) }
            assertEquals("Transfer hub is locked.", lockedErr.message)
            assertNull(hub.existing(mac.id))
            hub.setHosts(listOf(mac))
            assertTrue(hub.snapshot.value.isEmpty())

            // Unlocking enables forHost caching and remote offer delivery.
            hub.setVisible(true)
            hub.onUnlock(access)
            hub.setHosts(listOf(mac))
            pump()

            val deliver = requireNotNull(source.callbacks[mac.id])
            deliver(listOf(incoming))
            pump()

            val owner = requireNotNull(hub.existing(mac.id))
            assertFalse(owner.isClosed)
            assertSame(owner, hub.forHost(mac))
            assertEquals(listOf(incoming), owner.incomingOffers)
            assertEquals(1, hub.snapshot.value.size)

            // Locking closes existing owners, clears snapshot, rejects forHost, and ignores stale offers.
            hub.onLock()
            pump()
            assertTrue(owner.isClosed)
            assertNull(hub.existing(mac.id))
            assertTrue(hub.snapshot.value.isEmpty())
            val relockedErr = assertThrows(IllegalStateException::class.java) { hub.forHost(mac) }
            assertEquals("Transfer hub is locked.", relockedErr.message)

            deliver(listOf(offer("late.txt", 'b')))
            pump()
            assertNull(hub.existing(mac.id))
            assertTrue(hub.snapshot.value.isEmpty())
        } finally {
            hub.close()
            access.close()
            scope.cancel()
            pump()
        }
    }
}
