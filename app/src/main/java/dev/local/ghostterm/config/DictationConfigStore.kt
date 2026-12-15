package dev.local.ghostterm.config

import android.content.Context
import android.os.FileObserver
import dev.local.ghostterm.core.config.ConfigProblem
import dev.local.ghostterm.core.config.ConfigSeverity
import dev.local.ghostterm.core.config.DictationConfig
import dev.local.ghostterm.core.config.MAX_DICTATION_ALIASES
import dev.local.ghostterm.core.config.MAX_DICTATION_CONFIG_BYTES
import dev.local.ghostterm.core.config.formatDictationConfig
import dev.local.ghostterm.core.config.parseDictationConfig
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.DictationLanguage
import dev.local.ghostterm.core.dictation.dictationSingleLine
import dev.local.ghostterm.core.dictation.spokenPhrase
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The canonical dictation file, mounted in guests at `~/.config/ghost-terminal/app/dictation.toml`. */
internal const val DICTATION_CONFIG_FILE = "dictation.toml"

/** Resolved dictation config state: [active] always holds the last accepted config. */
internal data class DictationConfigState(
    val path: String,
    val active: DictationConfig,
    val valid: Boolean = true,
    val problems: List<ConfigProblem> = emptyList(),
)

/**
 * Watches `<filesDir>/config/dictation.toml` and keeps the last accepted language and aliases
 * active across invalid external edits (for example from an editor or `rsync`).
 */
internal class DictationConfigStore(
    context: Context,
    private val scope: CoroutineScope,
    root: File = File(context.filesDir, TERMINAL_CONFIG_DIR),
    seedConfig: () -> DictationConfig = { DictationConfig() },
) {
    val file: File = File(root, DICTATION_CONFIG_FILE)
    private val directory: File = file.parentFile ?: root
    private val lock = Any()
    private val reloadLock = Any()
    private var reloadJob: Job? = null
    private val stateFlow = MutableStateFlow(DictationConfigState(file.path, DictationConfig()))

    @Suppress("DEPRECATION")
    private val observer = object : FileObserver(
        directory.path,
        CREATE or MOVED_TO or CLOSE_WRITE or DELETE or MOVED_FROM,
    ) {
        override fun onEvent(event: Int, path: String?) {
            if (path == DICTATION_CONFIG_FILE) scheduleReload()
        }
    }

    init {
        directory.mkdirs()
        observer.startWatching()
        synchronized(lock) {
            if (!file.isFile) {
                val seeded = sanitizeSeed(seedConfig())
                writeAtomically(formatDictationConfig(seeded))
                stateFlow.value = DictationConfigState(file.path, seeded, valid = true)
            } else {
                reloadLocked()
            }
        }
    }

    fun observe(): StateFlow<DictationConfigState> = stateFlow.asStateFlow()

    fun current(): DictationConfig = stateFlow.value.active

    fun reload(): DictationConfigState = synchronized(lock) { reloadLocked() }

    fun setLanguage(language: DictationLanguage): DictationConfigState = synchronized(lock) {
        val next = stateFlow.value.active.copy(language = language)
        commitLocked(next)
    }

    fun saveAlias(original: String?, phrase: String, replacement: String): DictationConfigState = synchronized(lock) {
        val spoken = spokenPhrase(phrase)
        val inserted = replacement.dictationSingleLine().trim()
        require(spoken.length in 1..120 && inserted.length in 1..512) {
            "Enter a spoken phrase (up to 120 characters) and replacement (up to 512)."
        }
        val map = stateFlow.value.active.aliases.associateTo(linkedMapOf()) { it.phrase to it.replacement }
        if (original == null) {
            require(spoken !in map) { "An alias already uses that spoken phrase." }
            map[spoken] = inserted
        } else {
            check(original in map) { "This alias was removed." }
            if (spoken != original) require(spoken !in map) { "An alias already uses that spoken phrase." }
            map.remove(original)
            map[spoken] = inserted
        }
        val next = stateFlow.value.active.copy(
            aliases = map.entries.sortedBy { it.key }.map { DictationAlias(it.key, it.value) },
        )
        commitLocked(next)
    }

    fun deleteAlias(phrase: String): DictationConfigState = synchronized(lock) {
        val next = stateFlow.value.active.copy(
            aliases = stateFlow.value.active.aliases.filterNot { it.phrase == phrase },
        )
        commitLocked(next)
    }

    private fun commitLocked(config: DictationConfig): DictationConfigState {
        val text = formatDictationConfig(config)
        val checked = parseDictationConfig(text)
        require(checked.valid) {
            checked.errors.firstOrNull()?.message ?: "Dictation config is invalid."
        }
        writeAtomically(text)
        val updated = DictationConfigState(file.path, checked.config, valid = true, problems = checked.problems)
        stateFlow.value = updated
        return updated
    }

    private fun reloadLocked(): DictationConfigState {
        val previous = stateFlow.value.active
        if (!file.isFile) {
            val missing = DictationConfigState(
                file.path,
                previous,
                valid = false,
                problems = listOf(ConfigProblem(0, "dictation.toml is missing", ConfigSeverity.Error)),
            )
            stateFlow.value = missing
            return missing
        }
        if (file.length() > MAX_DICTATION_CONFIG_BYTES) {
            val oversized = DictationConfigState(
                file.path,
                previous,
                valid = false,
                problems = listOf(
                    ConfigProblem(
                        0,
                        "dictation.toml exceeds ${MAX_DICTATION_CONFIG_BYTES / 1024} KiB",
                        ConfigSeverity.Error,
                    ),
                ),
            )
            stateFlow.value = oversized
            return oversized
        }
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return stateFlow.value
        val parsed = parseDictationConfig(text)
        val updated = if (parsed.valid) {
            DictationConfigState(file.path, parsed.config, valid = true, problems = parsed.problems)
        } else {
            DictationConfigState(file.path, previous, valid = false, problems = parsed.problems)
        }
        stateFlow.value = updated
        return updated
    }

    private fun sanitizeSeed(raw: DictationConfig): DictationConfig {
        val deduped = linkedMapOf<String, String>()
        for (alias in raw.aliases) {
            val phrase = spokenPhrase(alias.phrase)
            val replacement = alias.replacement.dictationSingleLine().trim()
            if (phrase.length !in 1..120 || replacement.length !in 1..512) continue
            if (phrase !in deduped && deduped.size < MAX_DICTATION_ALIASES) {
                deduped[phrase] = replacement
            }
        }
        return raw.copy(
            aliases = deduped.entries.sortedBy { it.key }.map { DictationAlias(it.key, it.value) },
        )
    }

    private fun writeAtomically(text: String) {
        directory.mkdirs()
        val staged = File.createTempFile("dictation-", ".tmp", directory)
        try {
            staged.writeText(text, Charsets.UTF_8)
            Files.move(staged.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
    }

    private fun scheduleReload() {
        synchronized(reloadLock) {
            reloadJob?.cancel()
            reloadJob = scope.launch {
                // Editors and rsync replace the file atomically; settle briefly before reading.
                delay(150)
                runCatching { reload() }
            }
        }
    }
}
