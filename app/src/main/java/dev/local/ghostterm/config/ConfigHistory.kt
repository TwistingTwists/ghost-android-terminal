package dev.local.ghostterm.config

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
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
    private var cacheValid = false
    private var cachedStamp: FileTime? = null
    private var cachedVersions: List<ConfigVersion> = emptyList()

    @Synchronized
    fun versions(): List<ConfigVersion> {
        val stamp = directoryStamp()
        if (cacheValid && stamp == cachedStamp) return cachedVersions
        val loaded = files()
            .mapNotNull { file ->
                val savedAt = file.savedAt()
                runCatching { ConfigVersion(file.name, savedAt, file.readText()) }.getOrNull()
            }
            .sortedWith(compareByDescending<ConfigVersion> { it.savedAt }.thenByDescending { it.id })
        cachedVersions = loaded
        cachedStamp = stamp
        cacheValid = true
        return loaded
    }

    /** Saves [text] unless it is already the newest version. Returns whether a file was written. */
    @Synchronized
    fun record(text: String, at: Long = System.currentTimeMillis()): Boolean {
        val current = versions()
        val newest = current.firstOrNull()
        if (newest != null && newest.text == text) return false
        directory.mkdirs()
        val hash = hash(text)
        val existing = current.firstOrNull { it.hashName() == hash }
        // A clock that stands still must not let a new snapshot tie with the newest one; the
        // recovery order is what makes "the defaults accepted last" win over an older file.
        val newestAt = newest?.savedAt
        val stamp = if (newestAt != null && at <= newestAt) newestAt + 1 else at
        val name = "$stamp-$hash.toml"
        try {
            write(File(directory, name), text)
        } catch (failure: Exception) {
            cacheValid = false
            throw failure
        }
        if (existing != null && existing.id != name) File(directory, existing.id).delete()
        val updated = buildList(current.size + 1) {
            add(ConfigVersion(name, stamp, text))
            for (item in current) {
                if (existing == null || item.id != existing.id) add(item)
            }
        }
        cachedVersions = if (updated.size > LIMIT) {
            for (index in LIMIT until updated.size) File(directory, updated[index].id).delete()
            updated.subList(0, LIMIT)
        } else {
            updated
        }
        cachedStamp = directoryStamp()
        cacheValid = true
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

    private fun directoryStamp(): FileTime? =
        if (!directory.isDirectory) null
        else runCatching { Files.getLastModifiedTime(directory.toPath()) }.getOrNull()

    private fun files(): List<File> =
        directory.listFiles { file -> file.isFile && file.name.endsWith(".toml") }?.toList().orEmpty()

    private fun File.savedAt(): Long =
        name.substringBefore('-').toLongOrNull() ?: lastModified()

    private fun ConfigVersion.hashName(): String = id.substringAfter('-').removeSuffix(".toml")

    private fun hash(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        val chars = CharArray(16)
        for (i in 0 until 8) {
            val value = digest[i].toInt() and 0xff
            chars[i * 2] = HEX_DIGITS[value ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[value and 0x0f]
        }
        return String(chars)
    }

    companion object {
        const val LIMIT = 10
        private val HEX_DIGITS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
        )
    }
}
