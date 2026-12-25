package dev.local.ghostterm.ui.input

import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import android.webkit.MimeTypeMap
import dev.local.ghostterm.core.input.ImageSource
import dev.local.ghostterm.core.input.OpenImage
import dev.local.ghostterm.core.input.PasteContent
import dev.local.ghostterm.core.input.PasteController
import java.io.InputStream

/** Android owns URI grants and MIME resolution. The rest of the pipeline sees a stream. */
internal class TerminalPaste(
    private val resolver: ContentResolver,
    private val controller: PasteController,
) {
    fun clipboard(read: () -> ClipData?) = controller.paste {
        val clip = read() ?: error("The clipboard is empty.")
        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null && (clip.description.hasMimeType("image/*") || resolver.getType(uri)?.startsWith("image/") == true)) {
            PasteContent.Image { source(uri, clip.description) }
        } else {
            PasteContent.Text(item.text?.toString() ?: error("Copy text or an image to paste."))
        }
    }

    fun image(uri: Uri): Boolean = pastePickedImage(controller) {
        source(uri, ClipDescription("image", arrayOf("image/*")))
    }

    val keyboardHandler: ((InputContentInfo, Int) -> Boolean)? =
        if (controller.capabilities.images) ::keyboard else null

    private fun keyboard(content: InputContentInfo, flags: Int): Boolean =
        content.description.hasMimeType("image/*") && controller.paste {
            PasteContent.Image {
                val grant = flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0
                if (grant) try {
                    content.requestPermission()
                } catch (_: SecurityException) {
                    error("The keyboard could not share this image.")
                }
                source(content.contentUri, content.description) { if (grant) content.releasePermission() }
            }
        }

    private fun source(uri: Uri, description: ClipDescription, release: () -> Unit = {}): ImageSource {
        val signal = CancellationSignal()
        return ImageSource({ open(uri, description, signal) }, release, signal::cancel)
    }

    private fun open(uri: Uri, description: ClipDescription, signal: CancellationSignal): OpenImage =
        openContentImage(
            scheme = uri.scheme,
            resolvedMime = resolver.getType(uri),
            fallbackMime = description.filterMimeTypes("image/*")?.firstOrNull(),
            extensionForMime = { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) },
            openStream = {
                val descriptor = resolver.openAssetFileDescriptor(uri, "r", signal) ?: return@openContentImage null
                try {
                    descriptor.createInputStream()
                } catch (error: java.io.IOException) {
                    descriptor.close()
                    throw error
                }
            },
        )
}

internal fun pastePickedImage(controller: PasteController, acquire: () -> ImageSource): Boolean =
    controller.paste { PasteContent.Image(acquire) }

internal fun openContentImage(
    scheme: String?,
    resolvedMime: String?,
    fallbackMime: String?,
    extensionForMime: (String) -> String?,
    openStream: () -> InputStream?,
): OpenImage {
    require(scheme == "content") { "Choose an image from a content provider." }
    val mime = resolvedMime?.takeIf { it.startsWith("image/") }
        ?: fallbackMime
        ?: error("The clipboard item is not an image.")
    val extension = extensionForMime(mime) ?: "img"
    val stream = requireNotNull(openStream()) { "Could not open the pasted image." }
    return OpenImage(stream, extension)
}
