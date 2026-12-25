package dev.local.ghostterm.link

import android.app.Application
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkNative
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.ui.link.HostFilesDialog
import dev.local.ghostterm.ui.link.TransfersListDialog
import dev.local.ghostterm.ui.link.collectTransferReceipts
import dev.local.ghostterm.ui.link.conciseFileName
import dev.local.ghostterm.ui.link.toTransferNoticeCandidate
import dev.local.ghostterm.ui.link.transferLiveChip
import dev.local.ghostterm.ui.notices.NoticeHostBar
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class FilesTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private class FakeClock(var nowMs: Long = 100L) : () -> Long {
        override fun invoke(): Long = nowMs
        fun advance(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        private class Entry(val fireAtMs: Long, val task: () -> Unit, var cancelled: Boolean = false)
        private val entries = mutableListOf<Entry>()

        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable {
            val entry = Entry(clock.nowMs + delayMs, task)
            entries.add(entry)
            return AutoCloseable { entry.cancelled = true }
        }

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

    private fun pump(main: ManualDispatcher, io: ManualDispatcher) {
        while (!main.isEmpty || !io.isEmpty) {
            main.drain()
            io.drain()
        }
    }

    private class FakeTarget : TransferTarget

    private class FakeIo : HostTransferIo {
        var pendingOffer: FileOffer? = null
        var readyOffer: FileOffer? = null
        var offeredRemote: FileOffer? = null
        var checkCalls = 0
        var prepareImpl: suspend (TransferTarget) -> FileOffer = { error("unexpected prepare") }
        var transferImpl: suspend (FileOffer, (Long) -> Unit) -> Unit = { _, _ -> }
        var exportImpl: (TransferTarget) -> Unit = {}
        var exportToDownloadsImpl: (FileOffer) -> AutoSaveResult = { AutoSaveResult.ManualSaveRequired }
        var discardImpl: (FileOffer) -> Unit = {}

        override fun pending(): FileOffer? {
            checkCalls += 1
            return pendingOffer
        }
        override fun ready(offer: FileOffer): Boolean = readyOffer == offer
        override fun offered(): FileOffer? = offeredRemote
        override suspend fun prepare(source: TransferTarget): FileOffer = prepareImpl(source)
        override suspend fun transfer(offer: FileOffer, onProgress: (Long) -> Unit) = transferImpl(offer, onProgress)
        override fun export(destination: TransferTarget) = exportImpl(destination)
        override fun exportToDownloads(offer: FileOffer): AutoSaveResult = exportToDownloadsImpl(offer)
        override fun notifyDiscard(offer: FileOffer) = Unit
        override fun discard(offer: FileOffer) = discardImpl(offer)
    }

    private fun testOffer(name: String, sending: Boolean, size: Long = 100L, hashChar: Char = 'a') =
        FileOffer("""{"name":"$name","size":$size,"hash":"${hashChar.toString().repeat(64)}"}""", sending)

    @Test fun onlyOffersAndPausedCopiesCanTransfer() {
        val hash = "a".repeat(64)
        val incoming = FileOffer("""{"name":"sample","size":4,"hash":"$hash"}""", false)
        val outgoing = incoming.copy(sending = true)
        assertNull(TransferState.Idle().start())
        val offered = TransferState.Offered(outgoing)
        val copying = requireNotNull(offered.start())
        assertNull(copying.start())
        assertTrue(copying.interrupted(offered) is TransferState.Paused)
        assertSame(offered, TransferState.Checking.interrupted(offered))
        assertNull(TransferState.Verified(incoming).start())
        assertNull(TransferState.Failed("retry export", TransferState.Verified(incoming)).start())
        assertEquals(copying, TransferState.Paused(outgoing).start())
        assertTrue(runCatching { TransferState.Offered(incoming) }.isFailure)
        assertTrue(runCatching { TransferState.Verified(outgoing) }.isFailure)
    }

    @Test fun pairedResume() = runBlocking {
        val invite = InstrumentationRegistry.getArguments().getString("filesInvite")
        assumeTrue(invite != null)
        val parts = requireNotNull(invite).split(".")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, java.util.UUID.randomUUID().toString())
        val key = Vault(context).secret()
        val host = Host(LinkNative.invoke(key, parts[1], LinkOp.Host, "", -1, -1), "Test", parts[1])
        LinkAccess(key).use { access ->
            try {
                android.util.Log.i("FilesTest", "Device " + access.call("", LinkOp.Device, ""))
                assertEquals("paired", access.call(host.ticket, LinkOp.Pair, parts[2]))
                val files = LinkFiles(access, host, root)
                val offer = withTimeout(30000) {
                    var item = files.offered()
                    while (item == null) {
                        delay(250)
                        item = files.offered()
                    }
                    item
                }
                val dir = File(root, "transfers/${host.id}")
                val first = launch(Dispatchers.IO) {
                    val attempt = currentCoroutineContext()
                    files.transfer(offer) { if (it >= offer.size * 4 / 10) attempt.cancel() }
                }
                first.join()
                assertTrue(first.isCancelled)
                val resumed = LinkFiles(access, host, root)
                assertEquals(offer, resumed.pending())
                val offset = File(dir, "received.part").length()
                assertTrue(offset in 1 until offer.size)
                var start = -1L
                resumed.transfer(offer) { if (start < 0) start = it }
                assertEquals(offset, start)
                android.util.Log.i("FilesTest", "Resumed at $start of ${offer.size}")
                val received = File(dir, "received")
                assertEquals(offer.size, received.length())
                received.copyTo(File(dir, "source"))
                File(dir, "pending").delete()
                resumed.transfer(offer.copy(sending = true)) {}
                assertNull(resumed.pending())
                assertEquals(offer, resumed.offered())
                resumed.discard(offer)
                resumed.notifyDiscard(offer)
                assertNull(resumed.offered())
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test fun openFilesDialogPreservesRetryAndShowsPauseAndSaveAsActions() {
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = Host("host-b", "Buildbox", "ticket")
        val io = FakeIo()
        val transfer = HostTransfer(scope, io, ioDispatcher, clock, scheduler)
        val gate = CompletableDeferred<Unit>()
        var open by mutableStateOf(true)
        try {
            val offer = testOffer("report.pdf", sending = false, size = 50L)
            io.pendingOffer = offer
            io.readyOffer = offer

            ui.setContent {
                Text("Linked terminal active")
                if (open) {
                    HostFilesDialog(host = host, task = transfer, picker = null, onClose = { open = false })
                }
            }
            ui.waitForIdle()
            pump(main, ioDispatcher)
            ui.waitForIdle()

            // Single dialog instance mounted over linked surface without detaching it.
            ui.onAllNodesWithText("Files · Buildbox").assertCountEquals(1)
            ui.onNodeWithText("Save as…").assertIsDisplayed()
            ui.onNodeWithText("Linked terminal active").assertExists()

            // Transition to Copying and verify Pause action invokes pauseAttempt cleanly.
            io.readyOffer = null
            io.pendingOffer = null
            io.offeredRemote = offer
            io.transferImpl = { _, onProgress ->
                onProgress(20L)
                gate.await()
            }
            transfer.discard()
            pump(main, ioDispatcher)
            transfer.onRemoteOffers(listOf(offer))
            assertTrue(transfer.acceptIncoming(offer))
            pump(main, ioDispatcher)
            ui.waitForIdle()

            ui.onNodeWithText("Pause").assertIsDisplayed().performClick()
            pump(main, ioDispatcher)
            assertTrue(transfer.state is TransferState.Paused)

            // Failure state stays preserved across close + reopen (checkOnOpen does not overwrite).
            io.transferImpl = { _, _ -> throw IOException("network lost") }
            transfer.transfer()
            pump(main, ioDispatcher)
            assertTrue(transfer.state is TransferState.Failed)
            val checksBeforeReopen = io.checkCalls

            ui.runOnUiThread { open = false }
            ui.waitForIdle()
            ui.runOnUiThread { open = true }
            ui.waitForIdle()
            pump(main, ioDispatcher)
            assertEquals(checksBeforeReopen, io.checkCalls)
            assertTrue(transfer.state is TransferState.Failed)
        } finally {
            gate.complete(Unit)
            transfer.close()
            scope.cancel()
        }
    }

    @Test fun visibleToHiddenHandoffKeepsRemainingTimeWithoutDuplicateReceipt() {
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = Host("host-a", "Laptop", "ticket")
        val io = FakeIo()
        val transfer = HostTransfer(scope, io, ioDispatcher, clock, scheduler)
        var dialogOpen by mutableStateOf(true)
        try {
            val offer = testOffer("notes.txt", sending = true, size = 10L)
            io.prepareImpl = { offer }
            transfer.refreshTarget(FakeTarget(), null)
            pump(main, ioDispatcher)
            transfer.transfer()
            pump(main, ioDispatcher)
            val receiptId = requireNotNull(transfer.observeNotice().value).id

            ui.setContent {
                val receipt by transfer.observeNotice().collectAsStateWithLifecycle()
                if (dialogOpen) {
                    HostFilesDialog(host = host, task = transfer, picker = null, onClose = { dialogOpen = false })
                } else {
                    val current = receipt
                    if (current != null) {
                        NoticeHostBar(
                            liveChips = emptyList(),
                            receipts = listOf(toTransferNoticeCandidate(host, transfer, current, onOpenHost = null)),
                            eligible = true,
                        )
                    }
                }
            }
            ui.waitForIdle()
            ui.onAllNodesWithText("Sent notes.txt").assertCountEquals(1)

            // Present for 2.5s inside dialog, then hide.
            scheduler.advanceAndFire(2_500L)
            assertEquals(receiptId, transfer.observeNotice().value?.id)
            ui.runOnUiThread { dialogOpen = false }
            ui.waitForIdle()

            // Background bar resumes the exact same receipt with 3.5s remaining.
            ui.onAllNodesWithText("Sent notes.txt").assertCountEquals(1)
            assertEquals(receiptId, transfer.observeNotice().value?.id)

            scheduler.advanceAndFire(3_400L)
            assertEquals(receiptId, transfer.observeNotice().value?.id)
            scheduler.advanceAndFire(200L)
            ui.waitForIdle()
            assertNull(transfer.observeNotice().value)
            ui.onAllNodesWithText("Sent notes.txt").assertCountEquals(0)
        } finally {
            transfer.close()
            scope.cancel()
        }
    }

    @Test fun failureAfterOfferShowsInlineErrorWithoutStaleReceiptOrJump() {
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = Host("host-b", "Buildbox", "ticket")
        val io = FakeIo()
        val transfer = HostTransfer(scope, io, ioDispatcher, clock, scheduler)
        try {
            val offer = testOffer("quarterly-build-artifact-2026-12-20-final-report.pdf", sending = true, size = 1536L)
            io.prepareImpl = { offer }
            assertTrue(transfer.refreshTarget(FakeTarget(), null))
            pump(main, ioDispatcher)
            assertTrue(transfer.state is TransferState.Offered)
            assertEquals(TransferNotice.Offered(offer), transfer.observeNotice().value?.value)

            ui.setContent {
                HostFilesDialog(host = host, task = transfer, picker = null, onClose = {})
            }
            ui.waitForIdle()
            pump(main, ioDispatcher)
            ui.waitForIdle()

            val concise = conciseFileName(offer.name)
            ui.onNodeWithText("Send to the host inbox?").assertIsDisplayed()
            ui.onNodeWithText("$concise · 1.5 KiB").assertIsDisplayed()
            ui.onAllNodesWithText("files/<", substring = true).assertCountEquals(0)
            ui.onAllNodesWithText("bytes", substring = true).assertCountEquals(0)
            ui.onAllNodesWithText("Send $concise?", substring = true).assertCountEquals(0)

            // Failure replaces the old Send? receipt immediately instead of sitting behind it.
            io.transferImpl = { _, _ -> throw IOException("network lost") }
            transfer.transfer()
            pump(main, ioDispatcher)
            ui.waitForIdle()

            val failed = transfer.state as TransferState.Failed
            assertFalse(failed.fromCheck)
            ui.onNodeWithText(failed.message).assertIsDisplayed()
            ui.onNodeWithText("Retry").assertIsDisplayed()
            ui.onAllNodesWithText("Send $concise?", substring = true).assertCountEquals(0)
            ui.onAllNodesWithText("Send to the host inbox?").assertCountEquals(0)

            // Waiting past the receipt duration does not promote a delayed duplicate.
            scheduler.advanceAndFire(HostTransfer.NOTICE_DURATION_MS)
            ui.waitForIdle()
            ui.onNodeWithText(failed.message).assertIsDisplayed()
            ui.onAllNodesWithText(failed.message).assertCountEquals(1)

            // A repeated failure keeps one stable inline error and one Retry action.
            ui.onNodeWithText("Retry").performClick()
            pump(main, ioDispatcher)
            ui.waitForIdle()
            assertTrue(transfer.state is TransferState.Failed)
            ui.onAllNodesWithText(failed.message).assertCountEquals(1)
            ui.onNodeWithText("Retry").assertIsDisplayed()

            // Retrying succeeds and shows one concise Sent receipt.
            io.transferImpl = { _, _ -> }
            ui.onNodeWithText("Retry").performClick()
            pump(main, ioDispatcher)
            ui.waitForIdle()
            assertTrue(transfer.state is TransferState.Idle)
            ui.onAllNodesWithText("Sent $concise").assertCountEquals(1)
            ui.onAllNodesWithText("Saved in host inbox.").assertCountEquals(0)
        } finally {
            transfer.close()
            scope.cancel()
        }
    }

    @Test fun copyingDialogShowsConciseNameHumanProgressAndNoPlaceholderPath() {
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = Host("host-b", "Buildbox", "ticket")
        val io = FakeIo()
        val transfer = HostTransfer(scope, io, ioDispatcher, clock, scheduler)
        val gate = CompletableDeferred<Unit>()
        try {
            val offer = testOffer("quarterly-build-artifact-2026-12-20-final.tar.gz", sending = true, size = 2L * 1024L * 1024L)
            io.prepareImpl = { offer }
            transfer.refreshTarget(FakeTarget(), null)
            pump(main, ioDispatcher)
            ui.setContent {
                HostFilesDialog(host = host, task = transfer, picker = null, onClose = {})
            }
            ui.waitForIdle()
            pump(main, ioDispatcher)
            assertTrue(transfer.state is TransferState.Offered)

            io.transferImpl = { _, onProgress ->
                onProgress(1024L * 1024L)
                gate.await()
            }
            transfer.transfer()
            pump(main, ioDispatcher)
            ui.waitForIdle()

            val concise = conciseFileName(offer.name)
            assertTrue(transfer.state is TransferState.Copying)
            ui.onNodeWithText("Sending…").assertIsDisplayed()
            ui.onNodeWithText("$concise · 1.0 MiB of 2.0 MiB · 50%").assertIsDisplayed()
            ui.onAllNodesWithText("bytes", substring = true).assertCountEquals(0)
            ui.onAllNodesWithText("files/<", substring = true).assertCountEquals(0)
        } finally {
            gate.complete(Unit)
            transfer.close()
            scope.cancel()
        }
    }

    @Test fun multiHostTransfersListSwitchesToSingleHostDialog() {
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val hostA = Host("host-a", "Alpha", "t-a")
        val hostB = Host("host-b", "Beta", "t-b")
        val ioA = FakeIo().apply {
            pendingOffer = testOffer("a.bin", sending = false)
            readyOffer = pendingOffer
        }
        val ioB = FakeIo().apply {
            pendingOffer = testOffer("b.bin", sending = false)
            readyOffer = pendingOffer
        }
        val transferA = HostTransfer(scope, ioA, ioDispatcher, clock, scheduler)
        val transferB = HostTransfer(scope, ioB, ioDispatcher, clock, scheduler)
        var selectedHostId by mutableStateOf<String?>(null)
        try {
            transferA.checkOnOpen()
            transferB.checkOnOpen()
            pump(main, ioDispatcher)
            val entries = listOf(HostTransferEntry(hostA, transferA), HostTransferEntry(hostB, transferB))

            ui.setContent {
                if (selectedHostId == null) {
                    TransfersListDialog(
                        entries = entries,
                        receipts = emptyList(),
                        onOpenHost = { selectedHostId = it },
                        onClose = {},
                    )
                } else {
                    val chosen = entries.first { it.host.id == selectedHostId }
                    HostFilesDialog(
                        host = chosen.host,
                        task = chosen.transfer,
                        picker = null,
                        onClose = { selectedHostId = null },
                    )
                }
            }
            ui.waitForIdle()
            ui.onNodeWithText("Alpha").assertIsDisplayed()
            ui.onNodeWithText("Beta").assertIsDisplayed()
            ui.onAllNodesWithText("Open")[1].performClick()
            ui.waitForIdle()
            ui.onNodeWithText("Files · Beta").assertIsDisplayed()
            ui.onNodeWithText("Save as…").assertIsDisplayed()
        } finally {
            transferA.close()
            transferB.close()
            scope.cancel()
        }
    }

    @Test fun fullPageInboxSupportsMultiSelectBatchAcceptSavedListAndDeclineAll() {
        val main = ManualDispatcher()
        val ioDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val host = Host("host-inbox", "Mac", "ticket")
        val io = FakeIo().apply {
            exportToDownloadsImpl = { AutoSaveResult.Saved(it.name) }
        }
        val transfer = HostTransfer(scope, io, ioDispatcher, clock, scheduler)
        try {
            val a = testOffer("build.apk", sending = false, size = 2048L, hashChar = 'a')
            val b = testOffer("crash.log", sending = false, size = 1024L, hashChar = 'b')
            val c = testOffer("notes.pdf", sending = false, size = 1024L, hashChar = 'c')
            transfer.onRemoteOffers(listOf(a, b, c))

            ui.setContent {
                HostFilesDialog(host = host, task = transfer, picker = null, onClose = {})
            }
            ui.waitForIdle()
            pump(main, ioDispatcher)
            ui.waitForIdle()

            ui.onNodeWithText("Incoming (3) · 4.0 KiB").assertIsDisplayed()
            ui.onNodeWithText("Accept all (3) · 4.0 KiB").assertIsDisplayed()

            // Select build.apk and accept only the selected item.
            ui.onNodeWithText("build.apk").performClick()
            ui.waitForIdle()
            ui.onNodeWithText("Accept selected (1) · 2.0 KiB").assertIsDisplayed().performClick()
            pump(main, ioDispatcher)
            ui.waitForIdle()

            ui.onNodeWithText("Saved (1) · Downloads/$DOWNLOADS_SUBDIR").assertIsDisplayed()
            ui.onNodeWithText("Incoming (2) · 2.0 KiB").assertIsDisplayed()

            // Decline remaining two via inline confirmation.
            ui.onNodeWithText("Decline all").performClick()
            ui.waitForIdle()
            ui.onNodeWithText("Decline all 2 files?").assertIsDisplayed()
            ui.onNodeWithText("Confirm").performClick()
            pump(main, ioDispatcher)
            ui.waitForIdle()

            assertTrue(transfer.incomingOffers.isEmpty())
            assertEquals(1, transfer.savedFiles.size)
        } finally {
            transfer.close()
            scope.cancel()
        }
    }

    @Test fun pairedWatchAndOneTapAcceptToDownloads() {
        val invite = InstrumentationRegistry.getArguments().getString("watchInvite")
        assumeTrue(invite != null)
        val expectedName = InstrumentationRegistry.getArguments().getString("watchFileName") ?: "pushed-note.txt"
        val expectedContent = InstrumentationRegistry.getArguments().getString("watchContent") ?: "hello-from-ghost-push"
        val parts = requireNotNull(invite).split(".")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as Application
        val key = Vault(context).secret()
        val host = Host(LinkNative.invoke(key, parts[1], LinkOp.Host, "", -1, -1), "TestHost", parts[1])
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val hub = TransferHub(scope, app)
        var savedUri: android.net.Uri? = null
        LinkAccess(key).use { access ->
            try {
                android.util.Log.i("FilesTest", "WatchDevice " + access.call("", LinkOp.Device, ""))
                assertEquals("paired", access.call(host.ticket, LinkOp.Pair, parts[2]))
                ui.runOnUiThread {
                    hub.onUnlock(access)
                    hub.setHosts(listOf(host))
                    hub.setVisible(true)
                }
                ui.setContent {
                    val entries by hub.snapshot.collectAsStateWithLifecycle()
                    val receipts = collectTransferReceipts(entries)
                    val candidates = receipts.map { (entry, receipt) ->
                        toTransferNoticeCandidate(entry.host, entry.transfer, receipt, onOpenHost = null)
                    }
                    NoticeHostBar(
                        liveChips = emptyList(),
                        liveChipsProvider = { entries.mapNotNull { transferLiveChip(it, onOpenHost = null) } },
                        receipts = candidates,
                        eligible = true,
                    )
                }
                ui.waitForIdle()
                android.util.Log.i("FilesTest", "WatchReady")

                ui.waitUntil(timeoutMillis = 30_000L) {
                    ui.onAllNodesWithText("Accept").fetchSemanticsNodes().isNotEmpty()
                }
                ui.onNodeWithText("Incoming $expectedName").assertIsDisplayed()
                ui.onNodeWithText("Accept").assertIsDisplayed().performClick()

                ui.waitUntil(timeoutMillis = 30_000L) {
                    ui.onAllNodesWithText("Downloads/Ghost Terminal · TestHost").fetchSemanticsNodes().isNotEmpty()
                }
                ui.onNodeWithText("Downloads/Ghost Terminal · TestHost").assertIsDisplayed()

                val projection = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.RELATIVE_PATH,
                )
                val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
                val stem = expectedName.substringBeforeLast('.')
                val args = arrayOf("%${Environment.DIRECTORY_DOWNLOADS}/Ghost Terminal%", "$stem%")
                val sort = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                val foundBytes = context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    sort,
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) null else {
                        val id = cursor.getLong(0)
                        val uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        savedUri = uri
                        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }
                }
                assertNotNull("Expected file in Downloads/Ghost Terminal", foundBytes)
                assertEquals(expectedContent, String(requireNotNull(foundBytes)))

                val remaining = runBlocking(Dispatchers.IO) { LinkFiles(access, host, File(app.noBackupFilesDir, "ghost-link")).offered() }
                assertNull("Host offer should be cleared after one-tap accept", remaining)
            } finally {
                savedUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                ui.runOnUiThread { hub.onLock() }
                scope.cancel()
            }
        }
    }
}
