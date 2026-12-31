package dev.local.ghostterm.link

import dev.local.ghostterm.core.input.*
import dev.local.ghostterm.io.TransferChannel
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.linkError
import java.io.DataOutputStream
import java.io.IOException
import kotlinx.coroutines.*

/** One upload belongs to the paired host and the original shell generation. */
internal class GhostLinkImageStore(
    private val access: LinkAccess, private val host: Host, private val id: String, private val generation: String,
    private val cache: java.io.File? = null,
) : ImageStore {
    override suspend fun store(image: OpenImage, copied: ImageProgress): ImagePath {
        val ext = image.extension.lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "img"
        if (cache != null) return resumeImage(access, host, "$id:$generation", cache, image, ext, copied)
        val transfer = TransferChannel(io = access.io) { data, cancel ->
            access.call(host.ticket, LinkOp.Upload, "$id:$generation:$ext", data, cancel)
        }
        val reply = try {
            transfer.send { upload(image, it, copied) }
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            throw IOException("Image upload failed. Check the host and connection.", error)
        }
        return when (reply) {
            "full" -> throw ImageRejected("Host image folder full. Remove old images.")
            "rejected" -> throw ImageRejected("Host declined the image.")
            else -> ImagePath(reply)
        }
    }

    private suspend fun upload(image: OpenImage, output: DataOutputStream, progress: ImageProgress) {
        val buffer = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = runInterruptible { image.stream.read(buffer) }
            if (n < 0) break
            if (n == 0) continue
            total += n
            require(total <= 64L * 1024 * 1024) { "Paste an image up to 64 MiB." }
            output.writeInt(n)
            output.write(buffer, 0, n)
            progress.uploading(total)
        }
        require(total > 0) { "The pasted image is empty." }
        progress.waitingForHost()
        output.writeInt(0)
    }
}

// The Android provider can be a pipe. Stage once per attempt to identify the
// exact content before asking the host which verified prefix it already has.
private suspend fun resumeImage(
    access: LinkAccess, host: Host, shell: String, cache: java.io.File,
    image: OpenImage, extension: String, progress: ImageProgress,
): ImagePath {
    val file = java.io.File.createTempFile("image-", ".upload", cache)
    try {
        file.outputStream().use { out ->
            val buffer = ByteArray(65536)
            var bytes = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = runInterruptible { image.stream.read(buffer) }
                if (n < 0) break
                bytes += n
                require(bytes <= 64L * 1024 * 1024) { "Paste an image up to 64 MiB." }
                out.write(buffer, 0, n)
                progress(bytes)
            }
            require(bytes > 0) { "Empty image." }
        }
        val offer = access.call(host.ticket, LinkOp.FileInspect, "$file\n$extension")
        val size = file.length()
        val path = transferBytes(access, host, LinkOp.FileImage, "$file\n$shell\n$offer") {
            if (it == size) progress.waitingForHost() else progress.uploading(it)
        }
        return ImagePath(path)
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        if (error.linkError() == LinkError.Full) throw ImageRejected("Host full. Run ghostd images on host.")
        throw IOException("Paste the same image here to resume.")
    } finally {
        file.delete()
    }
}
