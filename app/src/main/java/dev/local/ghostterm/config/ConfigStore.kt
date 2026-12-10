package dev.local.ghostterm.config

import android.content.Context
import android.net.Uri
import android.os.FileObserver
import androidx.core.content.FileProvider
import dev.local.ghostterm.core.config.ConfigProblem
import dev.local.ghostterm.core.config.TerminalConfig
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The canonical file, handed to the guest as `~/.config/ghost-terminal/terminal.toml`. */
internal const val TERMINAL_CONFIG_FILE = "terminal.toml"

/** The canonical directory. The guest binds this directory, not the file, to survive replacement. */
internal const val TERMINAL_CONFIG_DIR = "config"

/** Where the app keeps its own copies. Outside the bound directory so the guest cannot edit them. */
private const val CONFIG_HISTORY_DIR = "config-history"

/**
 * What one read of the canonical file produced.
 *
 * A failure while the file still exists is [Failed], not [Missing]: the app keeps its last good
 * configuration and never writes over bytes it could not read.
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

/** Everything the UI and the control API need to describe the file as it is right now. */
internal data class ConfigState(
    val path: String,
    val text: String,
    val config: TerminalConfig,
    val problems: List<ConfigProblem>,
    val history: List<ConfigVersion>,
) {
    val fatal: Boolean get() = problems.any { it.fatal }
    val errors: List<ConfigProblem> get() = problems.filter { it.fatal }
    val warnings: List<ConfigProblem> get() = problems.filterNot { it.fatal }
}

/**
 * The one owner of `filesDir/config/terminal.toml`.
 *
 * The canonical path is fixed by `docs/config.md`. The app creates the file before any session can
 * start, watches its *directory* so an editor, an import, `config.set` or the guest replacing the
 * file by rename is seen as one change, and keeps the last [ConfigHistory.LIMIT] distinct good
 * versions for Reset and rollback. All writes are atomic renames, so a reader never sees a half
 * written file.
 */
