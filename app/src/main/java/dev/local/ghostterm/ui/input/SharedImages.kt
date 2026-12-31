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
import dev.local.ghostterm.async.NoticeId
import dev.local.ghostterm.async.NoticeQueue
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.async.coroutineNoticeScheduler
import dev.local.ghostterm.async.monotonicMillis
import dev.local.ghostterm.core.input.*
import dev.local.ghostterm.io.appDispatchers
import dev.local.ghostterm.io.releaseOn
import dev.local.ghostterm.ui.notices.NoticeCandidate
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow

internal val LocalSharedImages = staticCompositionLocalOf<SharedImages?> { null }
internal data class Attachment(val file: File, val thumbnail: Bitmap, val size: Long)

internal const val IMAGE_READY_DURATION_MS = 2_000L
internal const val IMAGE_READY_TEXT = "Image ready. Choose a shell and tap Paste image."

/** Typed transient receipt owned by [SharedImages]'s private [NoticeQueue]. */
internal enum class ImageNotice {
    Ready,
}

/**
 * Incoming Android share-sheet image lifecycle and owner-private readiness receipt queue.
 *
 * ```
 *   Empty --[accept()]--> Staging(prev?) --[stage ok, prev=null]--> Pending(image, retry) [+Ready 2s]
 *     ^                         |    |                                 |   ^       ^
 *     |               [fail/cancel]  +--[stage ok, prev!=null]         |   |       |
 *     |               (no notice)               v                      |   |  [replace(true):
 *     |                         +---------> Replacing(prev, incoming)--+---+   clear old + Ready 2s]
 *     |                                     (no notice)                |   |  [replace(false):
 *     |                                                                |   |   no new notice]
 *     |<----[remove() / PathSent: clear]--- Pasting(item) <---[paste()]+   |
 *     |                                       |                            |
 *     |                                  [release(): no notice,            |
 *     |                                   hint untouched]                  |
 *     |                                       +--------> Pending(image, retry=true)
 *     +-----[onCleared()/close(): close NoticeQueue first, cancel staging, clear]--+
 * ```
 */
private sealed interface ShareState<out T> {
    data object Empty : ShareState<Nothing>
    data class Pending<out T>(val image: T, val retry: Boolean = false) : ShareState<T>
    data class Staging<out T>(val previous: Pending<T>?) : ShareState<T>
    data class Replacing<out T>(val previous: Pending<T>, val incoming: T) : ShareState<T>
    data class Pasting<out T>(val item: Pending<T>) : ShareState<T>

    fun current(): Pending<T>? = when (this) {
        Empty -> null
        is Pending -> this
        is Staging -> previous
        is Replacing -> previous
        is Pasting -> item
    }
}

internal class SharedImageState<T>(
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
    clock: () -> Long = ::monotonicMillis,
    scheduler: NoticeScheduler? = null,
    private val onDispose: (T) -> Unit,
    private val openStream: (T) -> OpenImage,
) {
    private val staging = SingleFlight(scope, ioDispatcher)
    private val notices = NoticeQueue<ImageNotice>(
        clock = clock,
        parentScope = scope,
        scheduler = scheduler ?: coroutineNoticeScheduler(scope),
    )
    private var state by mutableStateOf<ShareState<T>>(ShareState.Empty)

    val pending: T? get() = state.current()?.image
    val replacement: T? get() = (state as? ShareState.Replacing<T>)?.incoming
    val busy: Boolean get() = state is ShareState.Staging<*> || state is ShareState.Pasting<*>
    val retry: Boolean get() = state.current()?.retry == true
    var message by mutableStateOf<String?>(null)
        private set
    val dialogOpen: Boolean get() = message != null || replacement != null

    fun dismissMessage() { message = null }

    fun observeNotice(): StateFlow<NoticeReceipt<ImageNotice>?> = notices.observe()
    fun presentNotice(id: NoticeId, token: PresentationToken): Boolean = notices.present(id, token)
    fun hideNotice(token: PresentationToken) = notices.hide(token)
    fun dismissNotice(id: NoticeId) = notices.dismiss(id)

    fun accept(
        hasValidIntent: Boolean,
        resolve: () -> (suspend SingleFlight.Attempt.() -> T)?,
        onStaged: () -> Unit = {},
        cleanup: () -> Unit = {},
    ) {
        if (!hasValidIntent) return
        if (busy || replacement != null) {
            message = "Finish the current image first."
            return
        }
        val stageAction = resolve()
        if (stageAction == null) {
            message = "Choose an image from a content provider."
            return
        }
        val previous = state.current()
        staging.launch(
            onStart = { state = ShareState.Staging(previous) },
            onSuccess = { image ->
                onStaged()
                if (previous == null) {
                    state = ShareState.Pending(image)
                    notices.post(ImageNotice.Ready, IMAGE_READY_DURATION_MS)
                } else {
                    state = ShareState.Replacing(previous, image)
                }
            },
            onCancel = {
                if (state is ShareState.Staging<*>) state = previous ?: ShareState.Empty
            },
            onError = {
                message = "Cannot open this image. Share a readable image up to 64 MiB."
                if (state is ShareState.Staging<*>) state = previous ?: ShareState.Empty
            },
            onFinish = cleanup,
            task = stageAction,
        )
    }

    fun replace(accept: Boolean) {
        val choice = state as? ShareState.Replacing<T> ?: return
        if (accept) {
            onDispose(choice.previous.image)
            state = ShareState.Pending(choice.incoming)
            notices.clear()
            notices.post(ImageNotice.Ready, IMAGE_READY_DURATION_MS)
        } else {
            onDispose(choice.incoming)
            state = choice.previous
        }
    }

    fun remove() {
        val item = state as? ShareState.Pending<T> ?: return
        onDispose(item.image)
        state = ShareState.Empty
        notices.clear()
    }

    fun paste(controller: PasteController) {
        val pending = state as? ShareState.Pending<T> ?: return
        val attempt = ShareState.Pasting(pending)
        val item = pending.image
        state = attempt
        val admitted = controller.pasteWithReceipt({
            if (state === attempt) {
                onDispose(item)
                state = ShareState.Empty
                notices.clear()
            }
        }) {
            PasteContent.Image {
                ImageSource(
                    open = { openStream(item) },
                    release = { if (state === attempt) state = pending.copy(retry = true) },
                )
            }
        }
        if (!admitted && state === attempt) state = pending
    }

    fun close() {
        notices.close()
        staging.close()
        pending?.let(onDispose)
        replacement?.let(onDispose)
        state = ShareState.Empty
    }
}

