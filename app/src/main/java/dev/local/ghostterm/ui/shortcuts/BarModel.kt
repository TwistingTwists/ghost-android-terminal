package dev.local.ghostterm.ui.shortcuts

import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.config.BarKey
import dev.local.ghostterm.core.config.CustomKey
import dev.local.ghostterm.core.config.EffectiveBar
import dev.local.ghostterm.core.config.ModifierPinning

/** One rendered key, or the dictation button that is not a plain text key. */
internal sealed interface BarEntry {
    data class Key(
        val label: String,
        val description: String,
        val shortcut: TerminalShortcut,
        val emphasized: Boolean = false,
        val labelSizeSp: Float = 11.5f,
        /** True for the built-in Esc/Ctrl/Tab, the only keys the pinning rule may pull out. */
        val modifier: Boolean = false,
    ) : BarEntry

    /**
     * The shipped dictation button. The file may relabel it or describe it, but the button keeps
     * owning the model setup, the microphone permission and the cancellation.
     */
    data class Dictation(
        /** The file's label, shown in place of the mic icon; null keeps the shipped icon. */
        val label: String? = null,
        /** The file's accessibility description; null keeps the shipped action words. */
        val description: String? = null,
    ) : BarEntry
}

/**
 * The bar as rows, already resolved for the terminal state.
 *
 * [pinned] are the Esc/Ctrl/Tab modifier keys the pinning rule may pull out of the rail; [rail] is
 * everything that scrolls, in the file's order and including the modifiers; [trailing] are the
 * fixed actions on the right. When the modifiers are not pinned the composable renders [rail] as
 * it is, so a reordered `keys = [...]` keeps its order; when they are pinned it drops the entries
 * flagged [BarEntry.Key.modifier] and draws [pinned] on the left instead.
 */
internal data class BarModel(
    val visible: Boolean,
    val pinned: List<BarEntry>,
    val rail: List<BarEntry>,
    val trailing: List<BarEntry>,
    val expanded: List<BarEntry>,
    val expandedVisible: Boolean,
    val pinModifiers: ModifierPinning,
)

/** The six keys the `arrows` group stands for, in the order the shipped bar used. */
internal val ArrowGroupKeys: List<BarKey> = listOf(
    BarKey.Left, BarKey.Down, BarKey.Up, BarKey.Right, BarKey.PageUp, BarKey.PageDown,
)

private val DefaultLabels: Map<BarKey, String> = mapOf(
    BarKey.Escape to "Esc",
    BarKey.Control to "Ctrl",
    BarKey.Tab to "Tab",
    BarKey.Interrupt to "^C",
    BarKey.Left to "←",
    BarKey.Down to "↓",
    BarKey.Up to "↑",
    BarKey.Right to "→",
    BarKey.PageUp to "PgUp",
    BarKey.PageDown to "PgDn",
    BarKey.Arrows to "—",
    BarKey.Dictation to "mic",
    BarKey.Keyboard to "⌨",
    BarKey.ExitFullscreen to "Exit",
)

/**
 * Resolves a config [EffectiveBar] into the rows the Compose bar renders.
 *
 * The mapping is pure, so the default key map, label overrides, custom keys and the `arrows` and
 * `expanded_keys` groups are covered by unit tests instead of by eye on a device.
 *
 * * `esc`, `ctrl` and `tab` are the modifier keys the pinning rule may keep left of the rail.
 * * `dictation`, `keyboard` and `exit_fullscreen` are the fixed actions on the right.
 * * `dictation` keeps the shipped button. A label or a description from the file reaches it, so
 *   `labels.dictation` relabels the key instead of only renaming it for a screen reader.
 * * `arrows` expands in place to [ArrowGroupKeys]; the other keys stay where the file puts them.
 * * `exit_fullscreen` is dropped when the terminal is not fullscreen, as the shipped bar did.
 * * `[[bar.custom]]` entries are appended to the rail after the built-in keys. A custom key that
 *   reuses another key's action is rendered with its own label.
 */
internal fun barModel(bar: EffectiveBar, fullscreen: Boolean, keyboardVisible: Boolean): BarModel {
    val pinned = mutableListOf<BarEntry>()
    val rail = mutableListOf<BarEntry>()
    val trailing = mutableListOf<BarEntry>()

    for (key in expandBarKeys(bar.keys)) {
        when (key) {
            BarKey.Escape, BarKey.Control, BarKey.Tab -> entry(key, bar, keyboardVisible)?.let { entry ->
                pinned += entry
                rail += entry.copy(modifier = true)
            }
            BarKey.Dictation -> trailing += dictationEntry(bar.labels)
            BarKey.Keyboard, BarKey.ExitFullscreen ->
                if (key != BarKey.ExitFullscreen || fullscreen) {
                    entry(key, bar, keyboardVisible)?.let(trailing::add)
                }
            else -> entry(key, bar, keyboardVisible)?.let(rail::add)
        }
    }

    bar.custom.forEach { custom ->
        customEntry(custom)?.let(rail::add)
    }

    val expanded = expandBarKeys(bar.expandedKeys).mapNotNull { key ->
        if (key == BarKey.Dictation) dictationEntry(bar.labels)
        else entry(key, bar, keyboardVisible)
    }

    return BarModel(
        visible = bar.visible,
        pinned = pinned,
        rail = rail,
        trailing = trailing,
        expanded = expanded,
        expandedVisible = bar.visible && bar.expandedRow && !keyboardVisible,
        pinModifiers = bar.pinModifiers,
    )
}

