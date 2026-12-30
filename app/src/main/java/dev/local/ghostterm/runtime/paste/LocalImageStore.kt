package dev.local.ghostterm.runtime

import dev.local.ghostterm.async.monotonicMillis
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.input.ImagePath
import dev.local.ghostterm.core.input.ImageProgress
import dev.local.ghostterm.core.input.ImageStore
import dev.local.ghostterm.core.input.OpenImage
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

internal const val STALE_PART_AGE_MS = 60L * 60L * 1000L

/**
 * Deletes abandoned `paste-*.part` staging files older than [maxAgeMs] without following symlinks
 * or disturbing active concurrent uploads.
 */
internal fun sweepStalePartFiles(
    folder: File,
    nowMs: Long = System.currentTimeMillis(),
    maxAgeMs: Long = STALE_PART_AGE_MS,
): Int {
    val dirPath = folder.toPath()
    if (!Files.isDirectory(dirPath)) return 0
    var removed = 0
    try {
        Files.newDirectoryStream(dirPath).use { stream ->
            for (entry in stream) {
                val name = entry.fileName?.toString() ?: continue
                if (!name.startsWith("paste-") || !name.endsWith(".part")) continue
                val attrs = try {
                    Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: IOException) {
                    continue
                }
                if (!attrs.isRegularFile) continue
                if (nowMs - attrs.lastModifiedTime().toMillis() >= maxAgeMs) {
                    if (runCatching { Files.deleteIfExists(entry) }.getOrDefault(false)) removed++
                }
            }
        }
    } catch (_: IOException) {
        return removed
    } catch (_: DirectoryIteratorException) {
        return removed
    }
    return removed
}

internal class LocalImageStore(
    files: File,
    private val environment: Environment,
    private val clock: () -> Long = ::monotonicMillis,
    private val wallClock: () -> Long = System::currentTimeMillis,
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
    @Volatile private var sweptAtMonoMs = Long.MIN_VALUE

    override suspend fun store(image: OpenImage, copied: ImageProgress): ImagePath {
        val extension = image.extension.takeIf { it.matches(EXTENSION_PATTERN) } ?: "img"
        folder.mkdirs()
        maybeSweepStaleParts()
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

    private fun maybeSweepStaleParts() {
        val monoNow = clock()
        val last = sweptAtMonoMs
        if (last != Long.MIN_VALUE && monoNow - last < STALE_PART_AGE_MS) return
        sweptAtMonoMs = monoNow
        sweepStalePartFiles(folder, nowMs = wallClock(), maxAgeMs = STALE_PART_AGE_MS)
    }
}
