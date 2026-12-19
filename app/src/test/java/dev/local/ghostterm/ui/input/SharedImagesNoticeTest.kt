package dev.local.ghostterm.ui.input

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.core.input.ImagePath
import dev.local.ghostterm.core.input.ImageProgress
import dev.local.ghostterm.core.input.ImageStore
import dev.local.ghostterm.core.input.OpenImage
import dev.local.ghostterm.core.input.PasteCapabilities
import dev.local.ghostterm.core.input.PasteController
import dev.local.ghostterm.core.input.PasteTarget
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedImagesNoticeTest {
    private class FakeClock(var nowMs: Long = 1_000L) {
        fun now(): Long = nowMs
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        private class Scheduled(val fireAtMs: Long, val task: () -> Unit, var cancelled: Boolean = false)
        private val tasks = mutableListOf<Scheduled>()

        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable {
            val entry = Scheduled(clock.nowMs + delayMs, task)
            tasks += entry
            return AutoCloseable { entry.cancelled = true }
        }

        fun advanceBy(deltaMs: Long) {
            val target = clock.nowMs + deltaMs
            while (true) {
                val next = tasks
                    .filter { !it.cancelled && it.fireAtMs <= target }
                    .minByOrNull { it.fireAtMs } ?: break
                clock.nowMs = next.fireAtMs
                next.cancelled = true
                next.task()
            }
            clock.nowMs = target
        }
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun drain() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private class Harness : AutoCloseable {
        val clock = FakeClock(5_000L)
        val scheduler = FakeScheduler(clock)
        val dispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val disposed = mutableListOf<String>()
        var failNextUpload = false
        var submitSucceeds = true
        val submitted = mutableListOf<String>()

        val images = SharedImageState<String>(
            scope = scope,
            ioDispatcher = dispatcher,
            clock = clock::now,
            scheduler = scheduler,
            onDispose = { disposed += it },
            openStream = { OpenImage(ByteArrayInputStream(it.toByteArray()), "png") },
        )

        val store = ImageStore { _, progress: ImageProgress ->
            progress.uploading(4L)
            if (failNextUpload) {
                throw IOException("upload failed")
            }
            ImagePath("/cache/uploaded.png")
        }

        val controller = PasteController(
            parent = scope,
            io = dispatcher,
            capabilities = PasteCapabilities.TextAndImages,
            images = store,
        ) {
            PasteTarget { path ->
                if (submitSucceeds) {
                    submitted += path
                    true
                } else {
                    false
                }
            }
        }

        fun stage(id: String, fail: Boolean = false) {
            images.accept(
                hasValidIntent = true,
                resolve = {
                    {
                        if (fail) throw IOException("unreadable")
                        id
                    }
                },
            )
            dispatcher.drain()
        }

        override fun close() {
            images.close()
            controller.close()
            scope.cancel()
        }
    }

    @Test
    fun initialAdmissionEmitsReadyForTwoSecondsAndExpiresOnlyWhilePresented() {
        Harness().use { h ->
            assertNull(h.images.observeNotice().value)
            assertFalse(h.images.dialogOpen)

            h.stage("img-1")
            val receipt = requireNotNull(h.images.observeNotice().value)
            assertEquals(ImageNotice.Ready, receipt.value)
            assertEquals(IMAGE_READY_DURATION_MS, receipt.remainingMs)
            assertEquals(2_000L, receipt.remainingMs)
            assertEquals("img-1", h.images.pending)

            // Repeated reads (recomposition) do not emit a new hint.
            assertEquals(receipt.id, h.images.observeNotice().value?.id)

            // Unpresented hint stays paused indefinitely.
            h.scheduler.advanceBy(10_000L)
            assertEquals(receipt.id, h.images.observeNotice().value?.id)

            val token = PresentationToken.next()
            assertTrue(h.images.presentNotice(receipt.id, token))
            h.scheduler.advanceBy(1_200L)
            h.images.hideNotice(token)
            assertEquals(800L, h.images.observeNotice().value?.remainingMs)

            val resumed = PresentationToken.next()
            assertTrue(h.images.presentNotice(receipt.id, resumed))
            h.scheduler.advanceBy(800L)
            assertNull(h.images.observeNotice().value)
        }
    }

    @Test
    fun acceptedReplacementClearsOldHintAndEmitsNewOneWhileDeclineEmitsNothing() {
        Harness().use { h ->
            h.stage("img-1")
            val first = requireNotNull(h.images.observeNotice().value)

            h.stage("img-2")
            assertEquals("img-2", h.images.replacement)
            assertTrue(h.images.dialogOpen)
            // Staging a replacement candidate does not emit a new hint yet.
            assertEquals(first.id, h.images.observeNotice().value?.id)

            // Declining keeps original and emits nothing.
            h.images.replace(false)
            assertFalse(h.images.dialogOpen)
            assertEquals("img-1", h.images.pending)
            assertEquals(listOf("img-2"), h.disposed)
            assertEquals(first.id, h.images.observeNotice().value?.id)

            // Stage another candidate and accept: clears stale hint and posts a fresh one.
            h.stage("img-3")
            assertTrue(h.images.dialogOpen)
            h.images.replace(true)
            assertFalse(h.images.dialogOpen)
            assertEquals("img-3", h.images.pending)
            assertEquals(listOf("img-2", "img-1"), h.disposed)
            val second = requireNotNull(h.images.observeNotice().value)
            assertNotEquals(first.id, second.id)
            assertEquals(ImageNotice.Ready, second.value)
            assertEquals(2_000L, second.remainingMs)
        }
    }

    @Test
    fun failedStagingEmitsNoHintAndMarksDialogOpenUntilDismissed() {
        Harness().use { h ->
            h.stage("bad", fail = true)
            assertNull(h.images.pending)
            assertNull(h.images.observeNotice().value)
            assertNotNull(h.images.message)
            assertTrue(h.images.dialogOpen)

            h.images.dismissMessage()
            assertFalse(h.images.dialogOpen)

            // Failed replacement staging also leaves the original hint untouched.
            h.stage("img-1")
            val initial = requireNotNull(h.images.observeNotice().value)
            h.stage("bad-2", fail = true)
            assertEquals("img-1", h.images.pending)
            assertEquals(initial.id, h.images.observeNotice().value?.id)
            assertTrue(h.images.dialogOpen)
        }
    }

    @Test
    fun removalClearsStaleReadinessHintAndDisposesAttachment() {
        Harness().use { h ->
            h.stage("img-1")
            assertNotNull(h.images.observeNotice().value)

            h.images.remove()
            assertNull(h.images.pending)
            assertNull(h.images.observeNotice().value)
            assertEquals(listOf("img-1"), h.disposed)
        }
    }

    @Test
    fun uploadOnlyAndRetryDoNotClearOrEmitHintWhileMatchingPathSentClearsIt() {
        Harness().use { h ->
            h.stage("img-1")
            val initial = requireNotNull(h.images.observeNotice().value)

            // Upload succeeds, but path submission fails -> SavedOnly (upload-only, no PathSent).
            h.submitSucceeds = false
            h.images.paste(h.controller)
            h.dispatcher.drain()
            assertEquals("img-1", h.images.pending)
            assertTrue(h.images.retry)
            assertTrue(h.disposed.isEmpty())
            assertEquals(initial.id, h.images.observeNotice().value?.id)

            // Upload failure -> retry state, no new hint, old hint untouched.
            h.failNextUpload = true
            h.submitSucceeds = true
            h.images.paste(h.controller)
            h.dispatcher.drain()
            assertEquals("img-1", h.images.pending)
            assertTrue(h.images.retry)
            assertTrue(h.disposed.isEmpty())
            assertEquals(initial.id, h.images.observeNotice().value?.id)

            // Matching PathSent deletes staged file and clears the readiness hint.
            h.failNextUpload = false
            h.images.paste(h.controller)
            h.dispatcher.drain()
            assertNull(h.images.pending)
            assertNull(h.images.observeNotice().value)
            assertEquals(listOf("img-1"), h.disposed)
            assertEquals(listOf("/cache/uploaded.png"), h.submitted)
        }
    }

    @Test
    fun closeClearsAndRejectsLateHints() {
        Harness().use { h ->
            h.stage("img-1")
            assertNotNull(h.images.observeNotice().value)

            h.images.close()
            assertNull(h.images.pending)
            assertNull(h.images.observeNotice().value)
            assertEquals(listOf("img-1"), h.disposed)

            // Late stage after close cannot resurrect a readiness hint.
            h.stage("img-2")
            assertNull(h.images.observeNotice().value)
            assertNull(h.images.pending)
        }
    }
}
