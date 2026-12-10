package dev.local.ghostterm.config

import java.io.File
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
        File(directory, "$at-$hash.toml").writeText(text)
        prune()
        return true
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