internal class SharedImages(app: Application) : AndroidViewModel(app) {
    private val ioDispatcher = app.appDispatchers.io

    init {
        // The system may have killed the previous activity without onCleared.
        viewModelScope.launch(ioDispatcher) {
            val cutoff = System.currentTimeMillis() - 86_400_000L
            app.cacheDir.listFiles().orEmpty().filter {
                (it.name.startsWith("share-") || (it.name.startsWith("image-") && it.name.endsWith(".upload"))) &&
                    it.lastModified() < cutoff && it.isFile
            }.forEach { it.delete() }
        }
    }

    private fun discard(file: File) {
        viewModelScope.releaseOn(ioDispatcher) { file.delete() }
    }

    private val images = SharedImageState<Attachment>(
        scope = viewModelScope,
        ioDispatcher = ioDispatcher,
        onDispose = { discard(it.file) },
        openStream = { OpenImage(it.file.inputStream(), it.file.extension) },
    )

    val pending get() = images.pending
    val replacement get() = images.replacement
    val busy get() = images.busy
    val retry get() = images.retry
    val message get() = images.message
    val dialogOpen get() = images.dialogOpen

    fun dismissMessage() = images.dismissMessage()
    fun observeNotice(): StateFlow<NoticeReceipt<ImageNotice>?> = images.observeNotice()
    fun presentNotice(id: NoticeId, token: PresentationToken): Boolean = images.presentNotice(id, token)
    fun hideNotice(token: PresentationToken) = images.hideNotice(token)
    fun dismissNotice(id: NoticeId) = images.dismissNotice(id)

    fun accept(intent: Intent) {
        val validIntent = intent.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true
        val created = AtomicReference<File?>(null)
        images.accept(
            hasValidIntent = validIntent,
            resolve = {
                val uri = androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
                if (uri?.scheme != "content" || uri.authority.isNullOrBlank()) {
                    null
                } else {
                    { io { stage(getApplication(), uri) { created.set(it) } } }
                }
            },
            onStaged = { created.set(null) },
            cleanup = { created.getAndSet(null)?.let(::discard) },
        )
    }

    fun replace(accept: Boolean) = images.replace(accept)
    fun remove() = images.remove()
    fun paste(controller: PasteController) = images.paste(controller)

    override fun onCleared() = images.close()
}

internal fun SharedImages.noticeCandidate(
    receipt: NoticeReceipt<ImageNotice>? = observeNotice().value,
): NoticeCandidate? {
    val current = receipt ?: return null
    return NoticeCandidate(
        id = current.id,
        admittedAtMs = current.admittedAtMs,
        source = NoticeSourceOrder.IMAGE_READY,
        text = IMAGE_READY_TEXT,
        tone = NoticeTone.Success,
        omitted = current.omitted,
        dismiss = { dismissNotice(current.id) },
        present = ::presentNotice,
        hide = ::hideNotice,
    )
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