internal class ConfigStore(
    private val context: Context,
    private val scope: CoroutineScope,
    private val codec: ConfigCodec = CoreConfigCodec,
    root: File = File(context.filesDir, TERMINAL_CONFIG_DIR),
    private val historyStore: ConfigHistory = ConfigHistory(File(context.filesDir, CONFIG_HISTORY_DIR)),
) {
    val file = File(root, TERMINAL_CONFIG_FILE)
    private val directory = file.parentFile ?: root
    private val mutableState = MutableStateFlow(
        ConfigState(file.absolutePath, "", TerminalConfig(), emptyList(), emptyList()),
    )
    private var reloadJob: Job? = null
    private val reloadLock = Any()

    @Suppress("DEPRECATION")
    private val observer = object : FileObserver(
        directory.path,
        CREATE or MOVED_TO or CLOSE_WRITE or DELETE or MOVED_FROM,
    ) {
        override fun onEvent(event: Int, path: String?) {
            if (path == TERMINAL_CONFIG_FILE) scheduleReload()
        }
    }

    init {
        directory.mkdirs()
        if (!file.exists()) replaceFile(codec.defaultText())
        // The first good version is what Reset and a later rollback go back to. A failed read is
        // not a version: it leaves the shelf alone until the watcher sees a readable file.
        val first = reload()
        if (!first.fatal && !first.readFailure && first.text.isNotEmpty()) historyStore.record(first.text)
        publish()
        observer.startWatching()
    }

    fun observe(): StateFlow<ConfigState> = mutableState.asStateFlow()

    fun state(): ConfigState = mutableState.value

    /** Reads the file again. Called by the watcher and by the screen's Reload action. */
    @Synchronized
    fun reload(): ConfigState = when (val outcome = readFile()) {
        is ConfigReadResult.Text -> apply(outcome.text, recordVersion = true)
        ConfigReadResult.Missing -> {
            // Only a missing file is recreated. A file that exists but cannot be read is never
            // overwritten: that is the user's bytes, and a transient read error must not lose them.
            val defaults = codec.defaultText()
            runCatching { replaceFile(defaults) }
            apply(defaults, recordVersion = false)
        }
        is ConfigReadResult.Failed -> keepLastGood(outcome.failure)
    }

    /**
     * Sets one dotted key to a TOML value literal, writes the file and returns the new state.
     * Fatal problems in the rewritten text abort before anything is written.
     */
    @Synchronized
    fun set(key: String, valueLiteral: String): ConfigState {
        require(isSettableKey(key)) { "config.set cannot write \"$key\"." }
        val current = readCurrent()
        val updated = codec.update(current, key, valueLiteral)
        val fatal = codec.load(updated).problems.firstOrNull { it.fatal }
        if (fatal != null) throw IllegalArgumentException(fatal.describe())
        if (updated != current) {
            recordCurrent(current)
            replaceFile(updated)
        }
        return apply(updated, recordVersion = true)
    }

    /** Writes the defaults, keeping the current file in the history first. */
    @Synchronized
    fun reset(): ConfigState {
        recordCurrent(readCurrent())
        replaceFile(codec.defaultText())
        return reload()
    }

    /** Restores a saved version, keeping the current file in the history first. */
    @Synchronized
    fun rollback(version: ConfigVersion): ConfigState {
        recordCurrent(readCurrent())
        replaceFile(version.text)
        return reload()
    }

    /**
     * Replaces the file with an imported copy after checking it for fatal problems. A bad import
     * leaves the current file untouched. Non-fatal warnings are kept and shown.
     */
    @Synchronized
    fun importText(text: String): ConfigState {
        val fatal = codec.load(text).problems.firstOrNull { it.fatal }
        if (fatal != null) throw IllegalArgumentException("Import rejected. ${fatal.describe()}")
        recordCurrent(readCurrent())
        replaceFile(text)
        return reload()
    }

    /** Reads a copy picked through the system file picker, then imports it. */
    @Synchronized
    fun importFrom(uri: Uri): ConfigState = importText(readDocument(uri))

    fun exportTo(uri: Uri) {
        val bytes = state().text.toByteArray()
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalArgumentException("The chosen file could not be opened.")
        stream.use { it.write(bytes) }
    }

    /** A content URI for the editor and share sheets. The provider is declared in the manifest. */
    fun shareUri(): Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)

    private fun readDocument(uri: Uri): String {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("The chosen file could not be opened.")
        return stream.use { it.bufferedReader().readText() }
    }

    private fun readCurrent(): String = when (val outcome = readFile()) {
        is ConfigReadResult.Text -> outcome.text
        ConfigReadResult.Missing -> codec.defaultText()
        // A file we cannot read is left exactly as it is; the caller aborts before writing.
        is ConfigReadResult.Failed -> throw IllegalStateException(
            "The config file could not be read: ${outcome.failure.message ?: "unknown error"}",
            outcome.failure,
        )
    }

    /**
     * A read that fails because the file is gone is [ConfigReadResult.Missing]; a read that fails
     * while the file still exists (locked, permission, encoding) is [ConfigReadResult.Failed] and
     * must not trigger a write.
     */
    private fun readFile(): ConfigReadResult = readConfigFile({ file.readText() }, { file.exists() })

    /** Publishes a read problem without touching the file or the last good configuration. */
    private fun keepLastGood(failure: Exception): ConfigState {
        val current = mutableState.value
        val problem = ConfigProblem(
            line = 0,
            message = "Could not read ${file.name}: ${failure.message ?: "unknown error"}. " +
                "Keeping the last good configuration.",
            fatal = false,
        )
        val readProblem = "Could not read ${file.name}:"
        val next = current.copy(
            problems = current.problems.filterNot { it.message.startsWith(readProblem) } + problem,
        )
        mutableState.value = next
        return next
    }

    private val ConfigState.readFailure: Boolean
        get() = problems.any { it.line == 0 && it.message.startsWith("Could not read ${file.name}:") }

    @Synchronized
    private fun apply(text: String, recordVersion: Boolean): ConfigState {
        val result = codec.load(text)
        val fatal = result.problems.any { it.fatal }
        if (recordVersion && !fatal) historyStore.record(text)
        val next = ConfigState(
            path = file.absolutePath,
            text = text,
            config = result.config,
            problems = result.problems,
            history = historyStore.versions(),
        )
        mutableState.value = next
        return next
    }

    private fun publish() {
        mutableState.value = mutableState.value.copy(history = historyStore.versions())
    }

    private fun recordCurrent(text: String) {
        if (codec.load(text).problems.none { it.fatal }) historyStore.record(text)
    }

    private fun replaceFile(text: String) {
        directory.mkdirs()
        // Write and fsync beside the target, then move over it. The move is the one strict atomic
        // step: a reader sees the old file or the new one, never a half written one, and the
        // watcher hears a single MOVED_TO instead of a stream of writes.
        val temporary = File(directory, ".$TERMINAL_CONFIG_FILE.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(text.toByteArray())
                stream.flush()
                stream.fd.sync()
            }
            try {
                Files.move(
                    temporary.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
    }

    private fun scheduleReload() {
        synchronized(reloadLock) {
            reloadJob?.cancel()
            reloadJob = scope.launch {
                // Editors replace the file a few times in a row; settle before reading.
                delay(150)
                runCatching { reload() }
            }
        }
    }

    /** `version` and the `[bar]` keys the contract lets a caller set. `bar.custom` is not one. */
    private fun isSettableKey(key: String): Boolean =
        key == "version" ||
            key in SETTABLE_BAR_KEYS ||
            key.startsWith("bar.labels.")

    private fun ConfigProblem.describe(): String =
        if (line > 0) "Line $line: $message" else message

    companion object {
        private val SETTABLE_BAR_KEYS = setOf(
            "bar.visible",
            "bar.fullscreen",
            "bar.reveal_on_tap",
            "bar.keys",
            "bar.expanded_row",
            "bar.expanded_keys",
            "bar.pin_modifiers",
        )
    }
}
