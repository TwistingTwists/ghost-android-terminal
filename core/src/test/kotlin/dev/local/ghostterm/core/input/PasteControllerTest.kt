package dev.local.ghostterm.core.input

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.core.PasteTarget
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PasteControllerTest {
    private val path = ImagePath("/mnt/pasted-images/file.png")
    private val saved = ImageStore { _, _ -> path }
    private fun image(release: () -> Unit = {}) = PasteContent.Image {
        ImageSource({ OpenImage(byteArrayOf(42).inputStream(), "png") }, release)
    }

    private class FakeClock(var nowMs: Long = 100L) {
        operator fun invoke(): Long = nowMs
        fun advance(deltaMs: Long) { nowMs += deltaMs }
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        class Scheduled(val fireAtMs: Long, val task: () -> Unit) : AutoCloseable {
            var cancelled = false
            var fired = false
            override fun close() { cancelled = true }
        }

        val tasks = mutableListOf<Scheduled>()

        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable =
            Scheduled(clock.nowMs + delayMs, task).also { tasks.add(it) }

        fun advanceTo(targetMs: Long) {
            clock.nowMs = targetMs
            val due = tasks.filter { !it.cancelled && !it.fired && it.fireAtMs <= targetMs }
            due.forEach {
                it.fired = true
                it.task()
            }
        }

        fun advanceBy(deltaMs: Long) = advanceTo(clock.nowMs + deltaMs)
    }

    @Test fun declaredTextOnlyRejectsImagesBeforeAcquiringEvenWithAStore() = runBlocking {
        val sent = mutableListOf<String>()
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextOnly, saved) {
            PasteTarget { sent.add(it) }
        }.use { controller ->
            assertFalse(controller.paste { PasteContent.Image { throw AssertionError("unexpected grant") } })
            assertTrue(controller.observe().value.notice?.result is PasteState.Failed)
            assertTrue(controller.paste { PasteContent.Text("hello") })
            assertEquals(listOf("hello"), sent)
            assertEquals(PasteState.Failed("This session supports text paste only."), controller.observe().value.notice?.result)
        }
    }

    @Test fun sourceAndStorageFailuresAreVisibleAndNeverWrite() = runBlocking {
        var released = 0
        val store = ImageStore { _, _ -> throw IOException("disk full") }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { throw AssertionError("unexpected input") }
        }.use { controller ->
            assertFalse(controller.paste { error("empty clipboard") })
            assertEquals(PasteState.Failed("empty clipboard"), controller.observe().value.notice?.result)
            controller.dismiss(checkNotNull(controller.observe().value.notice))
            assertFalse(controller.paste { PasteContent.Image { throw SecurityException("permission denied") } })
            assertEquals(PasteState.Failed("permission denied"), controller.observe().value.notice?.result)
            controller.dismiss(checkNotNull(controller.observe().value.notice))
            controller.paste { image { released++ } }
            assertEquals(1, released)
            assertEquals(PasteState.Failed("disk full"), controller.observe().value.notice?.result)
        }
    }

    @Test fun aCompletedCopyDoesNotProveThePathWasSent() = runBlocking {
        var writes = 0
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, saved) {
            PasteTarget {
                if (++writes == 1) false else throw IOException("partial write")
            }
        }.use { controller ->
            controller.paste { image() }
            assertEquals(PasteState.SavedOnly, controller.observe().value.notice?.result)
            controller.dismiss(checkNotNull(controller.observe().value.notice))
            controller.paste { image() }
            assertEquals(PasteState.PathUnconfirmed, controller.observe().value.notice?.result)
            assertEquals(2, writes)
        }
    }

    @Test fun uploadRequiresReceiptAndNeverSubmitsOnFailure() = runBlocking {
        var writes = 0
        var reject = false
        lateinit var controller: PasteController
        val store = ImageStore { _, progress ->
            progress.uploading(2048)
            assertEquals(PasteState.Uploading(2048), controller.observe().value.active)
            progress.waitingForHost()
            assertEquals(PasteState.WaitingForHost, controller.observe().value.active)
            if (reject) throw ImageRejected("Image folder full")
            throw IOException("lost receipt")
        }
        controller = PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { writes++; true }
        }
        controller.use {
            it.paste { image() }
            assertEquals(PasteState.UploadUnconfirmed, it.observe().value.notice?.result)
            it.dismiss(checkNotNull(it.observe().value.notice))
            reject = true
            it.paste { image() }
            assertEquals(PasteState.Failed("Image folder full"), it.observe().value.notice?.result)
            assertEquals(0, writes)
        }
    }

    @Test fun showsMeasuredBytesUntilCommitAndPreservesOrder() = runBlocking {
        val commit = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        lateinit var controller: PasteController
        val store = ImageStore { _, progress ->
            assertEquals(PasteState.Preparing, controller.observe().value.active)
            progress(32768)
            commit.await()
            path
        }
        controller = PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget {
                if (it == path.value) assertEquals(PasteState.Submitting, controller.observe().value.active)
                sent.add(it)
            }
        }
        controller.use {
            it.paste { image() }
            it.paste { PasteContent.Text(" next") }
            assertEquals(PasteState.Copying(32768), it.observe().value.active)
            assertTrue(sent.isEmpty())
            commit.complete(Unit)
            withTimeout(2000) { while (sent.size < 2) yield() }
            assertEquals(listOf(path.value, " next"), sent)
            assertEquals(PasteState.PathSent, it.observe().value.notice?.result)
            it.dismiss(checkNotNull(it.observe().value.notice))
            assertEquals(PasteStatus(), it.observe().value)
        }
    }

    @Test fun detachingFinishesTheCopyButNeverReplaysInputIntoAnotherView() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        var released = false
        val store = ImageStore { _, _ -> finish.await(); path }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { sent.add(it) }
        }.use { paste ->
            paste.paste { image { released = true } }
            paste.defer { sent.add("stale edit") }
            paste.detach()
            finish.complete(Unit)
            withTimeout(2000) { while (paste.pending()) yield() }
            assertTrue(released)
            assertTrue(sent.isEmpty())
            assertEquals(PasteState.SavedOnly, paste.observe().value.notice?.result)
            paste.paste { PasteContent.Text("fresh") }
            assertEquals(listOf("fresh"), sent)
        }
    }

    @Test fun disposingReleasesActiveAndWaitingGrantsAndCannotReplay() = runBlocking {
        var released = 0
        val store = ImageStore { _, _ -> awaitCancellation() }
        val controller = PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { throw AssertionError("unexpected input") }
        }
        repeat(2) { controller.paste { image { released++ } } }
        controller.close()
        withTimeout(2000) { while (released < 2) yield() }
        assertNull(controller.observe().value.active)
        assertNull(controller.observe().value.notice)
        assertNull(controller.observeReceipt().value)
        assertFalse(controller.paste { image() })
        assertEquals(2, released)
    }

    @Test fun refusesUnsafePaths() {
        listOf("relative", "/bad\ncommand", "/bad;command", "/bad path").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { ImagePath(value) }
        }
    }

    @Test fun interruptionDiscardsBufferedEditsButKeepsTheSessionUsable() = runBlocking {
        val sent = mutableListOf<String>()
        val store = ImageStore { _, _ -> awaitCancellation() }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { sent.add(it) }
        }.use { controller ->
            controller.paste { image() }
            controller.defer { sent.add("stale") }
            controller.interrupt()
            withTimeout(2000) { while (controller.pending()) yield() }
            assertEquals(PasteState.Cancelled, controller.observe().value.notice?.result)
            controller.paste { PasteContent.Text("fresh") }
            assertEquals(listOf("fresh"), sent)
        }
    }

    @Test fun enterBlockedDuringUploadKeepsProgressAndCoalescesDuplicates() = runBlocking {
        val finishUpload = CompletableDeferred<Unit>()
        lateinit var controller: PasteController
        val store = ImageStore { _, progress ->
            progress.uploading(4096)
            finishUpload.await()
            path
        }
        controller = PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { true }
        }
        controller.use {
            assertTrue(it.paste { image() })
            assertEquals(PasteState.Uploading(4096), it.observe().value.active)

            assertFalse(it.paste { PasteContent.Text("line1\nline2") })
            val firstNotice = checkNotNull(it.observe().value.notice)
            assertEquals(PasteState.EnterBlocked, firstNotice.result)
            assertEquals(PasteState.Uploading(4096), it.observe().value.active)

            // Second EnterBlocked while first is head coalesces onto the same NoticeId.
            it.blockedEnter()
            assertEquals(firstNotice.id, it.observe().value.notice?.id)
            assertEquals(firstNotice.id, it.observeReceipt().value?.id)

            finishUpload.complete(Unit)
            withTimeout(2000) { while (it.pending()) yield() }
            assertNull(it.observe().value.active)
            // Head remains EnterBlocked; PathSent waits behind it.
            assertEquals(firstNotice.id, it.observe().value.notice?.id)

            it.dismiss(firstNotice.id)
            val sent = checkNotNull(it.observe().value.notice)
            assertEquals(PasteState.PathSent, sent.result)
            assertEquals(PATH_SENT_NOTICE_DURATION_MS, sent.receipt.remainingMs)
            assertFalse(sent.receipt.presenting)

            // Adjacent EnterBlocked behind PathSent coalesces only with itself, not across PathSent.
            it.blockedEnter()
            it.blockedEnter()
            it.dismiss(sent.id)
            val blocked = checkNotNull(it.observe().value.notice)
            assertEquals(PasteState.EnterBlocked, blocked.result)
            it.dismiss(blocked.id)
            assertNull(it.observe().value.notice)
        }
    }

    @Test fun stagedFileSurvivesUploadOnlyAndDeletesOnlyOnMatchingPathSent() = runBlocking {
        var deleted = 0
        var mode = "upload-fail"
        val store = ImageStore { _, progress ->
            progress.uploading(1024)
            progress.waitingForHost()
            when (mode) {
                "upload-fail" -> throw IOException("connection dropped")
                "reject" -> throw ImageRejected("quota exceeded")
                else -> path
            }
        }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget {
                when (mode) {
                    "saved-only" -> false
                    "path-fail" -> throw IOException("write failed")
                    "send-ok" -> true
                    else -> throw AssertionError("unexpected submit in mode=$mode")
                }
            }
        }.use { controller ->
            val modes = listOf("upload-fail" to PasteState.UploadUnconfirmed,
                "reject" to PasteState.Failed("quota exceeded"),
                "saved-only" to PasteState.SavedOnly,
                "path-fail" to PasteState.PathUnconfirmed)
            modes.forEach { (current, expected) ->
                mode = current
                controller.pasteWithReceipt({ deleted++ }) { image() }
                assertEquals("mode=$current", 0, deleted)
                val notice = checkNotNull(controller.observe().value.notice)
                assertEquals("mode=$current", expected, notice.result)
                controller.dismiss(notice.id)
            }

            mode = "send-ok"
            controller.pasteWithReceipt({ deleted++ }) { image() }
            assertEquals(1, deleted)
            assertEquals(PasteState.PathSent, controller.observe().value.notice?.result)
        }
    }

    @Test fun detachBeforeSubmissionPreservesStagedFileAndEmitsSavedOnly() = runBlocking {
        var deleted = 0
        var submitted = false
        val readyToFinish = CompletableDeferred<Unit>()
        val store = ImageStore { _, _ -> readyToFinish.await(); path }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { submitted = true; true }
        }.use { controller ->
            controller.pasteWithReceipt({ deleted++ }) { image() }
            controller.detach()
            readyToFinish.complete(Unit)
            withTimeout(2000) { while (controller.pending()) yield() }
            assertFalse(submitted)
            assertEquals(0, deleted)
            assertEquals(PasteState.SavedOnly, controller.observe().value.notice?.result)
        }
    }

    @Test fun bindingReplacementIsolatesOldCompletionFromNewVisibleReceipt() = runBlocking {
        val oldFinish = CompletableDeferred<Unit>()
        var oldDeleted = 0
        var newDeleted = 0
        val oldStore = ImageStore { _, progress ->
            progress.uploading(512)
            oldFinish.await()
            path
        }
        val oldController = PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, oldStore) {
            PasteTarget { true }
        }
        val newController = PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, saved) {
            PasteTarget { true }
        }
        newController.use {
            oldController.pasteWithReceipt({ oldDeleted++ }) { image() }
            // Mirror SessionWork.resetInput(): detach + close old before presenting new binding.
            oldController.detach()
            oldController.close()
            oldFinish.complete(Unit)
            withTimeout(2000) { while (oldController.pending()) yield() }
            assertEquals(0, oldDeleted)
            assertNull(oldController.observe().value.active)
            assertNull(oldController.observe().value.notice)

            newController.pasteWithReceipt({ newDeleted++ }) { image() }
            assertEquals(1, newDeleted)
            val newNotice = checkNotNull(newController.observe().value.notice)
            assertEquals(PasteState.PathSent, newNotice.result)
            assertEquals(newNotice.receipt, newController.observeReceipt().value)
        }
    }

    @Test fun presentationTimingPauseResumeDismissAndOverflowUseInjectedClock() = runBlocking {
        val clock = FakeClock(1_000L)
        val scheduler = FakeScheduler(clock)
        var submitOk = true
        PasteController(
            parent = this,
            io = Dispatchers.Unconfined,
            capabilities = PasteCapabilities.TextAndImages,
            images = saved,
            clock = clock::invoke,
            scheduler = scheduler,
            maxWaiting = 2,
        ) { PasteTarget { submitOk } }.use { controller ->
            // Head: PathSent (1_400 ms)
            controller.paste { image() }
            val head = checkNotNull(controller.observeReceipt().value)
            assertEquals(PasteState.PathSent, head.value)
            assertEquals(1_000L, head.admittedAtMs)
            assertEquals(PATH_SENT_NOTICE_DURATION_MS, head.remainingMs)
            assertFalse(head.presenting)

            // Waiting entries never expire before presentation.
            clock.advance(10_000L)
            scheduler.advanceBy(10_000L)
            assertEquals(head.id, controller.observeReceipt().value?.id)

            // Overflow maxWaiting=2 with 3 warnings: drop oldest waiting entry (omitted = 1).
            submitOk = false
            controller.paste { image() } // dropped on overflow
            controller.blockedEnter()
            controller.paste { image() } // SavedOnly #2

            val token1 = PresentationToken.next()
            assertTrue(controller.present(head.id, token1))
            assertTrue(checkNotNull(controller.observeReceipt().value).presenting)

            // Partial view, hide pauses remaining time.
            clock.advance(500L)
            controller.hide(token1)
            val paused = checkNotNull(controller.observeReceipt().value)
            assertFalse(paused.presenting)
            assertEquals(900L, paused.remainingMs)

            // Stale hide and stale dismiss are no-ops.
            controller.hide(token1)
            controller.present(head.id, PresentationToken.next())
            controller.hide(token1)
            assertTrue(checkNotNull(controller.observeReceipt().value).presenting)

            // Advance remainder; head expires and promotes EnterBlocked with omitted=1 and 6_000 ms.
            scheduler.advanceBy(900L)
            val promoted = checkNotNull(controller.observeReceipt().value)
            assertEquals(PasteState.EnterBlocked, promoted.value)
            assertEquals(1, promoted.omitted)
            assertEquals(PASTE_WARNING_DURATION_MS, promoted.remainingMs)
            assertFalse(promoted.presenting)

            // Dismissing old head ID is a no-op; dismissing promoted ID advances to SavedOnly.
            controller.dismiss(head.id)
            assertEquals(promoted.id, controller.observeReceipt().value?.id)
            controller.dismiss(promoted.id)

            val last = checkNotNull(controller.observeReceipt().value)
            assertEquals(PasteState.SavedOnly, last.value)
            assertEquals(0, last.omitted)
            assertEquals(PASTE_WARNING_DURATION_MS, last.remainingMs)
        }
    }

    @Test fun parentCancellationClosesStatusAndClearsActiveAndReceipt() = runBlocking {
        val parentJob = Job()
        val parentScope = CoroutineScope(coroutineContext + parentJob)
        val store = ImageStore { _, _ -> awaitCancellation() }
        val controller = PasteController(parentScope, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { true }
        }
        controller.paste { image() }
        assertNotNull(controller.observe().value.active)
        parentJob.cancelAndJoin()
        assertNull(controller.observe().value.active)
        assertNull(controller.observe().value.notice)
        assertNull(controller.observeReceipt().value)
    }
}