/** Expands the `arrows` group in place; every other key stays where the file put it. */
internal fun expandBarKeys(keys: List<BarKey>): List<BarKey> =
    keys.flatMap { if (it == BarKey.Arrows) ArrowGroupKeys else listOf(it) }

/** The label for a key: the file's override first, then the shipped label. */
internal fun barLabel(key: BarKey, labels: Map<BarKey, String>, keyboardVisible: Boolean): String {
    labels[key]?.let { return it }
    return if (key == BarKey.Keyboard && keyboardVisible) "⌄" else DefaultLabels.getValue(key)
}

private fun barDescription(key: BarKey, keyboardVisible: Boolean): String = when (key) {
    BarKey.Escape -> "Escape"
    BarKey.Control -> "Control"
    BarKey.Tab -> "Tab"
    BarKey.Interrupt -> "Interrupt foreground process"
    BarKey.Left -> "Left arrow"
    BarKey.Down -> "Down arrow"
    BarKey.Up -> "Up arrow"
    BarKey.Right -> "Right arrow"
    BarKey.PageUp -> "Page up"
    BarKey.PageDown -> "Page down"
    BarKey.Arrows -> "Arrow keys"
    BarKey.Dictation -> "Dictate"
    BarKey.Keyboard -> if (keyboardVisible) "Hide keyboard" else "Show keyboard"
    BarKey.ExitFullscreen -> "Exit fullscreen"
}

/**
 * The shortcut a key runs. `arrows` has no single action — it is a group, expanded by
 * [expandBarKeys]; null means there is nothing to render as one key.
 */
private fun shortcutFor(key: BarKey): TerminalShortcut? = when (key) {
    BarKey.Escape -> TerminalShortcut.Key(TerminalKey.Escape)
    BarKey.Control -> TerminalShortcut.ToggleCtrl
    BarKey.Tab -> TerminalShortcut.Key(TerminalKey.Tab)
    BarKey.Interrupt -> TerminalShortcut.Interrupt
    BarKey.Left -> TerminalShortcut.Key(TerminalKey.Left)
    BarKey.Down -> TerminalShortcut.Key(TerminalKey.Down)
    BarKey.Up -> TerminalShortcut.Key(TerminalKey.Up)
    BarKey.Right -> TerminalShortcut.Key(TerminalKey.Right)
    BarKey.PageUp -> TerminalShortcut.Key(TerminalKey.PageUp)
    BarKey.PageDown -> TerminalShortcut.Key(TerminalKey.PageDown)
    BarKey.Arrows -> null
    // Dictation is the shipped DictationButton, never a plain text key: it owns the model setup,
    // the microphone permission, the cancellation and the accessibility description.
    BarKey.Dictation -> null
    BarKey.Keyboard -> TerminalShortcut.ToggleKeyboard
    BarKey.ExitFullscreen -> TerminalShortcut.ExitFullscreen
}

/** The shipped dictation button; a label from the file replaces the icon, a blank one does not. */
private fun dictationEntry(labels: Map<BarKey, String>): BarEntry.Dictation =
    BarEntry.Dictation(label = labels[BarKey.Dictation]?.ifBlank { null })

private fun entry(key: BarKey, bar: EffectiveBar, keyboardVisible: Boolean): BarEntry.Key? {
    val shortcut = shortcutFor(key) ?: return null
    return BarEntry.Key(
        label = barLabel(key, bar.labels, keyboardVisible),
        description = barDescription(key, keyboardVisible),
        shortcut = shortcut,
        emphasized = key == BarKey.ExitFullscreen,
        labelSizeSp = if (key == BarKey.Keyboard) 13f else 11.5f,
    )
}

private fun customEntry(custom: CustomKey): BarEntry? {
    val label = custom.label
    val description = custom.description.ifBlank { label }
    custom.send?.let { return BarEntry.Key(label, description, TerminalShortcut.Send(it)) }
    val key = custom.key ?: return null
    // `arrows` is a group, not one action. A custom key cannot render six keys under one label.
    if (key == BarKey.Arrows) return null
    if (key == BarKey.Dictation) {
        return BarEntry.Dictation(label.ifBlank { null }, custom.description.ifBlank { null })
    }
    val shortcut = shortcutFor(key) ?: return null
    return BarEntry.Key(label, description, shortcut)
}
