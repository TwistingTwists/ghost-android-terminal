package dev.local.ghostterm.link

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.ui.link.activeTransferHostIds
import dev.local.ghostterm.ui.link.toTransferNoticeCandidate
import dev.local.ghostterm.ui.link.transferLiveChip
import dev.local.ghostterm.ui.notices.NoticeTone
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilePickerTest {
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

    private fun pump(main: ManualDispatcher, io: ManualDispatcher) {
        while (!main.isEmpty || !io.isEmpty) {
            main.drain()
            io.drain()
        }
    }

    private class FakeClock(var nowMs: Long = 1_000L) : () -> Long {
        override fun invoke(): Long = nowMs
    }

    private class FakeScheduler : NoticeScheduler {
        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable = AutoCloseable {}
    }

    private class FakeTarget : TransferTarget

    private class FakeIo : HostTransferIo {
        var pendingOffer: FileOffer? = null
        var readyOffer: FileOffer? = null
        var offeredRemote: FileOffer? = null
        var prepareImpl: suspend (TransferTarget) -> FileOffer = { error("unused") }
        var transferImpl: suspend (FileOffer, (Long) -> Unit) -> Unit = { _, _ -> }
        var exportToDownloadsImpl: (FileOffer) -> AutoSaveResult = { AutoSaveResult.ManualSaveRequired }
        override fun pending(): FileOffer? = pendingOffer
        override fun ready(offer: FileOffer): Boolean = readyOffer == offer
        override fun offered(): FileOffer? = offeredRemote
        override suspend fun prepare(source: TransferTarget): FileOffer = prepareImpl(source)
        override suspend fun transfer(offer: FileOffer, onProgress: (Long) -> Unit) = transferImpl(offer, onProgress)
        override fun export(destination: TransferTarget) = Unit
        override fun exportToDownloads(offer: FileOffer): AutoSaveResult = exportToDownloadsImpl(offer)
        override fun notifyDiscard(offer: FileOffer) = Unit
        override fun discard(offer: FileOffer) = Unit
    }

    @Test
    fun enforcesSingleOutstandingRequestPerLauncher() {
        val controller = FilePickerController<String>()
        controller.onUnlock()

        assertTrue(controller.beginPick("host-a", FilePickOp.OPEN_SOURCE))
        assertTrue(controller.pickerActive)
        val firstToken = controller.accessToken

        assertFalse(controller.beginPick("host-b", FilePickOp.OPEN_SOURCE))
        assertFalse(controller.beginPick("host-a", FilePickOp.SAVE_DESTINATION))
        assertEquals(PickerState.Picking(firstToken, "host-a", FilePickOp.OPEN_SOURCE), controller.state)
    }

    @Test
    fun survivesRotationBeforeHostsLoadThenPrunesMissingHost() {
        val controller = FilePickerController<String>()
        controller.onUnlock()
        assertTrue(controller.openFiles("host-a", hostsLoaded = false, knownHostIds = emptySet()))
        assertTrue(controller.beginPick("host-a", FilePickOp.OPEN_SOURCE))
        assertTrue(controller.deliver("content://doc/1"))
        assertFalse(controller.pickerActive)

        // Activity recreated: vault.hosts() has not completed yet.
        controller.pruneMissingHosts(hostsLoaded = false, knownHostIds = emptySet())
        assertEquals("host-a", controller.selectedFilesHostId)
        assertTrue(controller.state is PickerState.Ready)

        // Vault finishes loading and still includes host-a.
        controller.pruneMissingHosts(hostsLoaded = true, knownHostIds = setOf("host-a", "host-b"))
        assertEquals("host-a", controller.selectedFilesHostId)
        assertEquals("content://doc/1", controller.consume("host-a", FilePickOp.OPEN_SOURCE))
        assertNull(controller.consume("host-a", FilePickOp.OPEN_SOURCE))
        assertEquals(PickerState.Idle, controller.state)

        // Re-pick, then vault loads without host-a.
        assertTrue(controller.beginPick("host-a", FilePickOp.SAVE_DESTINATION))
        assertTrue(controller.deliver("content://doc/2"))
        controller.pruneMissingHosts(hostsLoaded = true, knownHostIds = setOf("host-b"))
        assertNull(controller.selectedFilesHostId)
        assertEquals(PickerState.Idle, controller.state)
    }

    @Test
    fun userCancelClearsPickerActiveAndReturnsIdle() {
        val controller = FilePickerController<String>()
        controller.onUnlock()
        assertTrue(controller.beginPick("host-a", FilePickOp.OPEN_SOURCE))
        assertTrue(controller.pickerActive)

        assertFalse(controller.deliver(null))
        assertFalse(controller.pickerActive)
        assertEquals(PickerState.Idle, controller.state)
    }

    @Test
    fun forgetAndReaddSameHostIdRejectsStalePickerResult() {
        val controller = FilePickerController<String>()
        controller.onUnlock()
        assertTrue(controller.openFiles("host-same", hostsLoaded = true, knownHostIds = setOf("host-same")))
        assertTrue(controller.beginPick("host-same", FilePickOp.OPEN_SOURCE))

        // User forgets host-same and immediately re-adds a host with the same ID.
        controller.onHostForgotten("host-same")
        assertNull(controller.selectedFilesHostId)
        assertFalse(controller.pickerActive)
        assertEquals(PickerState.Idle, controller.state)

        // Late URI arrives from the forgotten host's picker launch.
        assertFalse(controller.deliver("content://stale"))
        assertEquals(PickerState.Idle, controller.state)
        assertNull(controller.consume("host-same", FilePickOp.OPEN_SOURCE))

        // Fresh pick on the re-added host succeeds cleanly.
        assertTrue(controller.openFiles("host-same", hostsLoaded = true, knownHostIds = setOf("host-same")))
        assertTrue(controller.beginPick("host-same", FilePickOp.OPEN_SOURCE))
        assertTrue(controller.deliver("content://fresh"))
        assertEquals("content://fresh", controller.consume("host-same", FilePickOp.OPEN_SOURCE))
    }

    @Test
    fun lockDuringPickerInvalidatesRequestAndUnlockCannotResurrectIt() {
        val controller = FilePickerController<String>()
        controller.onUnlock()
        val initialToken = controller.accessToken
        assertTrue(controller.openFiles("host-a"))
        assertTrue(controller.beginPick("host-a", FilePickOp.OPEN_SOURCE))
        assertTrue(controller.pickerActive)

        // Biometric background locks while system picker is open.
        controller.onLock()
        assertFalse(controller.pickerActive)
        assertNull(controller.selectedFilesHostId)
        assertEquals(PickerState.Idle, controller.state)
        assertTrue(controller.accessToken > initialToken)

        // Late delivery while locked is discarded.
        assertFalse(controller.deliver("content://biometric-stale"))
        assertEquals(PickerState.Idle, controller.state)

        // Unlock increments token again and cannot resurrect the old request.
        controller.onUnlock()
        assertFalse(controller.deliver("content://biometric-stale-after-unlock"))
        assertNull(controller.consume("host-a", FilePickOp.OPEN_SOURCE))
        assertEquals(PickerState.Idle, controller.state)
    }

    @Test
    fun lateUriAfterAnotherHostOpensNeverAppliesToNewHost() {
        val controller = FilePickerController<String>()
        controller.onUnlock()
        assertTrue(controller.openFiles("host-a"))
        assertTrue(controller.beginPick("host-a", FilePickOp.OPEN_SOURCE))
        assertTrue(controller.deliver("content://from-a"))

        // User closes host-a and opens host-b without consuming host-a's ready result.
        controller.closeFiles()
        assertTrue(controller.openFiles("host-b"))

        // Consuming for host-b must reject and discard host-a's URI.
        assertNull(controller.consume("host-b", FilePickOp.OPEN_SOURCE))
        assertEquals(PickerState.Idle, controller.state)

        // Reusing launcher for host-b discards any stale Ready URI first.
        assertTrue(controller.beginPick("host-a", FilePickOp.OPEN_SOURCE))
        assertTrue(controller.deliver("content://from-a-2"))
        assertTrue(controller.consume("host-a", FilePickOp.SAVE_DESTINATION) == null)
        assertEquals(PickerState.Idle, controller.state)
        assertTrue(controller.beginPick("host-b", FilePickOp.OPEN_SOURCE))
        assertTrue(controller.deliver("content://from-b"))
        assertEquals("content://from-b", controller.consume("host-b", FilePickOp.OPEN_SOURCE))
    }

    @Test
    fun openFilesValidatesAccessAndHostMembership() {
        val controller = FilePickerController<String>()
        assertFalse(controller.openFiles("host-a", hostsLoaded = false, knownHostIds = emptySet()))
        assertFalse(controller.openFilesList())

        controller.onUnlock()
        assertFalse(controller.openFiles("", hostsLoaded = false, knownHostIds = emptySet()))
        assertFalse(controller.openFiles("missing", hostsLoaded = true, knownHostIds = setOf("host-a")))
        assertTrue(controller.openFiles("host-a", hostsLoaded = true, knownHostIds = setOf("host-a")))
        assertEquals(FilesDialog.Host("host-a"), controller.dialog)
        assertEquals("host-a", controller.selectedFilesHostId)
        assertFalse(controller.filesListOpen)

        // Stale closeFilesList() must not dismiss an open host dialog.
        controller.closeFilesList()
        assertEquals(FilesDialog.Host("host-a"), controller.dialog)

        assertTrue(controller.openFilesList())
        assertEquals(FilesDialog.AllTransfers, controller.dialog)
        assertTrue(controller.filesListOpen)
        assertNull(controller.selectedFilesHostId)

        // Stale closeFiles() must not dismiss the all-transfers dialog.
        controller.closeFiles()
        assertEquals(FilesDialog.AllTransfers, controller.dialog)

        controller.closeFilesList()
        assertEquals(FilesDialog.Closed, controller.dialog)
    }

    @Test
    fun transferLiveChipUsesIndeterminateFallbackAndHidesCheckErrors() {
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val io = FakeIo()
        val transfer = HostTransfer(scope, io, ioDispatcher, FakeClock(), FakeScheduler())
        val host = Host("h1", "Mac", "ticket")
        val entry = HostTransferEntry(host, transfer)
        val gate = CompletableDeferred<Unit>()
        try {
            val zeroFile = FileOffer("""{"name":"empty.bin","size":0,"hash":"${"a".repeat(64)}"}""", true)
            io.prepareImpl = { zeroFile }
            io.transferImpl = { _, onProgress ->
                onProgress(0L)
                gate.await()
            }

            assertTrue(transfer.refreshTarget(FakeTarget(), null))
            pump(main, ioDispatcher)
            assertTrue(transfer.state is TransferState.Offered)

            transfer.transfer()
            pump(main, ioDispatcher)
            val copying = transfer.state as TransferState.Copying
            val chip = requireNotNull(transferLiveChip(entry, onOpenHost = {}))
            assertTrue(chip.isTransfer)
            assertNull(chip.progress)
            assertEquals("Pause", chip.action?.label)
            assertEquals(NoticeTone.Progress, chip.tone)

            // Pause chip action cancels only the matching attempt.
            assertEquals(copying.attemptId, (transfer.state as TransferState.Copying).attemptId)
            chip.action?.onClick?.invoke()
            pump(main, ioDispatcher)
            assertTrue(transfer.state is TransferState.Paused)

            // Verify forgotten host suppresses chip and active IDs.
            assertTrue(activeTransferHostIds(listOf(entry), emptyList(), isHostActive = { it != "h1" }).isEmpty())
            assertNull(transferLiveChip(entry, onOpenHost = {}, isHostActive = { false }))
        } finally {
            gate.complete(Unit)
            transfer.close()
            scope.cancel()
        }
    }

    @Test
    fun incomingOfferLiveChipExposesAcceptDeclineAndDownloadsReceiptDetail() {
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val io = FakeIo()
        val transfer = HostTransfer(scope, io, ioDispatcher, FakeClock(), FakeScheduler())
        val host = Host("h1", "Mac", "ticket")
        val entry = HostTransferEntry(host, transfer)
        try {
            val incoming = FileOffer("""{"name":"report.pdf","size":1536,"hash":"${"a".repeat(64)}"}""", sending = false)
            io.exportToDownloadsImpl = { AutoSaveResult.Saved("report (1).pdf") }
            transfer.onRemoteOffers(listOf(incoming))

            val chip = requireNotNull(transferLiveChip(entry, onOpenHost = {}))
            assertEquals("Incoming report.pdf", chip.text)
            assertEquals("1.5 KiB · Mac", chip.detail)
            assertEquals("Accept", chip.action?.label)
            assertEquals("Decline file", chip.dismissDescription)
            assertNotNull(chip.dismiss)

            // Tapping Accept downloads and exports to Downloads with formatted receipt detail.
            chip.action?.onClick?.invoke()
            pump(main, ioDispatcher)
            assertTrue(transfer.state is TransferState.Idle)
            val receipt = requireNotNull(transfer.observeNotice().value)
            val candidate = toTransferNoticeCandidate(host, transfer, receipt, onOpenHost = null)
            assertEquals("Saved report (1).pdf", candidate.text)
            assertEquals("Downloads/Ghost Terminal · Mac", candidate.detail)

            // Tapping Decline on a second offer clears incoming queue and keeps Idle.
            val second = FileOffer("""{"name":"skip.txt","size":64,"hash":"${"b".repeat(64)}"}""", sending = false)
            transfer.onRemoteOffers(listOf(second))
            val secondChip = requireNotNull(transferLiveChip(entry, onOpenHost = {}))
            secondChip.dismiss?.invoke()
            pump(main, ioDispatcher)
            assertTrue(transfer.state is TransferState.Idle)
            assertTrue(transfer.incomingOffers.isEmpty())
        } finally {
            transfer.close()
            scope.cancel()
        }
    }
}
