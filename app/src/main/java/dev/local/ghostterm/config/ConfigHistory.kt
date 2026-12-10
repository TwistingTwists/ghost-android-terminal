package dev.local.ghostterm.config

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** One good version of the file, kept so Reset and a rollback have somewhere to go back to. */
internal data class ConfigVersion(
    val id: String,
    val savedAt: Long,
    val text: String,
)

/**
 * The app's copy history: the last [LIMIT] distinct good versions of the config file.
 *
 * Entries are plain `.toml` files named `<epochMillis>-<contentHash>.toml`, so nothing here needs a
 * parser, an index or a dependency. Distinctness is by content hash: re-saving the version that is
 * already newest is a no-op, and re-saving an older one refreshes it to the front instead of
 * keeping a duplicate. The current live file is not part of the directory.
 */
internal class ConfigHistory(private val directory: File) {
    fun versions(): List<ConfigVersion> = files()
        .mapNotNull { file ->
            val savedAt = file.savedAt()
            runCatching { ConfigVersion(file.name, savedAt, file.readText()) }.getOrNull()
        }
        .sortedWith(compareByDescending<ConfigVersion> { it.savedAt }.thenByDescending { it.id })

    /** Saves [text] unless it is already the newest version. Returns whether a file was written. */
    fun record(text: String, at: Long = System.currentTimeMillis()): Boolean {
        directory.mkdirs()
        val hash = hash(text)
        val versions = files()
        val newest = versions.maxWithOrNull(compareBy<File> { it.savedAt() }.thenBy { it.name })
        if (newest != null && runCatching { newest.readText() }.getOrNull() == text) return false
        versions.firstOrNull { it.hashName() == hash }?.delete()
        // A clock that stands still must not let a new snapshot tie with the newest one; the
        // recovery order is what makes "the defaults accepted last" win over an older file.
        val newestAt = newest?.savedAt()
        val stamp = if (newestAt != null && at <= newestAt) newestAt + 1 else at
        write(File(directory, "$stamp-$hash.toml"), text)
        prune()
        return true
    }

    /**
     * Writes a snapshot beside its final name, fsyncs it and renames it in. A crash leaves either
     * the old shelf or a complete new snapshot, never a half-written file that looks like one.
     */
    private fun write(target: File, text: String) {
        val temporary = File(directory, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(text.toByteArray())
                stream.flush()
                stream.fd.sync()
            }
            try {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            syncDirectory()
        } finally {
            temporary.delete()
        }
    }

    private fun syncDirectory() {
        try {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Best-effort, as in ConfigFiles: the rename is still atomic without it.
        }
    }

    private fun prune() {
        files()
            .sortedByDescending { it.savedAt() }
            .drop(LIMIT)
            .forEach { it.delete() }
    }

    private fun files(): List<File> =
        directory.listFiles { file -> file.isFile && file.name.endsWith(".toml") }?.toList().orEmpty()

    private fun File.savedAt(): Long =
        name.substringBefore('-').toLongOrNull() ?: lastModified()

    private fun File.hashName(): String = name.substringAfter('-').removeSuffix(".toml")

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(16)

    companion object {
        const val LIMIT = 10
    }
}
