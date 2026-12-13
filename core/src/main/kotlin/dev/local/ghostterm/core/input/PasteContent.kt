package dev.local.ghostterm.core.input

import java.io.InputStream

/** Declared by the session, independent of which store implements placement. */
enum class PasteCapabilities(val images: Boolean) {
    TextOnly(false), TextAndImages(true)
}

sealed interface PasteContent {
    data class Text(val value: String) : PasteContent

    /** Acquire the grant during the keyboard callback. Open the stream later on the IO worker. */
    class Image(val acquire: () -> ImageSource) : PasteContent
}

class ImageSource(val open: () -> OpenImage, val release: () -> Unit = {})
class OpenImage(val stream: InputStream, val extension: String)

/** The path will be typed literally, without quoting, escaping or a trailing newline. */
@JvmInline
value class ImagePath(val value: String) {
    init {
        require(value.startsWith('/') && value.all { it.isLetterOrDigit() || it in "/._-" }) {
            "Unsafe image path."
        }
    }
}

/** A definitive refusal, as opposed to a missing receipt after the last byte. */
class ImageRejected(reason: String) : Exception(reason)

fun interface ImageProgress {
    operator fun invoke(bytes: Long)
    fun uploading(bytes: Long) = invoke(bytes)
    fun waitingForHost() {}
}

fun interface ImageStore {
    /** Borrow the stream until return. Report cumulative bytes and return only a committed path. */
    suspend fun store(image: OpenImage, copied: ImageProgress): ImagePath
}

/** Bound to the original input generation. False means the terminal declined the write. */
fun interface PasteTarget {
    fun submit(text: String): Boolean
}
