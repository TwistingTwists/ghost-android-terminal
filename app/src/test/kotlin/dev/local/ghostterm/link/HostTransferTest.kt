package dev.local.ghostterm.link

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkFailure
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HostTransferTest {
    private class FakeTarget(val name: String) : TransferTarget

    private class FakeClock(var nowMs: Long = 100L) : () -> Long {
        override fun invoke(): Long = nowMs
        fun advance(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        private class Scheduled(val fireAtMs: Long, val task: () -> Unit, var cancelled: Boolean = false)
        private val tasks = mutableListOf<Scheduled>()

        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable {
            val entry = Scheduled(clock.nowMs + delayMs, task)
            tasks.add(entry)
            return AutoCloseable { entry.cancelled = true }
        }

        fun advanceAndFire(deltaMs: Long) {
            clock.advance(deltaMs)
            while (true) {
                val next = tasks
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
        var dispatchCount = 0
            private set

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatchCount += 1
            queue.addLast(block)
        }

        fun resetDispatchCount() {
            dispatchCount = 0
        }

        fun drain() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private class FakeIo : HostTransferIo {
        var pendingOffer: FileOffer? = null
        var readyOffer: FileOffer? = null
        var offeredRemote: FileOffer? = null
        var offeredAllRemote: List<FileOffer>? = null
        var prepareImpl: suspend (TransferTarget) -> FileOffer = { error("unexpected prepare") }
        var transferImpl: suspend (FileOffer, (Long) -> Unit) -> Unit = { _, _ -> }
        var exportImpl: (TransferTarget) -> Unit = {}
        var exportToDownloadsImpl: (FileOffer) -> AutoSaveResult = { AutoSaveResult.ManualSaveRequired }
        var discardImpl: (FileOffer) -> Unit = {}

        var checkCalls = 0
        var offeredAllCalls = 0
        var exportCalls = 0
        var exportToDownloadsCalls = 0
        var discardCalls = 0
        var transferCalls = 0

        override fun pending(): FileOffer? {
            checkCalls += 1
            return pendingOffer
        }

        override fun ready(offer: FileOffer): Boolean = readyOffer == offer
        override fun offered(): FileOffer? = offeredRemote
        override fun offeredAll(): List<FileOffer> {
            offeredAllCalls += 1
            return offeredAllRemote ?: listOfNotNull(offered())
        }
        override suspend fun prepare(source: TransferTarget): FileOffer = prepareImpl(source)
        override suspend fun transfer(offer: FileOffer, onProgress: (Long) -> Unit) {
            transferCalls += 1
            transferImpl(offer, onProgress)
        }

        override fun export(destination: TransferTarget) {
            exportCalls += 1
            exportImpl(destination)
        }

        override fun exportToDownloads(offer: FileOffer): AutoSaveResult {
            exportToDownloadsCalls += 1
            return exportToDownloadsImpl(offer)
        }

        val notifications = mutableListOf<FileOffer>()
        var offline = false
        override fun notifyDiscard(offer: FileOffer) {
            notifications += offer
            if (offline) throw java.io.IOException("offline")
        }

        override fun discard(offer: FileOffer) {
            discardCalls += 1
            discardImpl(offer)
        }
    }

    private class Harness {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val io = FakeIo()
        val transfer = HostTransfer(
            scope = scope,
            io = io,
            ioDispatcher = ioDispatcher,
            clock = clock,
            scheduler = scheduler,
        )

        fun drainAll() {
            while (!main.isEmpty || !ioDispatcher.isEmpty) {
                main.drain()
                ioDispatcher.drain()
            }
        }

        fun closeScope() {
            scope.cancel()
            main.drain()
            ioDispatcher.drain()
        }
    }

    private fun sampleOffer(
        name: String = "notes.txt",
        size: Long = 100L,
        sending: Boolean = true,
        hashChar: Char = 'a',
    ): FileOffer {
        val hash = hashChar.toString().repeat(64)
        return FileOffer("""{"name":"$name","size":$size,"hash":"$hash"}""", sending)
    }

    @Test
    fun checkOnOpenRefreshesOnlyWhenIdleAndEmitsNoReceipt() {
        val h = Harness()
        try {
            val remote = sampleOffer(name = "incoming.bin", sending = false)
            h.io.offeredRemote = remote

            assertTrue(h.transfer.checkOnOpen())
            assertTrue(h.transfer.state is TransferState.Checking)
            h.drainAll()

            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(listOf(remote), h.transfer.incomingOffers)
            assertNull(h.transfer.observeNotice().value)

            // Calling checkOnOpen() again when offers are already queued and local was checked does not re-run I/O.
            val beforeChecks = h.io.checkCalls
            assertFalse(h.transfer.checkOnOpen())
            assertEquals(beforeChecks, h.io.checkCalls)

            // Paused must not be overwritten by checkOnOpen().
            val gate = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, _ -> gate.await() }
            assertTrue(h.transfer.acceptIncoming(remote))
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Copying)
            h.transfer.pause()
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Paused)
            assertFalse(h.transfer.checkOnOpen())
            assertNull(h.transfer.observeNotice().value)

            // Verified must not be overwritten by checkOnOpen().
            h.io.transferImpl = { _, _ -> }
            h.transfer.transfer()
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Verified)
            assertFalse(h.transfer.checkOnOpen())
            assertNull(h.transfer.observeNotice().value)

            // Failed(retry) must not be overwritten by checkOnOpen().
            h.io.pendingOffer = remote
            h.io.readyOffer = remote
            h.io.exportImpl = { throw IOException("disk full") }
            assertTrue(h.transfer.refreshTarget(null, FakeTarget("dest")))
            h.drainAll()
            val failed = h.transfer.state as TransferState.Failed
            assertFalse(failed.fromCheck)
            assertTrue(failed.retry is TransferState.Verified)
            assertFalse(h.transfer.checkOnOpen())
            assertSame(failed, h.transfer.state)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun checkFailureMarksFromCheckAndEmitsNoReceipt() {
        val h = Harness()
        try {
            h.io.offeredRemote = null
            h.io.pendingOffer = null
            val failingIo = object : HostTransferIo by h.io {
                override fun offeredAll(): List<FileOffer> = throw IOException("network down")
            }
            val transfer = HostTransfer(h.scope, failingIo, h.ioDispatcher, h.clock, h.scheduler)

            assertTrue(transfer.checkOnOpen())
            h.main.drain()
            h.ioDispatcher.drain()
            h.main.drain()

            val failed = transfer.state as TransferState.Failed
            assertTrue(failed.fromCheck)
            assertTrue(failed.retry is TransferState.Idle)
            assertNull(transfer.observeNotice().value)
            assertFalse(transfer.checkOnOpen())
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun prepareShowsWorkingThenOfferedReceiptAndNeverAutoSends() {
        val h = Harness()
        try {
            val prepared = sampleOffer(name = "draft.pdf", size = 4096L, sending = true)
            val gate = CompletableDeferred<Unit>()
            h.io.prepareImpl = {
                gate.await()
                prepared
            }

            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.main.drain()
            assertSame(TransferState.Preparing, h.transfer.state)
            assertNull(h.transfer.observeNotice().value)

            gate.complete(Unit)
            h.drainAll()

            assertTrue(h.transfer.state is TransferState.Offered)
            assertEquals(prepared, h.transfer.state.file)
            assertEquals(0, h.io.transferCalls)
            val receipt = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(TransferNotice.Offered(prepared), receipt.value)
            assertEquals(HostTransfer.NOTICE_DURATION_MS, receipt.remainingMs)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun zeroByteCopyUsesFallbackProgressWithoutNaN() {
        val h = Harness()
        try {
            val empty = sampleOffer(name = "empty.txt", size = 0L, sending = true)
            h.io.prepareImpl = { empty }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()

            val gate = CompletableDeferred<Unit>()
            lateinit var emitProgress: (Long) -> Unit
            h.io.transferImpl = { _, onProgress ->
                emitProgress = onProgress
                gate.await()
            }

            h.transfer.transfer()
            h.main.drain()
            h.ioDispatcher.drain()
            val copying = h.transfer.state as TransferState.Copying
            assertNull(copying.progress)
            assertEquals(0L, copying.bytes)

            emitProgress(0L)
            h.drainAll()
            val afterUpdate = h.transfer.state as TransferState.Copying
            assertNull(afterUpdate.progress)
            assertEquals(0L, afterUpdate.bytes)

            // Non-zero offer bounds progress to 0f..1f.
            val nonZero = sampleOffer(name = "data.bin", size = 50L, sending = true)
            assertEquals(0.4f, TransferState.Copying(nonZero, bytes = 20L).progress)
            assertEquals(1.0f, TransferState.Copying(nonZero, bytes = 99L).progress)

            gate.complete(Unit)
            h.drainAll()
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun pauseAndResumeRejectStaleAttemptId() {
        val h = Harness()
        try {
            val file = sampleOffer(name = "archive.tar", size = 1000L, sending = true)
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()

            val gate1 = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, _ -> gate1.await() }
            h.transfer.transfer()
            h.main.drain()
            val firstCopy = h.transfer.state as TransferState.Copying
            assertTrue(firstCopy.attemptId > 0L)

            assertTrue(h.transfer.pauseAttempt(firstCopy.attemptId))
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Paused)
            assertNull(h.transfer.observeNotice().value)

            val gate2 = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, _ -> gate2.await() }
            h.transfer.transfer()
            h.main.drain()
            val secondCopy = h.transfer.state as TransferState.Copying
            assertNotEquals(firstCopy.attemptId, secondCopy.attemptId)

            // Stale pause click targeting the first attempt must NOT cancel the second copy.
            assertFalse(h.transfer.pauseAttempt(firstCopy.attemptId))
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Copying)
            assertEquals(secondCopy.attemptId, (h.transfer.state as TransferState.Copying).attemptId)

            gate2.complete(Unit)
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(TransferNotice.Sent(file.name), h.transfer.observeNotice().value?.value)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun sendEmitsSentOnceAndReplacesMatchingOfferedNotice() {
        val h = Harness()
        try {
            val file = sampleOffer(name = "report.txt", size = 200L, sending = true)
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()
            assertEquals(TransferNotice.Offered(file), h.transfer.observeNotice().value?.value)

            h.io.transferImpl = { _, _ -> }
            h.transfer.transfer()
            h.drainAll()

            assertTrue(h.transfer.state is TransferState.Idle)
            val sent = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(TransferNotice.Sent(file.name), sent.value)

            // Dismissing leaves queue empty (no second Sent or lingering Offered).
            h.transfer.dismissNotice(sent.id)
            assertNull(h.transfer.observeNotice().value)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun receiveStaysVerifiedWithoutTransientSuccessReceipt() {
        val h = Harness()
        try {
            val incoming = sampleOffer(name = "photo.jpg", size = 512L, sending = false)
            h.transfer.onRemoteOffers(listOf(incoming))

            h.io.transferImpl = { _, _ -> }
            assertTrue(h.transfer.acceptIncoming(incoming))
            h.drainAll()

            assertTrue(h.transfer.state is TransferState.Verified)
            assertEquals(incoming, h.transfer.state.file)
            assertNull(h.transfer.observeNotice().value)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun exportFailurePreservesRetryAndSuccessEmitsExportedOnlyAfterWrite() {
        val h = Harness()
        try {
            val incoming = sampleOffer(name = "backup.bin", size = 128L, sending = false)
            h.io.pendingOffer = incoming
            h.io.readyOffer = incoming
            assertTrue(h.transfer.checkOnOpen())
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Verified)

            h.io.exportImpl = { throw LinkFailure(15, "opaque diagnostic") }
            assertTrue(h.transfer.refreshTarget(null, FakeTarget("dest-fail")))
            h.drainAll()

            val failed = h.transfer.state as TransferState.Failed
            assertFalse(failed.fromCheck)
            assertTrue(failed.retry is TransferState.Verified)
            assertEquals("Free space on the receiving device.", failed.message)
            val failNotice = requireNotNull(h.transfer.observeNotice().value)
            assertTrue(failNotice.value is TransferNotice.Failed)
            h.transfer.dismissNotice(failNotice.id)

            // Retry succeeds; Exported appears only after export finishes.
            val gate = CompletableDeferred<Unit>()
            h.io.exportImpl = {
                check(gate.isCompleted) { "Export must not emit before write finishes" }
            }
            assertTrue(h.transfer.refreshTarget(null, FakeTarget("dest-ok")))
            h.main.drain()
            assertEquals(TransferState.Exporting(incoming), h.transfer.state)
            assertNull(h.transfer.observeNotice().value)

            gate.complete(Unit)
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(2, h.io.exportCalls)
            assertEquals(TransferNotice.Exported(incoming.name), h.transfer.observeNotice().value?.value)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun offlineDiscardReleasesPickerAndSuppressesOnlyTheDeclinedOffer() {
        val hSend = Harness()
        try {
            val file = sampleOffer(name = "first.bin", size = 5L, sending = true)
            hSend.io.pendingOffer = file
            hSend.io.discardImpl = { hSend.io.pendingOffer = null }
            hSend.io.offline = true
            hSend.transfer.checkOnOpen()
            hSend.drainAll()
            hSend.transfer.discard()
            hSend.drainAll()
            assertEquals(listOf(file), hSend.io.notifications)
            assertTrue(hSend.transfer.state is TransferState.Idle)
        } finally {
            hSend.transfer.close()
            hSend.closeScope()
        }

        val hRecv = Harness()
        try {
            val first = sampleOffer(name = "first.bin", size = 5L, sending = false, hashChar = 'a')
            val second = sampleOffer(name = "second.bin", size = 7L, sending = false, hashChar = 'b')
            hRecv.io.offeredRemote = first
            hRecv.io.offline = true
            hRecv.transfer.checkOnOpen()
            hRecv.drainAll()
            assertEquals(listOf(first), hRecv.transfer.incomingOffers)

            assertTrue(hRecv.transfer.declineIncoming(first))
            hRecv.drainAll()
            assertEquals(listOf(first), hRecv.io.notifications)
            assertTrue(hRecv.transfer.incomingOffers.isEmpty())

            // Re-checking while offline keeps the declined offer suppressed.
            assertTrue(hRecv.transfer.checkOnOpen())
            hRecv.drainAll()
            assertTrue(hRecv.transfer.incomingOffers.isEmpty())

            // A new offer appears normally.
            hRecv.io.offeredRemote = second
            assertTrue(hRecv.transfer.checkOnOpen())
            hRecv.drainAll()
            assertEquals(listOf(second), hRecv.transfer.incomingOffers)
        } finally {
            hRecv.transfer.close()
            hRecv.closeScope()
        }
    }

    @Test
    fun discardPauseAndCancelEmitNoSuccessReceiptAndRestorePriorState() {
        val h = Harness()
        try {
            val file = sampleOffer(name = "clip.bin", size = 256L, sending = true)
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Offered)
            assertEquals(TransferNotice.Offered(file), h.transfer.observeNotice().value?.value)

            // Cancel during discard restores Offered.
            val discardGate = CompletableDeferred<Unit>()
            h.io.discardImpl = {
                if (!discardGate.isCompleted) {
                    throw kotlinx.coroutines.CancellationException("cancelled")
                }
            }
            h.transfer.discard()
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Offered)

            // Completed discard moves to Idle, dismisses Offered, and emits no success receipt.
            discardGate.complete(Unit)
            h.io.discardImpl = {}
            h.transfer.discard()
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertNull(h.transfer.observeNotice().value)

            // Cancel during prepare restores Idle with no receipt.
            val prepGate = CompletableDeferred<Unit>()
            h.io.prepareImpl = {
                prepGate.await()
                file
            }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src2"), null))
            h.main.drain()
            assertSame(TransferState.Preparing, h.transfer.state)
            h.transfer.cancel()
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertNull(h.transfer.observeNotice().value)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun lateProgressAfterCompletionOrCancelOrCloseIsIgnored() {
        val h = Harness()
        try {
            val file = sampleOffer(name = "stream.bin", size = 1000L, sending = true)
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()

            lateinit var lateCallback: (Long) -> Unit
            h.io.transferImpl = { _, onProgress ->
                lateCallback = onProgress
                onProgress(200L)
            }
            h.transfer.transfer()
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)

            // Fire late progress after completion.
            lateCallback(999L)
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)

            // Cancel scenario.
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()
            val gate = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, onProgress ->
                lateCallback = onProgress
                gate.await()
            }
            h.transfer.transfer()
            h.main.drain()
            h.ioDispatcher.drain()
            assertTrue(h.transfer.state is TransferState.Copying)
            h.transfer.pause()
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Paused)
            lateCallback(500L)
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Paused)

            // Close scenario.
            h.transfer.transfer()
            h.main.drain()
            assertTrue(h.transfer.state is TransferState.Copying)
            h.transfer.close()
            lateCallback(800L)
            h.drainAll()
            assertTrue(h.transfer.isClosed)
            assertNull(h.transfer.observeNotice().value)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun visibleToHiddenHandoffPreservesReceiptIdentityAndRemainingTime() {
        val h = Harness()
        try {
            val file = sampleOffer(name = "handoff.txt", size = 100L, sending = true)
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()
            h.transfer.transfer()
            h.drainAll()

            val initial = requireNotNull(h.transfer.observeNotice().value)
            val id = initial.id
            assertEquals(6_000L, initial.remainingMs)

            // Visible dialog presents the receipt.
            val dialogToken = PresentationToken.next()
            assertTrue(h.transfer.presentNotice(id, dialogToken))
            h.scheduler.advanceAndFire(2_500L)
            assertEquals(id, h.transfer.observeNotice().value?.id)

            // Hiding hands off the exact same NoticeId with 3,500 ms remaining.
            h.transfer.hideNotice(dialogToken)
            val pending = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(id, pending.id)
            assertFalse(pending.presenting)
            assertEquals(3_500L, pending.remainingMs)

            // Hidden chip takes over the same receipt identity.
            val chipToken = PresentationToken.next()
            assertTrue(h.transfer.presentNotice(id, chipToken))
            h.scheduler.advanceAndFire(3_499L)
            assertEquals(id, h.transfer.observeNotice().value?.id)
            h.scheduler.advanceAndFire(1L)
            assertNull(h.transfer.observeNotice().value)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun forgettingHostClosesVisibleAndWaitingReceiptsWithoutAffectingSiblingHost() = runBlocking {
        val hA = Harness()
        val hB = Harness()
        try {
            val fileA1 = sampleOffer(name = "a1.txt", sending = true, hashChar = 'a')
            val fileA2 = sampleOffer(name = "a2.txt", sending = true, hashChar = 'b')
            val fileB = sampleOffer(name = "b1.txt", sending = true, hashChar = 'c')

            // Host A gets a visible head receipt (Sent) AND a waiting receipt (Offered).
            hA.io.prepareImpl = { fileA1 }
            assertTrue(hA.transfer.refreshTarget(FakeTarget("a1"), null))
            hA.drainAll()
            hA.transfer.transfer()
            hA.drainAll()
            val headA = requireNotNull(hA.transfer.observeNotice().value)
            val tokenA = PresentationToken.next()
            assertTrue(hA.transfer.presentNotice(headA.id, tokenA))

            hA.io.prepareImpl = { fileA2 }
            assertTrue(hA.transfer.refreshTarget(FakeTarget("a2"), null))
            hA.drainAll()

            // Host B has an active transfer and receipt.
            hB.io.prepareImpl = { fileB }
            assertTrue(hB.transfer.refreshTarget(FakeTarget("b1"), null))
            hB.drainAll()
            hB.transfer.transfer()
            hB.drainAll()
            val headB = requireNotNull(hB.transfer.observeNotice().value)
            assertEquals(TransferNotice.Sent(fileB.name), headB.value)

            // Forget host A: closeAndJoin suppresses both visible and waiting receipts and rejects stale actions.
            hA.transfer.closeAndJoin()
            assertTrue(hA.transfer.isClosed)
            assertNull(hA.transfer.observeNotice().value)
            assertFalse(hA.transfer.checkOnOpen())
            assertFalse(hA.transfer.refreshTarget(FakeTarget("late"), null))
            hA.transfer.transfer()
            hA.transfer.discard()
            assertFalse(hA.transfer.presentNotice(headA.id, PresentationToken.next()))

            // Host B is completely unaffected.
            assertFalse(hB.transfer.isClosed)
            assertEquals(headB.id, hB.transfer.observeNotice().value?.id)

            // Re-adding host A creates a fresh owner that works independently.
            val freshA = HostTransfer(hA.scope, hA.io, hA.ioDispatcher, hA.clock, hA.scheduler)
            val incomingA = sampleOffer(name = "fresh.bin", sending = false, hashChar = 'd')
            hA.io.offeredRemote = incomingA
            assertTrue(freshA.checkOnOpen())
            hA.drainAll()
            assertEquals(listOf(incomingA), freshA.incomingOffers)
        } finally {
            hA.closeScope()
            hB.closeScope()
        }
    }

    @Test
    fun failureReplacesOfferedReceiptImmediatelyAndRepeatsNeverQueueDuplicates() {
        val h = Harness()
        try {
            val file = sampleOffer(name = "report.txt", size = 2048L, sending = true)
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()
            val offered = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(TransferNotice.Offered(file), offered.value)
            val offeredToken = PresentationToken.next()
            assertTrue(h.transfer.presentNotice(offered.id, offeredToken))

            // Failing the send replaces the still-visible Send? receipt immediately.
            h.io.transferImpl = { _, _ -> throw IOException("network lost") }
            h.transfer.transfer()
            h.drainAll()
            val failed = h.transfer.state as TransferState.Failed
            assertTrue(failed.retry is TransferState.Paused)
            val failure = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(TransferNotice.Failed(failed.message, failed.retry), failure.value)
            assertNotEquals(offered.id, failure.id)
            assertEquals(HostTransfer.NOTICE_DURATION_MS, failure.remainingMs)
            assertFalse(h.transfer.presentNotice(offered.id, offeredToken))

            // The failure receipt expires on its own timer; no Offered/Failed backlog promotes.
            val failureToken = PresentationToken.next()
            assertTrue(h.transfer.presentNotice(failure.id, failureToken))
            h.scheduler.advanceAndFire(HostTransfer.NOTICE_DURATION_MS - 1L)
            assertNotNull(h.transfer.observeNotice().value)
            h.scheduler.advanceAndFire(1L)
            assertNull(h.transfer.observeNotice().value)

            // Retrying and failing twice keeps one current failure instead of stacking a second.
            h.transfer.transfer()
            h.drainAll()
            val firstRepeat = requireNotNull(h.transfer.observeNotice().value)
            assertTrue(firstRepeat.value is TransferNotice.Failed)
            h.transfer.transfer()
            h.drainAll()
            val secondRepeat = requireNotNull(h.transfer.observeNotice().value)
            assertTrue(secondRepeat.value is TransferNotice.Failed)
            assertNotEquals(firstRepeat.id, secondRepeat.id)
            assertEquals(HostTransfer.NOTICE_DURATION_MS, secondRepeat.remainingMs)
            val token = PresentationToken.next()
            assertTrue(h.transfer.presentNotice(secondRepeat.id, token))
            h.scheduler.advanceAndFire(HostTransfer.NOTICE_DURATION_MS)
            assertNull(h.transfer.observeNotice().value)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun startingCopyClearsStaleOfferReceiptAndStillHandsOffPausedSendReceipt() {
        val h = Harness()
        try {
            val file = sampleOffer(name = "archive.tar", size = 4096L, sending = true)
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()
            assertEquals(TransferNotice.Offered(file), h.transfer.observeNotice().value?.value)

            val gate = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, _ -> gate.await() }
            h.transfer.transfer()
            h.main.drain()
            h.ioDispatcher.drain()
            val copying = h.transfer.state as TransferState.Copying
            assertNull(h.transfer.observeNotice().value)

            assertTrue(h.transfer.pauseAttempt(copying.attemptId))
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Paused)
            assertNull(h.transfer.observeNotice().value)

            val secondGate = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, _ -> secondGate.await() }
            h.transfer.transfer()
            h.main.drain()
            assertTrue(h.transfer.state is TransferState.Copying)
            secondGate.complete(Unit)
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)

            val sent = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(TransferNotice.Sent(file.name), sent.value)
            val dialogToken = PresentationToken.next()
            assertTrue(h.transfer.presentNotice(sent.id, dialogToken))
            h.scheduler.advanceAndFire(2_000L)
            h.transfer.hideNotice(dialogToken)
            val hidden = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(sent.id, hidden.id)
            assertFalse(hidden.presenting)
            assertEquals(4_000L, hidden.remainingMs)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun automaticCheckKeepsPendingSentReceiptWhileOpeningFiles() {
        val h = Harness()
        try {
            val file = sampleOffer(name = "handoff.txt", size = 100L, sending = true)
            val incoming = sampleOffer(name = "incoming.txt", size = 64L, sending = false, hashChar = 'b')
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()
            h.transfer.transfer()
            h.drainAll()
            val sent = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(TransferNotice.Sent(file.name), sent.value)

            // Reopening Files runs an automatic check while Idle; the pending outcome survives
            // until the dialog hands it off or its own presentation expires.
            h.io.offeredRemote = incoming
            assertTrue(h.transfer.checkOnOpen())
            h.main.drain()
            assertSame(TransferState.Checking, h.transfer.state)
            assertEquals(sent.id, h.transfer.observeNotice().value?.id)
            h.ioDispatcher.drain()
            h.main.drain()
            assertEquals(listOf(incoming), h.transfer.incomingOffers)
            assertEquals(sent.id, h.transfer.observeNotice().value?.id)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun closeInvalidatesProtectedWorkAndReceiptsBeforeCancellation() {
        val h = Harness()
        try {
            val file = sampleOffer(name = "secret.bin", size = 100L, sending = true)
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()
            h.transfer.transfer()
            h.drainAll()
            val receipt = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(TransferNotice.Sent(file.name), receipt.value)

            // Start another transfer that will still be running when lock() calls close().
            assertTrue(h.transfer.refreshTarget(FakeTarget("src2"), null))
            h.drainAll()
            val gate = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, _ -> gate.await() }
            h.transfer.transfer()
            h.main.drain()
            assertTrue(h.transfer.state is TransferState.Copying)

            // Simulate lock(): close() invalidates receipts and prevents late outcome resurrection.
            h.transfer.close()
            assertTrue(h.transfer.isClosed)
            assertNull(h.transfer.observeNotice().value)

            gate.complete(Unit)
            h.drainAll()
            assertNull(h.transfer.observeNotice().value)
            assertFalse(h.transfer.presentNotice(receipt.id, PresentationToken.next()))
            assertFalse(h.transfer.checkOnOpen())
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun cancelDuringNotifyDiscardStaysIdleAndSuppressesIncomingOffer() {
        val h = Harness()
        try {
            val incoming = sampleOffer(name = "offer.bin", size = 512L, sending = false)
            h.io.pendingOffer = incoming
            h.io.offeredRemote = incoming
            var localDeleted = false
            val notified = mutableListOf<FileOffer>()
            lateinit var transfer: HostTransfer
            val io = object : HostTransferIo by h.io {
                override fun discard(offer: FileOffer) {
                    localDeleted = true
                    h.io.pendingOffer = null
                }

                override fun notifyDiscard(offer: FileOffer) {
                    notified += offer
                    // Cancel mid-notifyDiscard after local files have already been deleted.
                    transfer.cancel()
                    throw kotlinx.coroutines.CancellationException("cancelled")
                }
            }
            transfer = HostTransfer(h.scope, io, h.ioDispatcher, h.clock, h.scheduler)

            fun drain() {
                while (true) {
                    h.main.drain()
                    h.ioDispatcher.drain()
                    h.main.drain()
                    val before = transfer.state
                    h.ioDispatcher.drain()
                    h.main.drain()
                    if (transfer.state === before) break
                }
            }

            transfer.onRemoteOffers(listOf(incoming))
            assertTrue(transfer.checkOnOpen())
            drain()
            assertTrue(transfer.state is TransferState.Paused)
            assertEquals(incoming, transfer.state.file)

            transfer.discard()
            drain()
            assertTrue(localDeleted)
            assertEquals(listOf(incoming), notified)
            assertTrue(transfer.state is TransferState.Idle)
            assertEquals("Removed on phone.", transfer.state.message)
            assertNull(transfer.state.file)
            assertTrue(transfer.incomingOffers.isEmpty())
            assertNull(transfer.observeNotice().value)

            // Reopening Files while the legacy host still lists the declined offer must suppress it.
            assertTrue(transfer.checkOnOpen())
            drain()
            assertTrue(transfer.state is TransferState.Idle)
            assertTrue(transfer.incomingOffers.isEmpty())
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun progressThrottlesBurstWhileGuaranteeingFirstResumedAndFinalTicks() {
        val h = Harness()
        try {
            val total = 256L * 1024L * 1024L
            val file = sampleOffer(name = "big.bin", size = total, sending = true)
            h.io.prepareImpl = { file }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()

            val gate = CompletableDeferred<Unit>()
            lateinit var emit: (Long) -> Unit
            h.io.transferImpl = { _, onProgress ->
                emit = onProgress
                gate.await()
            }
            h.transfer.transfer()
            h.main.drain()
            h.ioDispatcher.drain()
            h.main.resetDispatchCount()

            val observed = mutableListOf<Long>()
            var pos = 0L
            emit(0L)
            h.main.drain()
            observed += (h.transfer.state as TransferState.Copying).bytes
            while (pos < total) {
                pos = (pos + 65536L).coerceAtMost(total)
                emit(pos)
                val before = h.main.dispatchCount
                h.main.drain()
                if (h.main.dispatchCount > before || observed.last() != (h.transfer.state as TransferState.Copying).bytes) {
                    val current = (h.transfer.state as TransferState.Copying).bytes
                    if (current != observed.last()) observed += current
                }
            }

            assertEquals(0L, observed.first())
            assertEquals(total, observed.last())
            assertTrue(observed.zipWithNext().all { it.first < it.second })
            assertTrue(
                "Expected <= 105 throttled dispatches for 256 MiB, got ${h.main.dispatchCount}",
                h.main.dispatchCount <= 105,
            )

            gate.complete(Unit)
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(TransferNotice.Sent(file.name), h.transfer.observeNotice().value?.value)

            // Resumed transfer must emit its resumed offset immediately and final byte immediately.
            val resumeOffset = 128L * 1024L * 1024L + 123L
            assertTrue(h.transfer.refreshTarget(FakeTarget("src2"), null))
            h.drainAll()
            val gate2 = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, onProgress ->
                emit = onProgress
                gate2.await()
            }
            h.transfer.transfer()
            h.main.drain()
            h.ioDispatcher.drain()
            h.main.resetDispatchCount()

            emit(resumeOffset)
            h.main.drain()
            assertEquals(resumeOffset, (h.transfer.state as TransferState.Copying).bytes)

            // Small step below threshold at same timestamp is throttled.
            emit(resumeOffset + 65536L)
            assertEquals(1, h.main.dispatchCount)

            // Final byte always commits immediately regardless of clock/byte delta.
            emit(total)
            h.main.drain()
            assertEquals(total, (h.transfer.state as TransferState.Copying).bytes)
            assertEquals(2, h.main.dispatchCount)

            gate2.complete(Unit)
            h.drainAll()
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun progressSlowTricklingTransferCommitsOnTimeIntervalAndIgnoresDuplicates() {
        val h = Harness()
        try {
            val total = 512L * 1024L // < 1 MiB byte threshold
            val file = sampleOffer(name = "trickle.bin", size = total, sending = false)
            h.transfer.onRemoteOffers(listOf(file))

            val gate = CompletableDeferred<Unit>()
            lateinit var emit: (Long) -> Unit
            h.io.transferImpl = { _, onProgress ->
                emit = onProgress
                gate.await()
            }
            assertTrue(h.transfer.acceptIncoming(file))
            h.main.drain()
            h.ioDispatcher.drain()
            h.main.resetDispatchCount()

            emit(0L)
            h.main.drain()
            assertEquals(0L, (h.transfer.state as TransferState.Copying).bytes)
            assertEquals(1, h.main.dispatchCount)

            // Sub-interval tick (< 50ms, < 1 MiB) is coalesced.
            h.clock.advance(HostTransfer.PROGRESS_INTERVAL_MS - 1L)
            emit(65536L)
            assertEquals(1, h.main.dispatchCount)

            // Reaching >= 50ms commits live progress even for small byte increments.
            h.clock.advance(1L)
            emit(131072L)
            h.main.drain()
            assertEquals(131072L, (h.transfer.state as TransferState.Copying).bytes)
            assertEquals(2, h.main.dispatchCount)

            // Duplicate / regressing ticks are ignored even after >= 50ms.
            h.clock.advance(HostTransfer.PROGRESS_INTERVAL_MS)
            emit(131072L)
            emit(65536L)
            assertEquals(2, h.main.dispatchCount)

            // Final byte commits immediately even with 0ms elapsed.
            emit(total)
            h.main.drain()
            assertEquals(total, (h.transfer.state as TransferState.Copying).bytes)
            assertEquals(3, h.main.dispatchCount)

            gate.complete(Unit)
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Verified)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun linkFilesExportCopiesWithLargeBufferAndPreservesExactContent() {
        val root = Files.createTempDirectory("link-files-export-test").toFile()
        try {
            val hostId = "b".repeat(64)
            val transferDir = File(root, "transfers/$hostId").apply { mkdirs() }
            val received = File(transferDir, "received")
            val payload = ByteArray(1024 * 1024 + 123) { (it * 37 % 251).toByte() }
            received.writeBytes(payload)

            val files = LinkFiles(LinkAccess(ByteArray(32)), Host(hostId, "Mac", "ticket"), root)
            val capture = ByteArrayOutputStream()
            var writeCalls = 0
            var maxWriteLen = 0
            val countingOut = object : OutputStream() {
                override fun write(b: Int) {
                    writeCalls += 1
                    capture.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    writeCalls += 1
                    if (len > maxWriteLen) maxWriteLen = len
                    capture.write(b, off, len)
                }
            }
            files.copyReceivedTo(countingOut)

            assertArrayEquals(payload, capture.toByteArray())
            assertEquals(EXPORT_BUFFER_BYTES, maxWriteLen)
            assertEquals(5, writeCalls) // 4 x 256 KiB + 1 x 123 B (vs 129 writes at 8 KiB)

            // Empty file copies cleanly with zero writes.
            received.writeBytes(ByteArray(0))
            writeCalls = 0
            capture.reset()
            files.copyReceivedTo(countingOut)
            assertEquals(0, capture.size())
            assertEquals(0, writeCalls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun acceptIncomingHappyPathThrottlesProgressExportsToDownloadsAndNotifiesHost() {
        val h = Harness()
        try {
            val total = 4L * 1024L * 1024L
            val incoming = sampleOffer(name = "report.pdf", size = total, sending = false)
            h.transfer.onRemoteOffers(listOf(incoming))
            assertEquals(listOf(incoming), h.transfer.incomingOffers)

            val transferGate = CompletableDeferred<Unit>()
            lateinit var emitProgress: (Long) -> Unit
            h.io.transferImpl = { _, onProgress ->
                emitProgress = onProgress
                transferGate.await()
            }
            h.io.exportToDownloadsImpl = { AutoSaveResult.Saved("report (1).pdf") }

            assertTrue(h.transfer.acceptIncoming(incoming))
            h.main.drain()
            h.ioDispatcher.drain()
            assertTrue(h.transfer.state is TransferState.Copying)
            h.main.resetDispatchCount()

            emitProgress(0L)
            h.main.drain()
            assertEquals(0L, (h.transfer.state as TransferState.Copying).bytes)
            // Small step below byte/time threshold is throttled.
            emitProgress(65_536L)
            assertEquals(1, h.main.dispatchCount)
            // Time threshold allows commit.
            h.clock.advance(HostTransfer.PROGRESS_INTERVAL_MS)
            emitProgress(131_072L)
            h.main.drain()
            assertEquals(131_072L, (h.transfer.state as TransferState.Copying).bytes)

            transferGate.complete(Unit)
            // First io completion advances state to Exporting on main before exportToDownloads runs.
            h.ioDispatcher.drain()
            h.main.drain()
            assertEquals(TransferState.Exporting(incoming), h.transfer.state)

            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertTrue(h.transfer.incomingOffers.isEmpty())
            assertEquals(1, h.io.exportToDownloadsCalls)
            assertEquals(listOf(incoming), h.io.notifications)
            val notice = requireNotNull(h.transfer.observeNotice().value)
            assertEquals(TransferNotice.Exported("report (1).pdf", inDownloads = true), notice.value)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun acceptIncomingOfflineNotifyDiscardStillSucceedsAndSuppressesSameOffer() {
        val h = Harness()
        try {
            val incoming = sampleOffer(name = "photo.jpg", size = 512L, sending = false, hashChar = 'a')
            val nextOffer = sampleOffer(name = "other.jpg", size = 256L, sending = false, hashChar = 'b')
            h.io.offeredRemote = incoming
            h.io.offline = true
            h.io.exportToDownloadsImpl = { AutoSaveResult.Saved(incoming.name) }

            h.transfer.onRemoteOffers(listOf(incoming))
            assertTrue(h.transfer.acceptIncoming(incoming))
            h.drainAll()

            assertTrue(h.transfer.state is TransferState.Idle)
            assertTrue(h.transfer.incomingOffers.isEmpty())
            assertEquals(listOf(incoming), h.io.notifications)
            assertEquals(
                TransferNotice.Exported(incoming.name, inDownloads = true),
                h.transfer.observeNotice().value?.value,
            )

            // Re-pushing or checking the same offer while offline stays suppressed.
            h.transfer.onRemoteOffers(listOf(incoming))
            assertTrue(h.transfer.incomingOffers.isEmpty())
            assertTrue(h.transfer.checkOnOpen())
            h.drainAll()
            assertTrue(h.transfer.incomingOffers.isEmpty())

            // A different offer clears suppression and shows immediately.
            h.transfer.onRemoteOffers(listOf(nextOffer))
            assertEquals(listOf(nextOffer), h.transfer.incomingOffers)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun acceptIncomingExportFailureRollsBackToVerifiedKeepingFileIntact() {
        val h = Harness()
        try {
            val incoming = sampleOffer(name = "archive.zip", size = 1024L, sending = false)
            h.transfer.onRemoteOffers(listOf(incoming))
            h.io.exportToDownloadsImpl = { throw LinkFailure(LinkError.Full.code, "no space") }

            assertTrue(h.transfer.acceptIncoming(incoming))
            h.drainAll()

            val failed = h.transfer.state as TransferState.Failed
            assertFalse(failed.fromCheck)
            assertTrue(failed.retry is TransferState.Verified)
            assertEquals(incoming, failed.retry.file)
            assertEquals("Free space on the receiving device.", failed.message)
            assertTrue(h.transfer.observeNotice().value?.value is TransferNotice.Failed)
            assertEquals(1, h.io.transferCalls)
            assertEquals(1, h.io.exportToDownloadsCalls)

            // Retrying acceptIncoming() from Failed(Verified) skips download and retries export only.
            h.io.exportToDownloadsImpl = { AutoSaveResult.Saved(incoming.name) }
            assertTrue(h.transfer.acceptIncoming(incoming))
            h.main.drain()
            assertEquals(TransferState.Exporting(incoming), h.transfer.state)
            h.drainAll()

            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(1, h.io.transferCalls)
            assertEquals(2, h.io.exportToDownloadsCalls)
            assertEquals(
                TransferNotice.Exported(incoming.name, inDownloads = true),
                h.transfer.observeNotice().value?.value,
            )
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun acceptIncomingOnPreApi29LandsInVerifiedForManualSave() {
        val h = Harness()
        try {
            val incoming = sampleOffer(name = "legacy.pdf", size = 2048L, sending = false)
            h.io.exportToDownloadsImpl = { AutoSaveResult.ManualSaveRequired }
            h.transfer.onRemoteOffers(listOf(incoming))

            assertTrue(h.transfer.acceptIncoming(incoming))
            h.drainAll()

            assertTrue(h.transfer.state is TransferState.Verified)
            assertEquals(incoming, h.transfer.state.file)
            assertNull(h.transfer.observeNotice().value)
            assertTrue(h.io.notifications.isEmpty())
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun acceptIncomingOfferChangedDiscardsStalePartialAndRefreshesOffer() {
        val h = Harness()
        try {
            val stale = sampleOffer(name = "v1.bin", size = 100L, sending = false, hashChar = 'a')
            val fresh = sampleOffer(name = "v2.bin", size = 200L, sending = false, hashChar = 'b')
            val discarded = mutableListOf<FileOffer>()
            h.io.discardImpl = { discarded += it }
            h.io.transferImpl = { _, _ -> throw LinkFailure(LinkError.OfferChanged.code, "changed") }
            h.io.offeredRemote = fresh

            h.transfer.onRemoteOffers(listOf(stale))
            assertTrue(h.transfer.acceptIncoming(stale))
            h.drainAll()

            assertEquals(listOf(stale), discarded)
            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals("Offer changed.", h.transfer.state.message)
            assertEquals(listOf(fresh), h.transfer.incomingOffers)

            // If the offer disappeared altogether on OfferChanged, incomingOffers clears cleanly.
            h.io.offeredRemote = null
            assertTrue(h.transfer.acceptIncoming(fresh))
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals("Offer changed.", h.transfer.state.message)
            assertTrue(h.transfer.incomingOffers.isEmpty())
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun acceptIncomingReconcilesPreExistingOnDiskPending() {
        // 1. Pre-existing verified copy of the same offer skips download and exports directly.
        val hSame = Harness()
        try {
            val offer = sampleOffer(name = "same.bin", size = 256L, sending = false, hashChar = 'a')
            hSame.io.pendingOffer = offer
            hSame.io.readyOffer = offer
            hSame.io.exportToDownloadsImpl = { AutoSaveResult.Saved(offer.name) }

            hSame.transfer.onRemoteOffers(listOf(offer))
            assertTrue(hSame.transfer.acceptIncoming(offer))
            hSame.drainAll()

            assertEquals(0, hSame.io.transferCalls)
            assertEquals(1, hSame.io.exportToDownloadsCalls)
            assertTrue(hSame.transfer.state is TransferState.Idle)
            assertEquals(
                TransferNotice.Exported(offer.name, inDownloads = true),
                hSame.transfer.observeNotice().value?.value,
            )
        } finally {
            hSame.closeScope()
        }

        // 2. Unrelated unexported verified file is preserved instead of clobbered.
        val hVerified = Harness()
        try {
            val savedElsewhere = sampleOffer(name = "unexported.bin", size = 128L, sending = false, hashChar = 'b')
            val incoming = sampleOffer(name = "new.bin", size = 512L, sending = false, hashChar = 'c')
            hVerified.io.pendingOffer = savedElsewhere
            hVerified.io.readyOffer = savedElsewhere
            hVerified.io.exportToDownloadsImpl = { AutoSaveResult.Saved(incoming.name) }

            hVerified.transfer.onRemoteOffers(listOf(incoming))
            assertTrue(hVerified.transfer.acceptIncoming(incoming))
            hVerified.drainAll()

            assertEquals(0, hVerified.io.discardCalls)
            assertEquals(0, hVerified.io.transferCalls)
            assertEquals(0, hVerified.io.exportToDownloadsCalls)
            assertTrue(hVerified.transfer.state is TransferState.Verified)
            assertEquals(savedElsewhere, hVerified.transfer.state.file)
        } finally {
            hVerified.closeScope()
        }

        // 3. Stale incomplete partial for a different offer is discarded before downloading.
        val hPartial = Harness()
        try {
            val stalePartial = sampleOffer(name = "old.part", size = 64L, sending = false, hashChar = 'd')
            val incoming = sampleOffer(name = "fresh.bin", size = 512L, sending = false, hashChar = 'e')
            val discarded = mutableListOf<FileOffer>()
            hPartial.io.pendingOffer = stalePartial
            hPartial.io.readyOffer = null
            hPartial.io.discardImpl = {
                discarded += it
                hPartial.io.pendingOffer = null
            }
            hPartial.io.exportToDownloadsImpl = { AutoSaveResult.Saved(incoming.name) }

            hPartial.transfer.onRemoteOffers(listOf(incoming))
            assertTrue(hPartial.transfer.acceptIncoming(incoming))
            hPartial.drainAll()

            assertEquals(listOf(stalePartial), discarded)
            assertEquals(1, hPartial.io.transferCalls)
            assertEquals(1, hPartial.io.exportToDownloadsCalls)
            assertTrue(hPartial.transfer.state is TransferState.Idle)
        } finally {
            hPartial.closeScope()
        }
    }

    @Test
    fun onRemoteOffersUpdatesQueueOrthogonallyWithoutClobberingProtectedStates() {
        val h = Harness()
        try {
            val pushed = sampleOffer(name = "pushed.pdf", size = 300L, sending = false, hashChar = 'a')
            val outgoing = sampleOffer(name = "upload.bin", size = 400L, sending = true, hashChar = 'b')

            // While Checking runs and returns empty, a concurrent push survives via generation guard.
            h.io.offeredRemote = null
            assertTrue(h.transfer.checkOnOpen())
            h.main.drain()
            assertSame(TransferState.Checking, h.transfer.state)
            h.transfer.onRemoteOffers(listOf(pushed))
            assertEquals(listOf(pushed), h.transfer.incomingOffers)
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(listOf(pushed), h.transfer.incomingOffers)

            // onRemoteOffers(emptyList()) clears incomingOffers cleanly.
            h.transfer.onRemoteOffers(emptyList())
            assertTrue(h.transfer.incomingOffers.isEmpty())

            // Outgoing Offered is never clobbered by incoming offer or empty push.
            h.io.prepareImpl = { outgoing }
            assertTrue(h.transfer.refreshTarget(FakeTarget("src"), null))
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Offered)
            assertEquals(outgoing, h.transfer.state.file)

            h.transfer.onRemoteOffers(listOf(pushed))
            assertEquals(outgoing, h.transfer.state.file)
            assertEquals(listOf(pushed), h.transfer.incomingOffers)
            h.transfer.onRemoteOffers(emptyList())
            assertEquals(outgoing, h.transfer.state.file)
            assertTrue(h.transfer.incomingOffers.isEmpty())

            // Pushed while outgoing is copying -> never clobbers Copying/Paused and stays queued.
            val gate = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, _ -> gate.await() }
            h.transfer.transfer()
            h.main.drain()
            h.ioDispatcher.drain()
            assertTrue(h.transfer.state is TransferState.Copying)
            h.transfer.onRemoteOffers(listOf(pushed))
            assertTrue(h.transfer.state is TransferState.Copying)
            assertEquals(listOf(pushed), h.transfer.incomingOffers)

            h.transfer.pause()
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Paused)
            assertEquals(outgoing, h.transfer.state.file)
            assertEquals(listOf(pushed), h.transfer.incomingOffers)

            h.transfer.discard()
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(listOf(pushed), h.transfer.incomingOffers)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun acceptIncomingDoubleTapIsSerializedBySingleFlight() {
        val h = Harness()
        try {
            val incoming = sampleOffer(name = "doc.pdf", size = 512L, sending = false)
            val gate = CompletableDeferred<Unit>()
            h.io.transferImpl = { _, _ -> gate.await() }
            h.io.exportToDownloadsImpl = { AutoSaveResult.Saved(incoming.name) }

            h.transfer.onRemoteOffers(listOf(incoming))
            assertTrue(h.transfer.acceptIncoming(incoming))
            assertFalse(h.transfer.acceptIncoming(incoming))
            h.main.drain()
            h.ioDispatcher.drain()
            assertFalse(h.transfer.acceptIncoming(incoming))
            assertEquals(1, h.io.transferCalls)

            gate.complete(Unit)
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(1, h.io.transferCalls)
            assertEquals(1, h.io.exportToDownloadsCalls)
        } finally {
            h.closeScope()
        }
    }

    @Test
    fun manualSafExportCallsBestEffortNotifyDiscardAndSuppressesWhenOffline() {
        val h = Harness()
        try {
            val incoming = sampleOffer(name = "manual.bin", size = 128L, sending = false)
            h.io.pendingOffer = incoming
            h.io.readyOffer = incoming
            h.io.offeredRemote = incoming
            h.io.offline = true

            assertTrue(h.transfer.checkOnOpen())
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Verified)

            assertTrue(h.transfer.refreshTarget(null, FakeTarget("saf-dest")))
            h.drainAll()
            assertTrue(h.transfer.state is TransferState.Idle)
            assertEquals(listOf(incoming), h.io.notifications)
            assertEquals(
                TransferNotice.Exported(incoming.name, inDownloads = false),
                h.transfer.observeNotice().value?.value,
            )

            // Same offer stays suppressed while offline.
            h.transfer.onRemoteOffers(listOf(incoming))
            assertTrue(h.transfer.incomingOffers.isEmpty())
        } finally {
            h.closeScope()
        }
    }
}
