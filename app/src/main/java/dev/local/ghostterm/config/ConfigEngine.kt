package dev.local.ghostterm.config

import dev.local.ghostterm.core.config.ConfigProblem
import dev.local.ghostterm.core.config.ConfigResult
import dev.local.ghostterm.core.config.ConfigSeverity
import dev.local.ghostterm.core.config.DEVICE_NAMES_SECTION
import dev.local.ghostterm.core.config.DeviceNameValidation
import dev.local.ghostterm.core.config.DevicesConfig
import dev.local.ghostterm.core.config.describe
import dev.local.ghostterm.core.config.quoteTomlStringLiteral
import dev.local.ghostterm.core.config.validateDeviceId
import dev.local.ghostterm.core.config.validateDeviceName
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns the canonical file and the settings the bar is using, with no Android dependency.
 *
 * The rule is validate-before-activate: a candidate text is activated only when `core` reports
 * [ConfigResult.valid]. A rejected live edit leaves the bytes on disk alone and keeps the newest
 * accepted snapshot active; only a rejection with nothing ever accepted falls back to the built-in
 * defaults. Accepted snapshots are recorded in [ConfigHistory], so a process restart that finds a
 * rejected file recovers the newest accepted snapshot instead of defaults.
 *
 * There is one parser (the [ConfigCodec] validator), one activation policy here, and one atomic
 * file replace ([ConfigFiles]). Import, `config.set`, reset, rollback and the live-file reload all
 * run through the same [adopt] path.
 */
