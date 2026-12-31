package dev.local.ghostterm.ui.input

import dev.local.ghostterm.core.PasteTarget
import dev.local.ghostterm.core.input.ImagePath
import dev.local.ghostterm.core.input.ImageSource
import dev.local.ghostterm.core.input.ImageStore
import dev.local.ghostterm.core.input.PasteCapabilities
import dev.local.ghostterm.core.input.PasteController
import dev.local.ghostterm.core.input.PasteState
import java.io.ByteArrayInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalPasteTest {
    private val mimeExtensions = mapOf(
        "image/png" to "png",
        "image/jpeg" to "jpg",
        "image/webp" to "webp",
    )

    @Test
    fun pickedImageOpensContentStreamResolvesMimeAndSubmitsPath() = runBlocking {
        val payload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        var storedExtension: String? = null
        var storedBytes: ByteArray? = null
        val submitted = mutableListOf<String>()
        val store = ImageStore { open, progress ->
            storedExtension = open.extension
            val bytes = open.stream.use { it.readBytes() }
            storedBytes = bytes
            progress.uploading(bytes.size.toLong())
            ImagePath("/tmp/ghost/picked.png")
        }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { submitted.add(it); true }
        }.use { controller ->
            val admitted = pastePickedImage(controller) {
                ImageSource(
                    open = {
                        openContentImage(
                            scheme = "content",
                            resolvedMime = "image/png",
                            fallbackMime = "image/*",
                            extensionForMime = mimeExtensions::get,
                            openStream = { ByteArrayInputStream(payload) },
                        )
                    },
                )
            }
            assertTrue(admitted)
            assertEquals("png", storedExtension)
            assertArrayEquals(payload, storedBytes)
            assertEquals(listOf("/tmp/ghost/picked.png"), submitted)
            assertEquals(PasteState.PathSent, controller.observe().value.notice?.result)
        }
    }

    @Test
    fun pickedImageFallsBackToImgExtensionWhenResolverMimeMissingOrNonImage() = runBlocking {
        val extensions = mutableListOf<String>()
        val submitted = mutableListOf<String>()
        val store = ImageStore { open, _ ->
            extensions += open.extension
            open.stream.use { it.readBytes() }
            ImagePath("/tmp/ghost/picked.${open.extension}")
        }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { submitted.add(it); true }
        }.use { controller ->
            listOf(null, "application/octet-stream").forEach { resolved ->
                val admitted = pastePickedImage(controller) {
                    ImageSource(
                        open = {
                            openContentImage(
                                scheme = "content",
                                resolvedMime = resolved,
                                fallbackMime = "image/*",
                                extensionForMime = mimeExtensions::get,
                                openStream = { ByteArrayInputStream(byteArrayOf(7, 8)) },
                            )
                        },
                    )
                }
                assertTrue(admitted)
                controller.dismiss(checkNotNull(controller.observe().value.notice))
            }
            assertEquals(listOf("img", "img"), extensions)
            assertEquals(listOf("/tmp/ghost/picked.img", "/tmp/ghost/picked.img"), submitted)
        }
    }

    @Test
    fun pickedImageRejectsNonContentSchemeBeforeOpeningStream() = runBlocking {
        var opened = false
        val submitted = mutableListOf<String>()
        val store = ImageStore { _, _ -> ImagePath("/tmp/ghost/unused.png") }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { submitted.add(it); true }
        }.use { controller ->
            val admitted = pastePickedImage(controller) {
                ImageSource(
                    open = {
                        openContentImage(
                            scheme = "file",
                            resolvedMime = "image/png",
                            fallbackMime = "image/*",
                            extensionForMime = mimeExtensions::get,
                            openStream = {
                                opened = true
                                ByteArrayInputStream(byteArrayOf(1))
                            },
                        )
                    },
                )
            }
            assertTrue(admitted)
            assertFalse(opened)
            assertTrue(submitted.isEmpty())
            assertEquals(
                PasteState.Failed("Choose an image from a content provider."),
                controller.observe().value.notice?.result,
            )
        }
    }

    @Test
    fun pickedImageReportsFailureWhenContentStreamCannotBeOpened() = runBlocking {
        val submitted = mutableListOf<String>()
        val store = ImageStore { _, _ -> ImagePath("/tmp/ghost/unused.png") }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextAndImages, store) {
            PasteTarget { submitted.add(it); true }
        }.use { controller ->
            pastePickedImage(controller) {
                ImageSource(
                    open = {
                        openContentImage(
                            scheme = "content",
                            resolvedMime = "image/jpeg",
                            fallbackMime = "image/*",
                            extensionForMime = mimeExtensions::get,
                            openStream = { null },
                        )
                    },
                )
            }
            assertTrue(submitted.isEmpty())
            assertEquals(
                PasteState.Failed("Could not open the pasted image."),
                controller.observe().value.notice?.result,
            )
        }
    }

    @Test
    fun pickedImageIsRejectedInTextOnlySessionWithoutAcquiringSource() = runBlocking {
        val store = ImageStore { _, _ -> ImagePath("/tmp/ghost/unused.png") }
        PasteController(this, Dispatchers.Unconfined, PasteCapabilities.TextOnly, store) {
            PasteTarget { true }
        }.use { controller ->
            val admitted = pastePickedImage(controller) {
                throw AssertionError("source must not be acquired in text-only sessions")
            }
            assertFalse(admitted)
            assertEquals(
                PasteState.Failed("This session supports text paste only."),
                controller.observe().value.notice?.result,
            )
        }
    }
}
