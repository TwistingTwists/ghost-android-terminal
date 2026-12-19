package dev.local.ghostterm.ui.input

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.core.input.ImagePath
import dev.local.ghostterm.core.input.ImageStore
import dev.local.ghostterm.core.input.PasteCapabilities
import dev.local.ghostterm.core.input.PasteContent
import dev.local.ghostterm.core.input.PasteController
import dev.local.ghostterm.core.input.PasteState
import dev.local.ghostterm.core.input.PasteTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PasteIndicatorTest {
    private class FakeClock(var nowMs: Long = 0L) {
        operator fun invoke(): Long = nowMs
    }

    private class FakeScheduler(private val clock: FakeClock) : NoticeScheduler {
        class Entry(val fireAtMs: Long, val task: () -> Unit) : AutoCloseable {
            var cancelled = false
            override fun close() { cancelled = true }
        }

        val entries = mutableListOf<Entry>()

        override fun schedule(delayMs: Long, task: () -> Unit): AutoCloseable =
            Entry(clock.nowMs + delayMs, task).also { entries.add(it) }

        fun fireDue() {
            entries.filter { !it.cancelled && it.fireAtMs <= clock.nowMs }.forEach {
                it.cancelled = true
                it.task()
            }
        }
    }

    @Test fun spinnerDoesNotInventProgressOrClaimCompletion() {
        val state = PasteState.Copying(1572864)
        assertEquals("| Copying 1.5 MiB", pasteLabel(state, 0))
        assertEquals("/ Copying 1.5 MiB", pasteLabel(state, 1))
        assertEquals("! Image saved. Path not sent.", pasteLabel(PasteState.SavedOnly, 1))
        assertEquals("+ Path sent", pasteLabel(PasteState.PathSent, 1))
    }

    @Test fun omittedCountIsAppendedOnlyWhenPositive() {
        assertEquals("+ Path sent", pasteLabel(PasteState.PathSent, 0, omitted = 0))
        assertEquals("+ Path sent (+3 omitted)", pasteLabel(PasteState.PathSent, 0, omitted = 3))
        assertEquals(
            "! Enter skipped. Review before sending. (+1 omitted)",
            pasteLabel(PasteState.EnterBlocked, 0, omitted = 1),
        )
    }

    @Test fun presentationBindingUsesDistinctTokensAndIgnoresLateHide() = runBlocking {
        val clock = FakeClock(500L)
        val scheduler = FakeScheduler(clock)
        val store = ImageStore { _, _ -> ImagePath("/tmp/img.png") }
        PasteController(
            parent = this,
            io = Dispatchers.Unconfined,
            capabilities = PasteCapabilities.TextAndImages,
            images = store,
            clock = clock::invoke,
            scheduler = scheduler,
        ) { PasteTarget { false } }.use { controller ->
            controller.paste {
                PasteContent.Image {
                    dev.local.ghostterm.core.input.ImageSource(
                        { dev.local.ghostterm.core.input.OpenImage(byteArrayOf(1).inputStream(), "png") },
                    )
                }
            }
            val receipt = checkNotNull(controller.observeReceipt().value)
            assertFalse(receipt.presenting)

            val firstToken = PresentationToken.next()
            val secondToken = PresentationToken.next()
            val releaseFirst = bindPastePresentation(controller, receipt.id) { firstToken }
            assertTrue(checkNotNull(controller.observeReceipt().value).presenting)

            clock.nowMs += 1_500L
            val releaseSecond = bindPastePresentation(controller, receipt.id) { secondToken }
            assertEquals(4_500L, checkNotNull(controller.observeReceipt().value).remainingMs)
            assertTrue(checkNotNull(controller.observeReceipt().value).presenting)

            // Late dispose from an old Activity/composable must not pause the new lease.
            releaseFirst()
            assertTrue(checkNotNull(controller.observeReceipt().value).presenting)

            clock.nowMs += 500L
            releaseSecond()
            val paused = checkNotNull(controller.observeReceipt().value)
            assertFalse(paused.presenting)
            assertEquals(4_000L, paused.remainingMs)

            // Resume with a third token and verify expiry fires only after remaining 4,000 ms.
            val releaseThird = bindPastePresentation(controller, receipt.id)
            clock.nowMs += 3_999L
            scheduler.fireDue()
            assertEquals(receipt.id, controller.observeReceipt().value?.id)

            clock.nowMs += 1L
            scheduler.fireDue()
            assertNull(controller.observeReceipt().value)
            assertNull(controller.observe().value.notice)
            releaseThird()
        }
    }
}
