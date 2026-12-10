package dev.local.ghostterm.core.config

/** The schema version this release understands. */
const val CURRENT_CONFIG_VERSION: Int = 1

/** The oldest schema this release can migrate from. Version 1 is the first shipped schema. */
const val OLDEST_CONFIG_VERSION: Int = 1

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

/** The whole file, resolved. */
data class TerminalConfig(
    val version: Int = CURRENT_CONFIG_VERSION,
    val bar: BarConfig = BarConfig(),
)

/** A problem in the file. `line` is 1-based; 0 means the problem is in the file as a whole. */
data class ConfigProblem(val line: Int, val message: String, val fatal: Boolean)

/** What the parser produced. A fatal problem leaves `config` at the defaults. */
data class ConfigResult(
    val config: TerminalConfig,
    val problems: List<ConfigProblem> = emptyList(),
)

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
