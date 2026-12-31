package dev.local.ghostterm.core.config

/** The schema version this release understands. */
const val CURRENT_CONFIG_VERSION: Int = 1

/** The oldest schema this release can migrate from. Version 1 is the first shipped schema. */
const val OLDEST_CONFIG_VERSION: Int = 1

/** The smallest accepted terminal margin, in dp. Zero keeps the shipped edge-to-edge look. */
const val MIN_TERMINAL_MARGIN_DP: Int = 0

/** The largest terminal margin, in dp, so a typo cannot push the terminal off screen. */
const val MAX_TERMINAL_MARGIN_DP: Int = 64

/** The largest local display name accepted for a device, matching host and session fields. */
const val MAX_DEVICE_NAME_LENGTH: Int = 48

/** The TOML section holding per-device local display name overrides. */
val DEVICE_NAMES_SECTION: List<String> = listOf("devices", "names")

/** Result of validating a user-chosen local device display name. */
sealed interface DeviceNameValidation {
    data class Valid(val normalized: String) : DeviceNameValidation
    data class Invalid(val reason: String) : DeviceNameValidation
}

/**
 * Validates and normalizes a local device name. Checks for control characters before trimming so
 * embedded or trailing newlines are rejected instead of silently stripped.
 */
fun validateDeviceName(raw: String): DeviceNameValidation {
    if (raw.any { it.isISOControl() }) {
        return DeviceNameValidation.Invalid("must be a single line without control characters")
    }
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        return DeviceNameValidation.Invalid("must not be blank; remove the entry to clear it")
    }
    if (trimmed.length > MAX_DEVICE_NAME_LENGTH) {
        return DeviceNameValidation.Invalid("must be at most $MAX_DEVICE_NAME_LENGTH characters")
    }
    return DeviceNameValidation.Valid(trimmed)
}

/** Validates and normalizes a device identifier key for `[devices.names]`, or null if invalid. */
fun validateDeviceId(raw: String): String? {
    if (raw.any { it.isISOControl() }) return null
    return raw.trim().takeIf { it.isNotEmpty() }
}

/** Per-device local configuration, under `[devices]` / `[devices.names]`. */
data class DevicesConfig(
    val names: Map<String, String> = emptyMap(),
) {
    /** Returns the local override for [deviceId], or null when none is set. */
    fun localName(deviceId: String): String? = names[deviceId]?.takeIf { it.isNotBlank() }

    /** Resolves the display name for [deviceId], preferring a local override over [fallback]. */
    fun displayName(deviceId: String, fallback: String): String = localName(deviceId) ?: fallback
}

/** Which keys the bar holds and how it behaves. */
data class BarConfig(
    val visible: BarVisibility = BarVisibility.Always,
    val fullscreen: FullscreenBar = FullscreenBar.Follow,
    val revealOnTap: Boolean = true,
    val keys: List<BarKey> = defaultBarKeys(),
    val expandedRow: Boolean = true,
    val pinModifiers: ModifierPinning = ModifierPinning.Auto,
    val labels: Map<BarKey, String> = emptyMap(),
    val custom: List<CustomKey> = emptyList(),
    val expandedKeys: List<BarKey> = defaultExpandedKeys(),
)

enum class BarVisibility(val configName: String) { Always("always"), Keyboard("keyboard"), Hidden("hidden") }

/**
 * What the bar does in fullscreen.
 *
 * [Follow] reuses the [BarConfig.visible] rule, [Always] and [Hidden] ignore it, and [Keyboard]
 * shows the bar only while the keyboard is up — a fullscreen-only accessory.
 */
enum class FullscreenBar(val configName: String) {
    Follow("follow"), Always("always"), Hidden("hidden"), Keyboard("keyboard"),
}

enum class ModifierPinning(val configName: String) { Auto("auto"), Always("always"), Never("never") }

/** A key the bar can show. `Arrows` stands for the group in [defaultExpandedKeys]. */
enum class BarKey {
    Escape, Control, Tab, Interrupt,
    Left, Down, Up, Right, PageUp, PageDown,
    Arrows, Dictation, Keyboard, ExitFullscreen,
}

/** A key the user added. `send` types text; `key` reuses a built-in action. */
data class CustomKey(
    val label: String,
    val send: String? = null,
    val key: BarKey? = null,
    val description: String = "",
)

/** What typing or pasting does while the terminal is showing scrollback. */
enum class ScrollOnInput(val configName: String) { Stay("stay"), Follow("follow"), Back("back") }

