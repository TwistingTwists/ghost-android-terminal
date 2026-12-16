package dev.local.ghostterm.io

import dev.local.ghostterm.core.httpConnection
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/** Only a complete, size- and digest-checked file passes to the caller. */
internal class VerifiedCopy(val bytes: Long, private val sha256: String) {
    sealed interface Source {
        class Https(val url: String) : Source
        class Local(val open: () -> InputStream) : Source
    }

    /**
     * Stage into a fresh file on the caller's IO dispatcher. The source always closes.
     * Ownership of [target] passes to the caller on success. Existing files are never replaced.
     */
    suspend fun stage(source: Source, target: File, progress: (Long) -> Unit = {}) {
        val context = currentCoroutineContext()
        context.ensureActive()
        check(target.createNewFile()) { "The staging file already exists." }
        var verified = false
        try {
            runInterruptible {
                source.read { input ->
                    val hash = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(65_536)
                    var copied = 0L
                    var reported = 0L
                    target.outputStream().use { output ->
                        while (true) {
                            context.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            context.ensureActive()
                            check(count <= bytes - copied) { "File exceeds the expected size." }
                            output.write(buffer, 0, count)
                            hash.update(buffer, 0, count)
                            copied += count
                            if (copied - reported >= 1024 * 1024) {
                                progress(copied)
                                reported = copied
                            }
                        }
                    }
                    val digest = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    check(copied == bytes && digest == sha256) { "File failed verification." }
                }
            }
            context.ensureActive()
            verified = true
        } finally {
            if (!verified) target.delete()
        }
    }

    private inline fun Source.read(consume: (InputStream) -> Unit) {
        when (this) {
            is Source.Local -> open().use(consume)
            is Source.Https -> {
                val connection = httpConnection(url)
                try {
                    check(connection.url.protocol == "https") { "Download requires HTTPS." }
                    connection.connectTimeout = 15_000
                    connection.readTimeout = 15_000
                    val status = connection.responseCode
                    check(status == 200) { "Download returned HTTP $status." }
                    check(connection.url.protocol == "https") { "Download requires HTTPS." }
                    connection.inputStream.use(consume)
                } finally {
                    connection.disconnect()
                }
            }
        }
    }
}
