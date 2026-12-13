package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.input.ImagePath
import dev.local.ghostterm.core.input.ImageProgress
import dev.local.ghostterm.core.input.ImageStore
import dev.local.ghostterm.core.input.OpenImage
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

internal class LocalImageStore(files: File, private val environment: Environment) : ImageStore {
    companion object {
        const val DIRECTORY = "pasted-images"
        const val GUEST_PATH = "/mnt/pasted-images"
        private const val LIMIT = 64L * 1024 * 1024
    }

    private val folder = File(files, DIRECTORY)

    override suspend fun store(image: OpenImage, copied: ImageProgress): ImagePath {
        val extension = image.extension.takeIf { it.matches(Regex("[a-zA-Z0-9]+")) } ?: "img"
        folder.mkdirs()
        val part = File.createTempFile("paste-", ".$extension.part", folder)
        try {
            val file = File(folder, part.nameWithoutExtension)
            val path = ImagePath(if (environment == Environment.Android) file.absolutePath else "$GUEST_PATH/${file.name}")
            part.outputStream().use { output ->
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = runInterruptible { image.stream.read(buffer) }
                    currentCoroutineContext().ensureActive()
                    if (count < 0) break
                    total += count
                    require(total <= LIMIT) { "Paste an image up to 64 MiB." }
                    output.write(buffer, 0, count)
                    copied(total)
                }
                require(total > 0) { "The pasted image is empty." }
            }
            currentCoroutineContext().ensureActive()
            Files.move(part.toPath(), file.toPath(), ATOMIC_MOVE)
            return path
        } finally {
            part.delete()
        }
    }
}