/** The terminal's colours. The rest of the app is always dark. */
enum class TerminalTheme(val configName: String) { Dark("dark"), Light("light"), System("system") }

/** The terminal surface itself, under `[terminal]`. */
data class TerminalLayoutConfig(
    /** Space between the terminal and the top edge, in dp. */
    val marginTopDp: Int = MIN_TERMINAL_MARGIN_DP,
    /** Space between the terminal and the left edge, in dp. */
    val marginLeftDp: Int = MIN_TERMINAL_MARGIN_DP,
    val scrollOnInput: ScrollOnInput = ScrollOnInput.Stay,
    val theme: TerminalTheme = TerminalTheme.Dark,
)

/** The whole file, resolved. */
data class TerminalConfig(
    val version: Int = CURRENT_CONFIG_VERSION,
    val bar: BarConfig = BarConfig(),
    val terminal: TerminalLayoutConfig = TerminalLayoutConfig(),
    val linkDebug: Boolean = true,
    /** Enable adaptive Ghost Link stall recovery; off until paired-device measurements pass. */
    val linkAdaptiveRecovery: Boolean = false,
    val devices: DevicesConfig = DevicesConfig(),
)

/**
 * How much a problem costs.
 *
 * An [Error] blocks the whole candidate: syntax, a version this release cannot use, or a known
 * setting with a value it cannot apply. A [Warning] costs only the setting it names, so a file
 * written for a later release still applies the settings this release understands.
 */
enum class ConfigSeverity { Warning, Error }

/** A problem in the file. `line` is 1-based; 0 means the problem is in the file as a whole. */
data class ConfigProblem(
    val line: Int,
    val message: String,
    val severity: ConfigSeverity,
) {
    /** Kept for callers that only need the verdict; prefer [severity] when routing matters. */
    val fatal: Boolean get() = severity == ConfigSeverity.Error
}

/** "Line 3: message", or just the message when the problem is about the whole file. */
fun ConfigProblem.describe(): String = if (line > 0) "Line $line: $message" else message

/**
 * What the parser produced.
 *
 * [valid] is the typed verdict every activation path branches on. When it is false, [config] is
 * the built-in defaults: a candidate with any [ConfigSeverity.Error] may not be activated, even
 * though the parser kept reading so it could report every problem it found. Warnings alone leave
 * [config] usable.
 */
data class ConfigResult(
    val config: TerminalConfig,
    val problems: List<ConfigProblem> = emptyList(),
) {
    val valid: Boolean get() = problems.none { it.severity == ConfigSeverity.Error }
    val errors: List<ConfigProblem> get() = problems.filter { it.severity == ConfigSeverity.Error }
    val warnings: List<ConfigProblem> get() = problems.filter { it.severity == ConfigSeverity.Warning }
}

/** The keys the shipped bar shows, in order. */
fun defaultBarKeys(): List<BarKey> = listOf(
    BarKey.Escape, BarKey.Control, BarKey.Tab, BarKey.Interrupt,
    BarKey.Arrows, BarKey.Dictation, BarKey.Keyboard, BarKey.ExitFullscreen,
)

/**
 * What the second row holds until the user reorders it: the six arrow and page keys, which is
 * also what the `arrows` group stands for in [BarConfig.keys].
 */
fun defaultExpandedKeys(): List<BarKey> = listOf(
    BarKey.Left, BarKey.Down, BarKey.Up, BarKey.Right, BarKey.PageUp, BarKey.PageDown,
)

/** The name the file uses for this key, or null for a key the file cannot name. */
val BarKey.configName: String
    get() = when (this) {
        BarKey.Escape -> "esc"
        BarKey.Control -> "ctrl"
        BarKey.Tab -> "tab"
        BarKey.Interrupt -> "interrupt"
        BarKey.Left -> "left"
        BarKey.Down -> "down"
        BarKey.Up -> "up"
        BarKey.Right -> "right"
        BarKey.PageUp -> "page_up"
        BarKey.PageDown -> "page_down"
        BarKey.Arrows -> "arrows"
        BarKey.Dictation -> "dictation"
        BarKey.Keyboard -> "keyboard"
        BarKey.ExitFullscreen -> "exit_fullscreen"
    }

/** Maps a name from the file back to its key, or null when the name is not a key. */
fun barKeyFromConfigName(name: String): BarKey? =
    BarKey.entries.firstOrNull { it.configName == name }

/** Every key name the file accepts, in the order the docs list them. */
val barKeyConfigNames: List<String> get() = BarKey.entries.map { it.configName }
