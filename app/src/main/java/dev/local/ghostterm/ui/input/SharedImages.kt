package dev.local.ghostterm.ui.input

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.core.input.*
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

internal val LocalSharedImages = staticCompositionLocalOf<SharedImages?> { null }
internal data class Attachment(val file: File, val thumbnail: Bitmap, val size: Long)

/**
 * Incoming Android share-sheet image lifecycle.
 *
 * ```
 *   Empty --[accept()]--> Staging(prev?) --[stage ok, prev=null]--> Pending(image, retry)
 *     ^                         |    |                                 |   ^       ^
 *     |                    [fail]    +--[stage ok, prev!=null]         |   |       |
 *     |                         |                 v                    |   |  [replace(true/false)]
 *     |                         +---------> Replacing(prev, incoming)--+---+       |
 *     |                                                                |           |
 *     |<-----[remove() / receipt]------- Pasting(item) <---[paste()]---+           |
 *     |                                       |                                    |
 *     |                                  [release()]                               |
 *     |                                       +--------> Pending(image, retry=true)+
 *     +-----[onCleared()]----------------------------------------------------------+
 * ```
 */
private sealed interface ShareState {
    data object Empty : ShareState
    data class Pending(val image: Attachment, val retry: Boolean = false) : ShareState
    data class Staging(val previous: Pending?) : ShareState
    data class Replacing(val previous: Pending, val incoming: Attachment) : ShareState
    data class Pasting(val item: Pending) : ShareState

    fun current(): Pending? = when (this) {
        Empty -> null
        is Pending -> this
        is Staging -> previous
        is Replacing -> previous
        is Pasting -> item
    }
}

internal class SharedImages(app: Application) : AndroidViewModel(app) {
    init {
        // The system may have killed the previous activity without onCleared.
        viewModelScope.launch(terminalIo) {
            val cutoff = System.currentTimeMillis() - 86_400_000L
            app.cacheDir.listFiles().orEmpty().filter {
                (it.name.startsWith("share-") || (it.name.startsWith("image-") && it.name.endsWith(".upload"))) &&
                    it.lastModified() < cutoff && it.isFile
            }.forEach { it.delete() }
        }
    }

    private val staging = SingleFlight(viewModelScope, terminalIo)
    private var state by mutableStateOf<ShareState>(ShareState.Empty)
    val pending get() = state.current()?.image
    val replacement get() = (state as? ShareState.Replacing)?.incoming
    val busy get() = state is ShareState.Staging || state is ShareState.Pasting
    val retry get() = state.current()?.retry == true
    var message by mutableStateOf<String?>(null)
        private set

    fun dismissMessage() { message = null }

    fun accept(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND || intent.type?.startsWith("image/") != true) return
        if (busy || replacement != null) {
            message = "Finish the current image first."
            return
        }
        val uri = androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
        if (uri?.scheme != "content" || uri.authority.isNullOrBlank()) {
            message = "Choose an image from a content provider."
            return
        }
        val previous = state.current()
        val created = AtomicReference<File?>(null)
        staging.launch(
            onStart = { state = ShareState.Staging(previous) },
            onSuccess = { image ->
                created.set(null)
                state = if (previous == null) ShareState.Pending(image) else ShareState.Replacing(previous, image)
            },
            onCancel = {
                if (state is ShareState.Staging) state = previous ?: ShareState.Empty
            },
            onError = {
                message = "Cannot open this image. Share a readable image up to 64 MiB."
                if (state is ShareState.Staging) state = previous ?: ShareState.Empty
            },
            onFinish = {
                created.getAndSet(null)?.delete()
            },
        ) {
            io { stage(getApplication(), uri) { created.set(it) } }
        }
    }

    fun replace(accept: Boolean) {
        val choice = state as? ShareState.Replacing ?: return
        if (accept) {
            choice.previous.image.file.delete()
            state = ShareState.Pending(choice.incoming)
        } else {
            choice.incoming.file.delete()
            state = choice.previous
        }
    }

    fun remove() {
        val item = state as? ShareState.Pending ?: return
        item.image.file.delete()
        state = ShareState.Empty
    }

    fun paste(controller: PasteController) {
        val pending = state as? ShareState.Pending ?: return
        val attempt = ShareState.Pasting(pending)
        val item = pending.image
        state = attempt
        val admitted = controller.pasteWithReceipt({
            if (state === attempt) {
                item.file.delete()
                state = ShareState.Empty
            }
        }) {
            PasteContent.Image {
                ImageSource(
                    open = { OpenImage(item.file.inputStream(), item.file.extension) },
                    release = { if (state === attempt) state = pending.copy(retry = true) },
                )
            }
        }
        if (!admitted && state === attempt) state = pending
    }

    override fun onCleared() {
        staging.close()
        pending?.file?.delete()
        replacement?.file?.delete()
        state = ShareState.Empty
    }
}

private suspend fun stage(app: Application, uri: Uri, onCreated: (File) -> Unit): Attachment {
    val resolver = app.contentResolver
    val mime = resolver.getType(uri) ?: "image/*"
    require(mime.startsWith("image/"))
    val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "img"
    val file = File.createTempFile("share-", ".$ext", app.cacheDir)
    onCreated(file)
    try {
        requireNotNull(resolver.openInputStream(uri)).use { input ->
            file.outputStream().use { output ->
                val buffer = ByteArray(65536)
                var size = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = runInterruptible { input.read(buffer) }
                    if (count < 0) break
                    size += count
                    require(size <= 64L * 1024 * 1024)
                    output.write(buffer, 0, count)
                }
            }
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        require(options.outWidth > 0 && options.outHeight > 0)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 192) {
            options.inSampleSize *= 2
        }
        val thumb = requireNotNull(BitmapFactory.decodeFile(file.path, options))
        return Attachment(file, thumb, file.length())
    } catch (error: Exception) {
        file.delete()
        throw error
    }
}

@Composable
internal fun SharePrompt(images: SharedImages) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(images.pending) {
        if (images.pending != null) android.widget.Toast.makeText(context,
            "Image ready. Choose a shell and tap Paste image.", android.widget.Toast.LENGTH_SHORT).show()
    }
    val message = images.message
    if (message != null) {
        AlertDialog(onDismissRequest = images::dismissMessage, text = { Text(message) },
            confirmButton = { TextButton(images::dismissMessage) { Text("OK") } })
    } else if (images.replacement != null) {
        AlertDialog(onDismissRequest = { images.replace(false) }, title = { Text("Replace pending image?") },
            confirmButton = { TextButton({ images.replace(true) }) { Text("Replace") } },
            dismissButton = { TextButton({ images.replace(false) }) { Text("Keep original") } })
    }
}

@Composable
internal fun SharedImageBar(controller: PasteController, title: String, paused: Boolean, readOnly: Boolean = false) {
    val shares = LocalSharedImages.current ?: return
    val item = shares.pending ?: return
    val supports = controller.capabilities.images
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(item.thumbnail.asImageBitmap(), "Pending image", Modifier.size(40.dp))
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text(title, maxLines = 1, style = MaterialTheme.typography.labelMedium)
                Text(if (supports) "${(item.size + 1023) / 1024} KiB" else "Text only", style = MaterialTheme.typography.labelSmall)
            }
            TextButton({ shares.remove() }, enabled = !readOnly && !shares.busy) { Text("Remove") }
            TextButton({ shares.paste(controller) }, enabled = !readOnly && !paused && supports && !shares.busy) {
                Text(if (shares.retry) "Retry paste" else "Paste image")
            }
        }
    }
}
