package dev.local.ghostterm.link

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import kotlinx.coroutines.CancellationException

/** Outcome of attempting to save a verified incoming file directly into Downloads. */
internal sealed interface AutoSaveResult {
    data class Saved(val fileName: String) : AutoSaveResult
    data object ManualSaveRequired : AutoSaveResult
}

internal const val DOWNLOADS_SUBDIR = "Ghost Terminal"

/**
 * Exports a verified incoming file to `Downloads/Ghost Terminal` on Android 10+ (API 29+) via
 * scoped MediaStore with `IS_PENDING`. Returns [AutoSaveResult.ManualSaveRequired] on API 26–28
 * so the user can choose a destination with SAF without extra storage permissions.
 */
internal fun exportReceivedToDownloads(
    resolver: ContentResolver,
    offer: FileOffer,
    copyTo: (OutputStream) -> Unit,
): AutoSaveResult {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        return AutoSaveResult.ManualSaveRequired
    }
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, offer.name)
        put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_SUBDIR")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
        resolveKnownMimeType(offer.name)?.let { mime ->
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
        }
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: throw IOException("Couldn’t create download entry.")
    try {
        val stream = resolver.openOutputStream(uri, "w")
            ?: throw IOException("Couldn’t open download stream.")
        stream.use(copyTo)
        val publish = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        if (resolver.update(uri, publish, null, null) <= 0) {
            throw IOException("Couldn’t finalize download.")
        }
    } catch (cancelled: CancellationException) {
        runCatching { resolver.delete(uri, null, null) }
        throw cancelled
    } catch (error: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        throw error
    }
    val savedName = queryDisplayName(resolver, uri) ?: offer.name
    return AutoSaveResult.Saved(savedName)
}

/** Resolves a known MIME type from extension only; returns null when unknown to avoid `.bin` renaming. */
private fun resolveKnownMimeType(fileName: String): String? {
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (ext.isEmpty()) return null
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.takeIf { it.isNotBlank() }
}

private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? = try {
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
    }
} catch (_: Exception) {
    null
}