internal class ConfigEngine(
    private val files: ConfigFiles,
    private val codec: ConfigCodec,
    private val historyStore: ConfigHistory,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val file: File get() = files.file

    private val mutableState = MutableStateFlow(
        ConfigState(
            path = files.file.absolutePath,
            text = "",
            activation = ConfigActivation.Defaults,
            problems = emptyList(),
            history = historyStore.versions(),
        ),
    )

    private val mutableDeviceNames = MutableStateFlow(DevicesConfig())

    fun observe(): StateFlow<ConfigState> = mutableState.asStateFlow()

    /** Synchronously updated beside [observe] so device-name reads never lag behind writes. */
    fun observeDeviceNames(): StateFlow<DevicesConfig> = mutableDeviceNames.asStateFlow()

    fun state(): ConfigState = mutableState.value

    /**
     * Reads the file for the first time. The caller registers its watcher before this, so an edit
     * that lands between construction and the first read still schedules another reload.
     */
    @Synchronized
    fun start(): ConfigState = reload()

    /** Reads the file again and activates it only when it validates. */
    @Synchronized
    fun reload(): ConfigState = when (val outcome = files.read()) {
        is ConfigReadResult.Text -> adopt(outcome.text)
        ConfigReadResult.Missing -> {
            // Only a missing file is recreated. A file that exists but cannot be read is never
            // overwritten: that is the user's bytes, and a transient error must not lose them.
            // The rebuilt defaults are themselves accepted, so a later malformed edit recovers
            // the defaults this run accepted, not an older customization from the history.
            val defaults = codec.defaultText()
            try {
                files.replace(defaults)
                adopt(defaults)
            } catch (failure: Exception) {
                // A failed defaults write cannot be recovered from the shelf: the user deleted the
                // file in this run, so keep exactly what was active and say why.
                keepActive(failure, action = "create", recoverFromHistory = false)
            }
        }
        is ConfigReadResult.Failed -> keepActive(outcome.failure, action = "read", recoverFromHistory = true)
    }

    /**
     * Sets one dotted key to a TOML value literal. The patched text is validated before anything
     * is written, so a bad value leaves the file, the active settings and the history untouched.
     */
    @Synchronized
    fun set(key: String, valueLiteral: String): ConfigState {
        require(isSettableKey(key)) { "config.set cannot write \"$key\"." }
        val current = readCurrent()
        val updated = if (key.startsWith(DEVICE_NAMES_KEY_PREFIX)) {
            val deviceId = requireNotNull(validateDeviceId(key.removePrefix(DEVICE_NAMES_KEY_PREFIX))) {
                "config.set cannot write \"$key\"."
            }
            val trimmedLiteral = valueLiteral.trim()
            if (trimmedLiteral.isEmpty() || trimmedLiteral == "\"\"" || trimmedLiteral == "''") {
                codec.removeEntry(current, DEVICE_NAMES_SECTION, deviceId)
            } else {
                codec.updateEntry(current, DEVICE_NAMES_SECTION, deviceId, valueLiteral)
            }
        } else {
            codec.update(current, key, valueLiteral)
        }
        return commitPatched(current, updated)
    }

    /**
     * Sets or clears a local display name for [deviceId] under `[devices.names]`.
     * Passing null or a blank string removes the override so the device falls back to its default
     * name. Any malformed `terminal.toml` on disk is preserved and rejected before writing.
     */
    @Synchronized
    fun setDeviceName(deviceId: String, name: String?): ConfigState {
        val id = validateDeviceId(deviceId)
            ?: throw IllegalArgumentException("Device ID must not be blank or contain control characters.")
        val current = readCurrent()
        val clearing = name == null || (name.none { it.isISOControl() } && name.trim().isEmpty())
        val updated = if (clearing) {
            codec.removeEntry(current, DEVICE_NAMES_SECTION, id)
        } else {
            val normalized = when (val check = validateDeviceName(name)) {
                is DeviceNameValidation.Valid -> check.normalized
                is DeviceNameValidation.Invalid ->
                    throw IllegalArgumentException("Device name ${check.reason}.")
            }
            codec.updateEntry(current, DEVICE_NAMES_SECTION, id, quoteTomlStringLiteral(normalized))
        }
        return commitPatched(current, updated)
    }

    private fun commitPatched(current: String, updated: String): ConfigState {
        val result = codec.validate(updated)
        if (!result.valid) throw result.rejection("The change was rejected")
        if (updated != current) {
            recordCurrent(current)
            files.replace(updated)
        }
        return adopt(updated, result)
    }

    /** Writes the defaults, keeping the current accepted file in the history first. */
    @Synchronized
    fun reset(): ConfigState {
        recordCurrent(readCurrent())
        val defaults = codec.defaultText()
        files.replace(defaults)
        return adopt(defaults)
    }

    /** Restores a saved version after validating it, keeping the current file first. */
    @Synchronized
    fun rollback(version: ConfigVersion): ConfigState {
        val result = codec.validate(version.text)
        if (!result.valid) throw result.rejection("That saved version cannot be activated")
        recordCurrent(readCurrent())
        files.replace(version.text)
        return adopt(version.text, result)
    }

    /**
     * Replaces the file with an imported copy after validating it. A bad import leaves the current
     * file, the active settings and the history untouched. Warnings are kept and shown.
     */
    @Synchronized
    fun importText(text: String): ConfigState {
        val result = codec.validate(text)
        if (!result.valid) throw result.rejection("Import rejected")
        recordCurrent(readCurrent())
        files.replace(text)
        return adopt(text, result)
    }

    /**
     * Validates a staged candidate, or the file when [text] is null, without changing the file,
     * the active settings or the accepted history. This is what `config.validate` answers.
     */
    @Synchronized
    fun validate(text: String? = null): ConfigValidation {
        val candidate = text ?: when (val outcome = files.read()) {
            is ConfigReadResult.Text -> outcome.text
            is ConfigReadResult.Missing -> codec.defaultText()
            is ConfigReadResult.Failed -> return ConfigValidation(
                path = files.file.absolutePath,
                valid = false,
                problems = listOf(readProblem(outcome.failure, action = "read", ConfigSeverity.Error)),
                active = mutableState.value.activation,
            )
        }
        val result = codec.validate(candidate)
        return ConfigValidation(
            path = files.file.absolutePath,
            valid = result.valid,
            problems = result.problems,
            active = mutableState.value.activation,
        )
    }

    private fun adopt(text: String, validated: ConfigResult? = null): ConfigState {
        if (validated == null) {
            val current = mutableState.value
            val active = current.activation
            if (active is ConfigActivation.Active && active.text == text && active.acceptedAt != null) {
                val versions = historyStore.versions()
                if (versions.firstOrNull()?.text == text) {
                    if (current.history == versions && current.text == text) return current
                    return publish(text = text, activation = active, problems = current.problems, history = versions)
                }
            }
        }
        val result = validated ?: codec.validate(text)
        if (!result.valid) return retain(text, result.problems)
        val (acceptedAt, history) = accept(text)
        // The settings work either way, so an unsaved snapshot is a warning rather than an error:
        // it costs the next restart's fallback, not this session's bar.
        val problems = if (acceptedAt != null) {
            result.problems
        } else {
            result.problems + ConfigProblem(
                line = 0,
                message = "These settings are active but could not be saved for the next start. " +
                    "A restart recovers the last version that was.",
                severity = ConfigSeverity.Warning,
            )
        }
        return publish(
            text = text,
            activation = ConfigActivation.Active(text, result.config, acceptedAt),
            problems = problems,
            history = history,
        )
    }

    /** A rejected candidate: keep what was already accepted, or recover the newest snapshot. */
    private fun retain(text: String, problems: List<ConfigProblem>): ConfigState {
        val activation = when (val previous = mutableState.value.activation) {
            is ConfigActivation.Active -> ConfigActivation.Retained(
                previous.text,
                previous.config,
                previous.acceptedAt,
            )
            is ConfigActivation.Retained -> previous
            ConfigActivation.Defaults -> newestAccepted()
        }
        return publish(text, activation, problems)
    }

    /** A read or create that failed cannot judge the file, so the active settings stay. */
    private fun keepActive(
        failure: Exception,
        action: String,
        recoverFromHistory: Boolean,
    ): ConfigState {
        val current = mutableState.value
        val activation = if (recoverFromHistory && current.activation is ConfigActivation.Defaults) {
            newestAccepted()
        } else {
            current.activation
        }
        return publish(
            text = current.text,
            activation = activation,
            problems = listOf(readProblem(failure, action, ConfigSeverity.Error)),
        )
    }

    /** The newest snapshot on the accepted shelf that still validates, or the defaults. */
    private fun newestAccepted(): ConfigActivation {
        for (version in historyStore.versions()) {
            val result = codec.validate(version.text)
            if (result.valid) {
                return ConfigActivation.Retained(version.text, result.config, version.savedAt)
            }
        }
        return ConfigActivation.Defaults
    }

    /**
     * Records accepted text and returns when it was accepted together with the updated history.
     * Re-recording the newest version is a no-op in [ConfigHistory], so a restart keeps the
     * original timestamp instead of duplicating. A null timestamp means the snapshot could not be
     * written, which [adopt] reports as a warning.
     */
    private fun accept(text: String): Pair<Long?, List<ConfigVersion>> = try {
        val at = clock()
        historyStore.record(text, at)
        val versions = historyStore.versions()
        (versions.firstOrNull { it.text == text }?.savedAt ?: at) to versions
    } catch (_: Exception) {
        null to historyStore.versions()
    }

    /** Records the outgoing text only when it was accepted; a rejected file never joins history. */
    private fun recordCurrent(text: String) {
        val active = mutableState.value.activation
        val alreadyAccepted = active is ConfigActivation.Active && active.text == text
        if (alreadyAccepted || codec.validate(text).valid) historyStore.record(text, clock())
    }

    private fun readCurrent(): String = when (val outcome = files.read()) {
        is ConfigReadResult.Text -> outcome.text
        ConfigReadResult.Missing -> codec.defaultText()
        // A file we cannot read is left exactly as it is; the caller aborts before writing.
        is ConfigReadResult.Failed -> throw IllegalStateException(
            "The config file could not be read: ${outcome.failure.message ?: "unknown error"}",
            outcome.failure,
        )
    }

    private fun publish(
        text: String,
        activation: ConfigActivation,
        problems: List<ConfigProblem>,
        history: List<ConfigVersion> = historyStore.versions(),
    ): ConfigState {
        val next = ConfigState(
            path = files.file.absolutePath,
            text = text,
            activation = activation,
            problems = problems,
            history = history,
        )
        mutableState.value = next
        mutableDeviceNames.value = activation.config.devices
        return next
    }

    private fun readProblem(
        failure: Exception,
        action: String,
        severity: ConfigSeverity,
    ): ConfigProblem = ConfigProblem(
        line = 0,
        message = "Could not $action ${files.file.name}: ${failure.message ?: "unknown error"}. " +
            "Keeping the settings the app last accepted.",
        severity = severity,
    )

    private fun ConfigResult.rejection(prefix: String): IllegalArgumentException =
        IllegalArgumentException(prefix + ". " + errors.joinToString("; ") { it.describe() })

    /** Settings that the editor can safely address by dotted key. */
    private fun isSettableKey(key: String): Boolean =
        key == "version" || key == "link.debug" || key == "link.adaptiveRecovery" ||
            key in SETTABLE_BAR_KEYS ||
            key in SETTABLE_TERMINAL_KEYS ||
            key.startsWith("bar.labels.") ||
            (key.startsWith(DEVICE_NAMES_KEY_PREFIX) &&
                validateDeviceId(key.removePrefix(DEVICE_NAMES_KEY_PREFIX)) != null)

    companion object {
        private const val DEVICE_NAMES_KEY_PREFIX = "devices.names."
        private val SETTABLE_BAR_KEYS = setOf(
            "bar.visible",
            "bar.fullscreen",
            "bar.reveal_on_tap",
            "bar.keys",
            "bar.expanded_row",
            "bar.expanded_keys",
            "bar.pin_modifiers",
        )

        private val SETTABLE_TERMINAL_KEYS = setOf(
            "terminal.margin_top_dp",
            "terminal.margin_left_dp",
            "terminal.scroll_on_input",
            "terminal.theme",
        )
    }
}
