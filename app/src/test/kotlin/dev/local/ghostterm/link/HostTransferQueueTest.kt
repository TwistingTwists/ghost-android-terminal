package dev.local.ghostterm.link

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkFailure
import dev.local.ghostterm.ui.link.activeTransferHostIds
import dev.local.ghostterm.ui.link.transferLiveChip
import java.io.IOException
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostTransferQueueTest {
    private class FakeTarget(val name: String) : TransferTarget

    private class FakeClock(var nowMs: Long = 100L) : () -> Long {
        override fun invoke(): Long = nowMs
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable = AutoCloseable {}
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

    private class QueueFakeIo : HostTransferIo {
        var pendingOffer: FileOffer? = null
        var readyOffer: FileOffer? = null
        var offeredList: List<FileOffer> = emptyList()
        var prepareImpl: suspend (TransferTarget) -> FileOffer = { error("unexpected prepare") }
        var transferImpl: suspend (FileOffer, (Long) -> Unit) -> Unit = { _, _ -> }
        var exportToDownloadsImpl: (FileOffer) -> AutoSaveResult = { AutoSaveResult.Saved(it.name) }
        var notifyDiscardImpl: (FileOffer) -> Unit = {}
        var discardImpl: (FileOffer) -> Unit = {}

        val transferred = mutableListOf<FileOffer>()
        val notifications = mutableListOf<FileOffer>()
        val discarded = mutableListOf<FileOffer>()
        var pendingCalls = 0
        var offeredAllCalls = 0

        override fun pending(): FileOffer? {
            pendingCalls += 1
            return pendingOffer
        }

        override fun ready(offer: FileOffer): Boolean = readyOffer == offer
        override fun offered(): FileOffer? = offeredList.firstOrNull()
        override fun offeredAll(): List<FileOffer> {
            offeredAllCalls += 1
            return offeredList
        }

        override suspend fun prepare(source: TransferTarget): FileOffer = prepareImpl(source)

        override suspend fun transfer(offer: FileOffer, onProgress: (Long) -> Unit) {
            transferred += offer
            transferImpl(offer, onProgress)
        }

        override fun export(destination: TransferTarget) = Unit

        override fun exportToDownloads(offer: FileOffer): AutoSaveResult = exportToDownloadsImpl(offer)

        override fun discard(offer: FileOffer) {
            discarded += offer
            discardImpl(offer)
        }

        override fun notifyDiscard(offer: FileOffer) {
            notifications += offer
            notifyDiscardImpl(offer)
        }
    }

    private class Harness {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val io = QueueFakeIo()
        val transfer = HostTransfer(scope, io, ioDispatcher, clock, scheduler)

        fun pump() {
            while (!main.isEmpty || !ioDispatcher.isEmpty) {
                main.drain()
                ioDispatcher.drain()
            }
        }

        fun close() {
            transfer.close()
            scope.cancel()
            pump()
        }
    }

    private fun offer(name: String, hashChar: Char, size: Long = 256L, sending: Boolean = false): FileOffer =
        FileOffer("""{"name":"$name","size":$size,"hash":"${hashChar.toString().repeat(64)}"}""", sending)

    @Test
    fun acceptMiddleOfferLeavesOthersQueuedAndEmitsSingleExportedNotice() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            val b = offer("b.pdf", 'b')
            val c = offer("c.pdf", 'c')
            h.transfer.onRemoteOffers(listOf(a, b, c))
            assertEquals(listOf(a, b, c), h.transfer.incomingOffers)
            assertEquals(3, h.transfer.incomingCount)

            assertTrue(h.transfer.acceptIncoming(b))
            h.pump()

            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(listOf(a, c), h.transfer.incomingOffers)
            assertEquals(listOf(b), h.io.transferred)
            assertEquals(listOf(b), h.io.notifications)
            assertEquals(
                TransferNotice.Exported("b.pdf", inDownloads = true, count = 1),
                h.transfer.observeNotice().value?.value,
            )
        } finally {
            h.close()
        }
    }

    @Test
    fun acceptAllSavesAllSequentiallyAndSnapshotsApprovedOffersOnly() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            val b = offer("b.pdf", 'b')
            val c = offer("c.pdf", 'c')
            val d = offer("d.pdf", 'd')
            val gateA = CompletableDeferred<Unit>()
            h.io.transferImpl = { file, _ ->
                if (file == a) gateA.await()
            }
            h.transfer.onRemoteOffers(listOf(a, b, c))

            assertTrue(h.transfer.acceptAllIncoming())
            h.pump()
            val copyingA = h.transfer.state as TransferState.Copying
            assertEquals(a, copyingA.item)
            assertEquals(BatchProgress(1, 3), copyingA.batch)
            assertEquals(listOf(b, c), h.transfer.queuedIncomingOffers)

            // Offer D arrives mid-batch: must NOT be auto-downloaded without consent.
            h.transfer.onRemoteOffers(listOf(d, a, b, c))
            gateA.complete(Unit)
            h.pump()

            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(listOf(a, b, c), h.io.transferred)
            assertEquals(listOf(a, b, c), h.io.notifications)
            assertEquals(listOf(d), h.transfer.incomingOffers)
            assertEquals(
                TransferNotice.Exported("c.pdf", inDownloads = true, count = 3),
                h.transfer.observeNotice().value?.value,
            )
        } finally {
            h.close()
        }
    }

    @Test
    fun acceptAllPauseOnSecondFileRollsBackToPausedFile2NotFile1() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            val b = offer("b.pdf", 'b')
            val c = offer("c.pdf", 'c')
            val gateB = CompletableDeferred<Unit>()
            h.io.transferImpl = { file, _ ->
                if (file == b) gateB.await()
            }
            h.transfer.onRemoteOffers(listOf(a, b, c))

            assertTrue(h.transfer.acceptAllIncoming())
            h.pump()
            val copyingB = h.transfer.state as TransferState.Copying
            assertEquals(b, copyingB.item)
            assertEquals(BatchProgress(2, 3), copyingB.batch)

            h.transfer.pause()
            h.pump()

            val paused = h.transfer.state as TransferState.Paused
            assertEquals(b, paused.file)
            assertEquals(listOf(b, c), h.transfer.incomingOffers)
            assertEquals(listOf(c), h.transfer.queuedIncomingOffers)
            assertEquals(listOf(a), h.io.notifications)
        } finally {
            h.close()
        }
    }

    @Test
    fun acceptAllExportErrorOnSecondFileRollsBackToVerifiedFile2() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            val b = offer("b.pdf", 'b')
            val c = offer("c.pdf", 'c')
            h.io.exportToDownloadsImpl = { file ->
                if (file == b) throw LinkFailure(LinkError.Full.code, "disk full")
                AutoSaveResult.Saved(file.name)
            }
            h.transfer.onRemoteOffers(listOf(a, b, c))

            assertTrue(h.transfer.acceptAllIncoming())
            h.pump()

            val failed = h.transfer.state as TransferState.Failed
            assertTrue(failed.retry is TransferState.Verified)
            assertEquals(b, failed.retry.file)
            assertEquals(listOf(b, c), h.transfer.incomingOffers)
            assertEquals(listOf(c), h.transfer.queuedIncomingOffers)
        } finally {
            h.close()
        }
    }

    @Test
    fun acceptAllManualSaveRequiredStopsCleanlyAtVerifiedFile1() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            val b = offer("b.pdf", 'b')
            h.io.exportToDownloadsImpl = { AutoSaveResult.ManualSaveRequired }
            h.transfer.onRemoteOffers(listOf(a, b))

            assertTrue(h.transfer.acceptAllIncoming())
            h.pump()

            val verified = h.transfer.state as TransferState.Verified
            assertEquals(a, verified.file)
            assertEquals(listOf(a), h.io.transferred)
            assertEquals(listOf(a, b), h.transfer.incomingOffers)
            assertEquals(listOf(b), h.transfer.queuedIncomingOffers)
        } finally {
            h.close()
        }
    }

    @Test
    fun acceptAllHandlesOfferChangedMidBatchAndContinuesRemainingTargets() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            val b = offer("b.pdf", 'b')
            val c = offer("c.pdf", 'c')
            val d = offer("d.pdf", 'd')
            h.io.offeredList = listOf(c, d)
            h.io.transferImpl = { file, _ ->
                if (file == b) throw LinkFailure(LinkError.OfferChanged.code, "vanished")
            }
            h.transfer.onRemoteOffers(listOf(a, b, c))

            assertTrue(h.transfer.acceptAllIncoming())
            h.pump()

            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(listOf(a, b, c), h.io.transferred)
            assertEquals(listOf(b), h.io.discarded)
            assertEquals(listOf(a, c), h.io.notifications)
            // D appeared in refreshed offeredList but was NOT part of the snapshotted batch.
            assertEquals(listOf(d), h.transfer.incomingOffers)
            assertEquals(
                TransferNotice.Exported("c.pdf", inDownloads = true, count = 2),
                h.transfer.observeNotice().value?.value,
            )
        } finally {
            h.close()
        }
    }

    @Test
    fun declineNonActiveOfferWorksWhileCopyingOrPausedAndSuppressesWhenOffline() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            val b = offer("b.pdf", 'b')
            val c = offer("c.pdf", 'c')
            val gateA = CompletableDeferred<Unit>()
            h.io.transferImpl = { file, _ -> if (file == a) gateA.await() }
            h.io.notifyDiscardImpl = { file -> if (file == c) throw IOException("offline") }
            h.transfer.onRemoteOffers(listOf(a, b, c))

            assertTrue(h.transfer.acceptIncoming(a))
            h.pump()
            assertTrue(h.transfer.state is TransferState.Copying)

            // Decline C while copying A: removes C immediately without clobbering A.
            assertTrue(h.transfer.declineIncoming(c))
            assertEquals(listOf(a, b), h.transfer.incomingOffers)
            assertEquals(listOf(b), h.transfer.queuedIncomingOffers)
            assertTrue(h.transfer.state is TransferState.Copying)
            h.pump()
            assertEquals(listOf(c), h.io.notifications)

            // Offline host re-lists C -> stays suppressed.
            h.transfer.onRemoteOffers(listOf(a, b, c))
            assertEquals(listOf(a, b), h.transfer.incomingOffers)

            // Pause A -> decline B while paused A still leaves A paused.
            h.transfer.pause()
            h.pump()
            assertTrue(h.transfer.state is TransferState.Paused)
            assertTrue(h.transfer.declineIncoming(b))
            h.pump()
            assertTrue(h.transfer.state is TransferState.Paused)
            assertEquals(a, h.transfer.state.file)
            assertEquals(listOf(a), h.transfer.incomingOffers)

            // Once host omits C, C is pruned from suppression and reappears if re-offered later.
            h.transfer.onRemoteOffers(listOf(a))
            h.transfer.onRemoteOffers(listOf(a, c))
            assertEquals(listOf(a, c), h.transfer.incomingOffers)
        } finally {
            h.close()
        }
    }

    @Test
    fun acceptIncomingRejectsWhenOutgoingOfferedOrOtherVerifiedIsActive() {
        val h = Harness()
        try {
            val outgoing = offer("up.bin", 'f', sending = true)
            val a = offer("a.pdf", 'a')
            val b = offer("b.pdf", 'b')
            h.transfer.onRemoteOffers(listOf(a, b))

            // Outgoing Offered blocks acceptIncoming and acceptAllIncoming.
            h.io.prepareImpl = { outgoing }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.pump()
            assertTrue(h.transfer.state is TransferState.Offered)
            assertFalse(h.transfer.acceptIncoming(a))
            assertFalse(h.transfer.acceptAllIncoming())

            // Discard outgoing, receive A to Verified (API < 29), verify B is rejected while A is unsaved.
            h.transfer.discard()
            h.pump()
            h.io.exportToDownloadsImpl = { AutoSaveResult.ManualSaveRequired }
            assertTrue(h.transfer.acceptIncoming(a))
            h.pump()
            assertTrue(h.transfer.state is TransferState.Verified)
            assertFalse(h.transfer.acceptIncoming(b))
            assertFalse(h.transfer.acceptAllIncoming())
            // Retrying A itself IS allowed.
            h.io.exportToDownloadsImpl = { AutoSaveResult.Saved(it.name) }
            assertTrue(h.transfer.acceptIncoming(a))
            h.pump()
            assertTrue(h.transfer.state is TransferState.Idle)
        } finally {
            h.close()
        }
    }

    @Test
    fun checkOnOpenSkipsBlockingNetworkCallWhenIncomingOffersAlreadyQueued() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            h.transfer.onRemoteOffers(listOf(a))

            // First checkOnOpen runs local-only pending() without calling offeredAll().
            assertTrue(h.transfer.checkOnOpen())
            h.pump()
            assertEquals(1, h.io.pendingCalls)
            assertEquals(0, h.io.offeredAllCalls)
            assertEquals(listOf(a), h.transfer.incomingOffers)
            assertTrue(h.transfer.state is TransferState.Idle)

            // Second checkOnOpen is a no-op so Accept/Accept all stay immediately responsive.
            assertFalse(h.transfer.checkOnOpen())
            assertEquals(1, h.io.pendingCalls)
            assertEquals(0, h.io.offeredAllCalls)
        } finally {
            h.close()
        }
    }

    @Test
    fun fileOfferValueEqualityAndParseFileOffersHandleReorderedJsonKeys() {
        val hash = "a".repeat(64)
        val canonical = FileOffer("""{"name":"report.pdf","size":42,"hash":"$hash"}""", sending = false)
        val reordered = FileOffer("""{"hash":"$hash","name":"report.pdf","size":42}""", sending = false)
        assertEquals(canonical, reordered)
        assertEquals(canonical.hashCode(), reordered.hashCode())
        assertEquals(canonical.json, reordered.json)
        assertEquals(1, setOf(canonical, reordered).size)

        assertEquals(emptyList<FileOffer>(), parseFileOffers(""))
        assertEquals(emptyList<FileOffer>(), parseFileOffers("[]"))
        assertEquals(listOf(canonical), parseFileOffers("""{"hash":"$hash","size":42,"name":"report.pdf"}"""))

        val hashB = "b".repeat(64)
        val parsed = parseFileOffers(
            """[{"hash":"$hash","size":42,"name":"report.pdf"},{"name":"b.txt","size":10,"hash":"$hashB"},{"name":"report.pdf","size":42,"hash":"$hash"}]""",
        )
        assertEquals(2, parsed.size)
        assertEquals("report.pdf", parsed[0].name)
        assertEquals("b.txt", parsed[1].name)
    }

    @Test
    fun closeAndJoinCancelsPendingDeclinesAndRejectsLateRemoteOffers() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            h.transfer.onRemoteOffers(listOf(a))
            assertTrue(h.transfer.declineIncoming(a))

            // Close before ioDispatcher drains the decline job, then pump manual dispatchers so join finishes.
            val joinDispatcher = ManualDispatcher()
            val joinScope = CoroutineScope(SupervisorJob() + joinDispatcher)
            val closing = joinScope.launch { h.transfer.closeAndJoin() }
            while (!joinDispatcher.isEmpty || !h.main.isEmpty || !h.ioDispatcher.isEmpty) {
                joinDispatcher.drain()
                h.pump()
            }
            assertTrue(closing.isCompleted)
            joinScope.cancel()

            assertTrue(h.transfer.isClosed)
            assertTrue(h.io.notifications.isEmpty())
            assertTrue(h.transfer.incomingOffers.isEmpty())
            h.transfer.onRemoteOffers(listOf(a))
            assertTrue(h.transfer.incomingOffers.isEmpty())
            assertFalse(h.transfer.acceptIncoming(a))
            assertFalse(h.transfer.acceptAllIncoming())
            assertFalse(h.transfer.declineIncoming(a))
        } finally {
            h.close()
        }
    }

    @Test
    fun liveChipAndActiveHostIdsReflectSingleAndMultiIncomingQueues() {
        val h = Harness()
        try {
            val host = Host("a".repeat(64), "Mac", "ticket")
            val entry = HostTransferEntry(host, h.transfer)
            val a = offer("report.pdf", 'a', size = 2048L)
            val b = offer("slides.pdf", 'b', size = 4096L)

            assertNull(transferLiveChip(entry, onOpenHost = {}))
            assertEquals(emptyList<String>(), activeTransferHostIds(listOf(entry), emptyList()))

            // Single incoming offer preserves 1-tap Accept + dismiss chip.
            h.transfer.onRemoteOffers(listOf(a))
            val singleChip = requireNotNull(transferLiveChip(entry, onOpenHost = {}))
            assertEquals("Incoming report.pdf", singleChip.text)
            assertEquals("Accept", singleChip.action?.label)
            assertNotNull(singleChip.dismiss)
            assertEquals(listOf(host.id), activeTransferHostIds(listOf(entry), emptyList()))

            // Multiple incoming offers collapse to one summary chip with Open action and total size.
            h.transfer.onRemoteOffers(listOf(a, b))
            val multiChip = requireNotNull(transferLiveChip(entry, onOpenHost = {}))
            assertEquals("2 incoming · Mac", multiChip.text)
            assertEquals("report.pdf +1 · 6.0 KiB", multiChip.detail)
            assertEquals("Open", multiChip.action?.label)
            assertNull(multiChip.dismiss)
            assertEquals(listOf(host.id), activeTransferHostIds(listOf(entry), emptyList()))
        } finally {
            h.close()
        }
    }

    @Test
    fun acceptSelectedIncomingDownloadsSubsetInQueueOrderAndRecordsSavedFiles() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a', size = 100L)
            val b = offer("b.pdf", 'b', size = 200L)
            val c = offer("c.pdf", 'c', size = 300L)
            val d = offer("d.pdf", 'd', size = 400L)
            val unknown = offer("ghost.pdf", 'e', size = 50L)
            h.transfer.onRemoteOffers(listOf(a, b, c, d))

            assertFalse(h.transfer.acceptSelectedIncoming(emptyList()))
            assertFalse(h.transfer.acceptSelectedIncoming(listOf(unknown)))

            // Pass out-of-order + duplicate + unknown: only [a, c] download in queue order.
            assertTrue(h.transfer.acceptSelectedIncoming(listOf(c, a, unknown, a)))
            h.pump()

            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(listOf(a, c), h.io.transferred)
            assertEquals(listOf(a, c), h.io.notifications)
            assertEquals(listOf(b, d), h.transfer.incomingOffers)
            assertEquals(
                listOf(
                    SavedTransfer("c.pdf", 300L, inDownloads = true),
                    SavedTransfer("a.pdf", 100L, inDownloads = true),
                ),
                h.transfer.savedFiles,
            )
            assertEquals(
                TransferNotice.Exported("c.pdf", inDownloads = true, count = 2),
                h.transfer.observeNotice().value?.value,
            )
        } finally {
            h.close()
        }
    }

    @Test
    fun declineAllIncomingClearsQueuedOffersAndPreservesActiveSlot() {
        val h = Harness()
        try {
            val a = offer("a.pdf", 'a')
            val b = offer("b.pdf", 'b')
            val c = offer("c.pdf", 'c')
            val d = offer("d.pdf", 'd')

            // Idle: declines every incoming offer and sends host notifications.
            h.transfer.onRemoteOffers(listOf(a, b))
            assertTrue(h.transfer.declineAllIncoming())
            assertTrue(h.transfer.incomingOffers.isEmpty())
            h.pump()
            assertEquals(listOf(a, b), h.io.notifications)
            assertFalse(h.transfer.declineAllIncoming())

            // Active Copying: declines only queued offers without touching the active slot.
            val gateA = CompletableDeferred<Unit>()
            h.io.transferImpl = { file, _ -> if (file == a) gateA.await() }
            h.io.notifications.clear()
            h.transfer.onRemoteOffers(listOf(a, b, c))
            assertTrue(h.transfer.acceptIncoming(a))
            h.pump()
            assertTrue(h.transfer.state is TransferState.Copying)

            assertTrue(h.transfer.declineAllIncoming())
            assertTrue(h.transfer.state is TransferState.Copying)
            assertEquals(listOf(a), h.transfer.incomingOffers)
            assertTrue(h.transfer.queuedIncomingOffers.isEmpty())
            h.pump()
            assertEquals(listOf(b, c), h.io.notifications)

            // Active Paused: declines newly queued offer while keeping Paused(a) intact.
            h.transfer.pause()
            h.pump()
            assertTrue(h.transfer.state is TransferState.Paused)
            h.io.notifications.clear()
            h.transfer.onRemoteOffers(listOf(a, d))
            assertTrue(h.transfer.declineAllIncoming())
            h.pump()
            assertTrue(h.transfer.state is TransferState.Paused)
            assertEquals(a, h.transfer.state.file)
            assertEquals(listOf(a), h.transfer.incomingOffers)
            assertEquals(listOf(d), h.io.notifications)
            assertFalse(h.transfer.declineAllIncoming())
        } finally {
            h.close()
        }
    }

    @Test
    fun savedFilesTracksAutoSaveAndManualExportCapsAtTwentyAndClearsOnClose() {
        val h = Harness()
        try {
            val offers = (1..21).map { idx ->
                val hex = idx.toString(16).padStart(2, '0').repeat(32)
                FileOffer("""{"name":"file-$idx.txt","size":${idx * 10L},"hash":"$hex"}""", sending = false)
            }
            h.transfer.onRemoteOffers(offers)
            assertTrue(h.transfer.acceptAllIncoming())
            h.pump()

            assertEquals(20, h.transfer.savedFiles.size)
            assertEquals(SavedTransfer("file-21.txt", 210L, inDownloads = true), h.transfer.savedFiles.first())
            assertEquals(SavedTransfer("file-2.txt", 20L, inDownloads = true), h.transfer.savedFiles.last())

            // Manual SAF export prepends with inDownloads = false and maintains the 20-item cap.
            val manual = offer("manual.bin", 'f', size = 999L)
            h.io.pendingOffer = manual
            h.io.readyOffer = manual
            assertTrue(h.transfer.checkOnOpen())
            h.pump()
            assertTrue(h.transfer.state is TransferState.Verified)
            assertTrue(h.transfer.refreshTarget(null, FakeTarget("saf-dest")))
            h.pump()

            assertEquals(20, h.transfer.savedFiles.size)
            assertEquals(SavedTransfer("manual.bin", 999L, inDownloads = false), h.transfer.savedFiles.first())
            assertEquals(SavedTransfer("file-3.txt", 30L, inDownloads = true), h.transfer.savedFiles.last())

            // Closing clears savedFiles.
            h.transfer.close()
            assertTrue(h.transfer.savedFiles.isEmpty())
        } finally {
            h.close()
        }
    }
}
