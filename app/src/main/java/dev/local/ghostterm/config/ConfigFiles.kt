package dev.local.ghostterm.config

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * What one read of the canonical file produced.
 *
 * A failure while the file still exists is [Failed], not [Missing]: the app keeps its last
 * accepted settings and never writes over bytes it could not read.
 */
internal sealed interface ConfigReadResult {
    data class Text(val text: String) : ConfigReadResult
    data object Missing : ConfigReadResult
    data class Failed(val failure: Exception) : ConfigReadResult
}

/** Classifies a read without touching policy, so the no-overwrite rule is unit-tested. */
internal fun readConfigFile(read: () -> String, exists: () -> Boolean): ConfigReadResult = try {
    ConfigReadResult.Text(read())
} catch (failure: Exception) {
    if (exists()) ConfigReadResult.Failed(failure) else ConfigReadResult.Missing
}

/**
 * The canonical file on disk: one reader and one atomic replace, with no Android dependency.
 *
 * Every writer — the app's import, reset and rollback, `config.set`, and a successful validation
 * handoff — goes through [replace]. It writes and fsyncs a copy beside the target, then renames
 * over it, so a reader sees the old file or the new one and never half of each. The directory
 * fsync is best-effort: not every filesystem lets a directory be opened, and the rename is still
 * atomic when it cannot be.
 */
internal open class ConfigFiles(val file: File) {
    private val directory: File =
        file.parentFile ?: throw IllegalArgumentException("${file.path} has no parent directory")

    open fun read(): ConfigReadResult = readConfigFile({ file.readText() }, { file.exists() })

    open fun replace(text: String) {
        directory.mkdirs()
        val temporary = File(directory, ".${file.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(text.toByteArray())
                stream.flush()
                stream.fd.sync()
            }
            move(temporary, file)
            syncDirectory()
        } finally {
            temporary.delete()
        }
    }

    private fun move(from: File, to: File) {
        try {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun syncDirectory() {
        try {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Some filesystems refuse to open a directory for reading; the rename already stands.
        }
    }
}
