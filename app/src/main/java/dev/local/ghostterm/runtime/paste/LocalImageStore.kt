package dev.local.ghostterm.runtime

import dev.local.ghostterm.async.monotonicMillis
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.input.ImagePath
import dev.local.ghostterm.core.input.ImageProgress
import dev.local.ghostterm.core.input.ImageStore
import dev.local.ghostterm.core.input.OpenImage
import java.io.BufferedOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

internal class LocalImageStore(
    files: File,
    private val environment: Environment,
    private val clock: () -> Long = ::monotonicMillis,
) : ImageStore {
    companion object {
        const val DIRECTORY = "pasted-images"
        const val GUEST_PATH = "/mnt/pasted-images"
        private const val LIMIT = 64L * 1024 * 1024
        private const val BUFFER_BYTES = 256 * 1024
        private const val PROGRESS_INTERVAL_MS = 50L
        private const val PROGRESS_BYTES = 1024L * 1024L
        private val EXTENSION_PATTERN = Regex("[a-zA-Z0-9]+")
    }

    private val folder = File(files, DIRECTORY)

    override suspend fun store(image: OpenImage, copied: ImageProgress): ImagePath {
        val extension = image.extension.takeIf { it.matches(EXTENSION_PATTERN) } ?: "img"
        folder.mkdirs()
        val part = File.createTempFile("paste-", ".$extension.part", folder)
        try {
            val file = File(folder, part.nameWithoutExtension)
            val path = ImagePath(if (environment == Environment.Android) file.absolutePath else "$GUEST_PATH/${file.name}")
            currentCoroutineContext().ensureActive()
            runInterruptible {
                BufferedOutputStream(part.outputStream(), BUFFER_BYTES).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var total = 0L
                    var lastReportedBytes = -1L
                    var lastReportedAtMs = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val count = image.stream.read(buffer)
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        require(total <= LIMIT) { "Paste an image up to 64 MiB." }
                        output.write(buffer, 0, count)
                        val now = clock()
                        if (
                            lastReportedBytes < 0L ||
                            (total - lastReportedBytes) >= PROGRESS_BYTES ||
                            (now - lastReportedAtMs) >= PROGRESS_INTERVAL_MS
                        ) {
                            lastReportedBytes = total
                            lastReportedAtMs = now
                            copied(total)
                            if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        }
                    }
                    require(total > 0) { "The pasted image is empty." }
                    if (lastReportedBytes != total) {
                        copied(total)
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            Files.move(part.toPath(), file.toPath(), ATOMIC_MOVE)
            return path
        } finally {
            part.delete()
        }
    }
}
