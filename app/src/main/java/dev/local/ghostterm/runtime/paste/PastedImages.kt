package dev.local.ghostterm.runtime

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import dev.local.ghostterm.core.Environment
import java.io.File

internal object PastedImages {
    const val DIRECTORY = "pasted-images"
    const val GUEST_PATH = "/mnt/pasted-images"

    fun import(context: Context, uri: Uri, environment: Environment, mimeHint: String?): String {
        require(uri.scheme == "content") { "Choose an image from a content provider." }
        val resolver = context.contentResolver
        val mime = resolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: mimeHint
        require(mime?.startsWith("image/") == true) { "The clipboard item is not an image." }
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?.takeIf { it.matches(Regex("[a-zA-Z0-9]+")) } ?: "img"
        val folder = File(context.filesDir, DIRECTORY).apply { mkdirs() }
        val image = File.createTempFile("paste-", ".$extension", folder)
        try {
            val input = requireNotNull(resolver.openInputStream(uri)) { "Could not open the pasted image." }
            input.use { source ->
                image.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= 64L * 1024 * 1024) { "Paste an image up to 64 MiB." }
                        output.write(buffer, 0, count)
                    }
                    require(total > 0) { "The pasted image is empty." }
                }
            }
            return if (environment == Environment.Android) image.absolutePath else "$GUEST_PATH/${image.name}"
        } catch (failure: Throwable) {
            image.delete()
            throw failure
        }
    }
}
