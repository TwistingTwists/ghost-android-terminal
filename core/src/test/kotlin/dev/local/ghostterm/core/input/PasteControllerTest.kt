package dev.local.ghostterm.core.input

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
        assertEquals(PasteState.Cancelled, controller.observe().value.notice?.result)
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
}
