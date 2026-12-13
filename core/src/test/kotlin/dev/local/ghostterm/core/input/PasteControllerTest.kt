package dev.local.ghostterm.core.input

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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
            assertTrue(controller.observe().value is PasteState.Failed)
            assertTrue(controller.paste { PasteContent.Text("hello") })
            assertEquals(listOf("hello"), sent)
            assertEquals(PasteState.Idle, controller.observe().value)
        }
    }

    @Test fun sourceAndStorageFailuresAreVisibleAndNeverWrite() = runBlocking {
        var released = 0
        val store = ImageStore { _, _ -> throw IOException("disk full") }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { throw AssertionError("unexpected input") }
        }.use { controller ->
            assertFalse(controller.paste { error("empty clipboard") })
            assertEquals(PasteState.Failed("empty clipboard"), controller.observe().value)
            assertFalse(controller.paste { PasteContent.Image { throw SecurityException("permission denied") } })
            assertEquals(PasteState.Failed("permission denied"), controller.observe().value)
            controller.paste { image { released++ } }
            assertEquals(1, released)
            assertEquals(PasteState.Failed("disk full"), controller.observe().value)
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
            assertEquals(PasteState.SavedOnly, controller.observe().value)
            controller.paste { image() }
            assertEquals(PasteState.PathUnconfirmed, controller.observe().value)
            assertEquals(2, writes)
        }
    }

    @Test fun uploadRequiresReceiptAndNeverSubmitsOnFailure() = runBlocking {
        var writes = 0
        var reject = false
        lateinit var controller: PasteController
        val store = ImageStore { _, progress ->
            progress.uploading(2048)
            assertEquals(PasteState.Uploading(2048), controller.observe().value)
            progress.waitingForHost()
            assertEquals(PasteState.WaitingForHost, controller.observe().value)
            if (reject) throw ImageRejected("Image folder full")
            throw IOException("lost receipt")
        }
        controller = PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { writes++; true }
        }
        controller.use {
            it.paste { image() }
            assertEquals(PasteState.UploadUnconfirmed, it.observe().value)
            reject = true
            it.paste { image() }
            assertEquals(PasteState.Failed("Image folder full"), it.observe().value)
            assertEquals(0, writes)
        }
    }

    @Test fun showsMeasuredBytesUntilCommitAndPreservesOrder() = runBlocking {
        val commit = CompletableDeferred<Unit>()
        val sent = mutableListOf<String>()
        lateinit var controller: PasteController
        val store = ImageStore { _, progress ->
            assertEquals(PasteState.Preparing, controller.observe().value)
            progress(32768)
            commit.await()
            path
        }
        controller = PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget {
                if (it == path.value) assertEquals(PasteState.Submitting, controller.observe().value)
                sent.add(it)
            }
        }
        controller.use {
            it.paste { image() }
            it.paste { PasteContent.Text(" next") }
            assertEquals(PasteState.Copying(32768), it.observe().value)
            assertTrue(sent.isEmpty())
            commit.complete(Unit)
            withTimeout(2000) { it.observe().first { status -> status == PasteState.Idle } }
            assertEquals(listOf(path.value, " next"), sent)
            it.paste { image() }
            assertEquals(PasteState.PathSent, it.observe().value)
            it.dismiss(PasteState.PathSent)
            assertEquals(PasteState.Idle, it.observe().value)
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
        assertEquals(PasteState.Cancelled, controller.observe().value)
        assertFalse(controller.paste { image() })
        assertEquals(2, released)
    }

    @Test fun refusesUnsafePaths() {
        listOf("relative", "/bad\ncommand", "/bad;command", "/bad path").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { ImagePath(value) }
        }
    }
}
