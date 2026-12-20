package dev.local.ghostterm.io

import dev.local.ghostterm.core.httpConnection
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/** Only a complete, size- and digest-checked file passes to the caller. */
internal class VerifiedCopy(val bytes: Long, private val sha256: String) {
    sealed interface Source {
        class Https(
            val url: String,
            val partial: File,
            val connect: (String) -> HttpURLConnection = ::httpConnection,
        ) : Source
        class Local(val open: () -> InputStream) : Source
    }

    /**
     * Stage into a fresh file on the caller's IO dispatcher. Existing targets are never replaced.
     * Only an interrupted HTTPS prefix can outlive a failed attempt. Its owner must serialize
     * retries and keep it separate from the activation directory.
     *
     *     Fresh -> Receiving -> Verifying -> Ready
     *                |   ^          |
     *                v   |          +--[wrong digest]--> Deleted
     *               Partial
     */
    suspend fun stage(source: Source, target: File, progress: (Long) -> Unit = {}) {
        val context = currentCoroutineContext()
        context.ensureActive()
        check(target.createNewFile()) { "The staging file already exists." }
        val partial = (source as? Source.Https)?.partial
        val work = partial ?: target
        var verified = false
        var corruptPartial = false
        try {
            runInterruptible {
                val buffer = ByteArray(65_536)
                val offset = work.length().takeIf { it in 1 until bytes } ?: 0L
                source.read(offset) { input, start ->
                    var copied = start
                    var reported = start
                    if (start > 0) progress(start)
                    FileOutputStream(work, start > 0).use { output ->
                        while (true) {
                            context.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            context.ensureActive()
                            if (count > bytes - copied) {
                                corruptPartial = true
                                error("File exceeds the expected size.")
                            }
                            output.write(buffer, 0, count)
                            copied += count
                            if (copied - reported >= 1024 * 1024 || copied == bytes) {
                                progress(copied)
                                reported = copied
                            }
                        }
                    }
                    check(copied == bytes) {
                        if (partial == null) "File failed verification." else "Download interrupted. Retry to resume."
                    }
                }

                // Verify the complete on-disk file, including any prefix from a previous process.
                val hash = MessageDigest.getInstance("SHA-256")
                work.inputStream().use { input ->
                    while (true) {
                        context.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        hash.update(buffer, 0, count)
                    }
                }
                val digest = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                check(work.length() == bytes && digest == sha256) { "File failed verification." }
                if (partial != null) check(partial.renameTo(target)) { "Could not stage download." }
            }
            context.ensureActive()
            verified = true
        } finally {
            if (!verified) {
                target.delete()
                if (partial != null && (corruptPartial || partial.length() !in 1 until bytes)) partial.delete()
            }
        }
    }

    private inline fun Source.read(offset: Long, consume: (InputStream, Long) -> Unit) {
        when (this) {
            is Source.Local -> open().use { consume(it, 0) }
            is Source.Https -> {
                val connection = connect(url)
                try {
                    check(connection.url.protocol == "https") { "Download requires HTTPS." }
                    connection.connectTimeout = 15_000
                    connection.readTimeout = 15_000
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
                    val status = connection.responseCode
                    check(connection.url.protocol == "https") { "Download requires HTTPS." }
                    val start = when (status) {
                        200 -> 0L
                        206 -> {
                            val range = connection.getHeaderField("Content-Range")
                            check(offset > 0 && range == "bytes $offset-${bytes - 1}/$bytes") {
                                partial.delete()
                                "Unexpected download range. Retry to restart."
                            }
                            offset
                        }
                        else -> {
                            if (status == 416) partial.delete()
                            error("Download returned HTTP $status.")
                        }
                    }
                    connection.inputStream.use { consume(it, start) }
                } finally {
                    connection.disconnect()
                }
            }
        }
    }
}
