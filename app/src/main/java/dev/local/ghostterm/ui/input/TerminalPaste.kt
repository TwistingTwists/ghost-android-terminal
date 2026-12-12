package dev.local.ghostterm.ui.input

import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.runtime.PastedImages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface PasteSource {
    data class ClipboardText(val text: String) : PasteSource
    data class ClipboardImage(val uri: Uri, val mime: String?) : PasteSource
    data class KeyboardImage(val content: InputContentInfo, val flags: Int) : PasteSource
}

internal class TerminalPaste(
    private val context: Context,
    private val scope: CoroutineScope,
    private val session: TerminalSession,
    private val environment: Environment?,
    private val feedback: Feedback,
) {
    fun clipboard(read: () -> ClipData?) = feedback.perform {
        val clip = read() ?: error("The clipboard is empty.")
        val item = clip.getItemAt(0)
        val uri = item.uri
        val source = if (uri != null && (clip.description.hasMimeType("image/*") ||
                context.contentResolver.getType(uri)?.startsWith("image/") == true)) {
            PasteSource.ClipboardImage(uri, clip.description.filterMimeTypes("image/*")?.firstOrNull())
        } else {
            PasteSource.ClipboardText(item.text?.toString() ?: error("Copy text or an image to paste."))
        }
        paste(source)
    }

    fun keyboard(content: InputContentInfo, flags: Int): Boolean =
        content.description.hasMimeType("image/*") && paste(PasteSource.KeyboardImage(content, flags))

    private fun paste(source: PasteSource): Boolean {
        if (source !is PasteSource.ClipboardText && environment == null) {
            feedback.report("Ghost Link supports text paste only.")
            return false
        }
        when (source) {
            is PasteSource.ClipboardText -> session.paste(source.text)
            is PasteSource.ClipboardImage -> importImage(source.uri, source.mime)
            is PasteSource.KeyboardImage -> {
                val content = source.content
                val grant = source.flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0
                try {
                    if (grant) content.requestPermission()
                } catch (_: SecurityException) {
                    feedback.report("The keyboard could not share this image.")
                    return false
                }
                importImage(content.contentUri, content.description.filterMimeTypes("image/*")?.firstOrNull()) {
                    if (grant) content.releasePermission()
                }
            }
        }
        return true
    }

    private fun importImage(uri: Uri, mime: String?, release: () -> Unit = {}) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                feedback.perform("Image paste failed.") {
                    val path = withContext(terminalIo) { PastedImages.import(context, uri, requireNotNull(environment), mime) }
                    session.paste(path)
                }
            } finally {
                release()
            }
        }
    }
}
