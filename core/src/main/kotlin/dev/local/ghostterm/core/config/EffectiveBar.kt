package dev.local.ghostterm.core.config

/**
 * The settings that apply right now, given what the terminal is showing.
 *
 * The rules, in the order the app applies them:
 *
 * - Outside fullscreen, [BarConfig.visible] alone decides: `always` shows the bar, `keyboard`
 *   shows it while the keyboard is up, `hidden` never does.
 * - In fullscreen, [BarConfig.fullscreen] decides: `follow` reuses the `visible` rule, `always`
 *   and `hidden` are strict, and `keyboard` keeps the bar to the keyboard — a fullscreen-only
 *   accessory.
 * - [BarKey.ExitFullscreen] is dropped outside fullscreen, where there is nothing to exit. No key
 *   is ever added on the app's behalf.
 * - [EffectiveBar.expandedRow] is false when [EffectiveBar.expandedKeys] is empty, because an
 *   empty second row has nothing to show.
 *
 * The app renders [EffectiveBar.keys] in order. Where `bar.keys` holds [BarKey.Arrows], the app
 * shows the group members from [EffectiveBar.expandedKeys]: inside the scrolling rail while the
 * row is collapsed, on the second row while it is expanded.
 */
fun effectiveBar(
    config: TerminalConfig,
    fullscreen: Boolean,
    keyboardVisible: Boolean,
): EffectiveBar {
    val bar = config.bar
    val visible = if (fullscreen) {
        when (bar.fullscreen) {
            FullscreenBar.Follow -> bar.visible.showsBar(keyboardVisible)
            FullscreenBar.Always -> true
            FullscreenBar.Hidden -> false
            FullscreenBar.Keyboard -> keyboardVisible
        }
    } else {
        bar.visible.showsBar(keyboardVisible)
    }
    return EffectiveBar(
        visible = visible,
        keys = if (fullscreen) bar.keys else bar.keys.filterNot { it == BarKey.ExitFullscreen },
        custom = bar.custom,
        labels = bar.labels,
        expandedRow = bar.expandedRow && bar.expandedKeys.isNotEmpty(),
        pinModifiers = bar.pinModifiers,
        expandedKeys = bar.expandedKeys,
        revealOnTap = bar.revealOnTap,
        keyboardAccessoryOnly = fullscreen && bar.fullscreen == FullscreenBar.Keyboard,
    )
}

/** Whether the bar is on screen, and what it holds when it is. */
data class EffectiveBar(
    val visible: Boolean,
    val keys: List<BarKey>,
    val custom: List<CustomKey>,
    val labels: Map<BarKey, String>,
    val expandedRow: Boolean,
    val pinModifiers: ModifierPinning,
    val expandedKeys: List<BarKey> = defaultExpandedKeys(),
    /** Whether a tap on the terminal may raise the keyboard and, with it, the bar. */
    val revealOnTap: Boolean = true,
    /** True when the bar exists only for the keyboard, which is what `fullscreen = "keyboard"` means. */
    val keyboardAccessoryOnly: Boolean = false,
)

private fun BarVisibility.showsBar(keyboardVisible: Boolean): Boolean = when (this) {
    BarVisibility.Always -> true
    BarVisibility.Keyboard -> keyboardVisible
    BarVisibility.Hidden -> false
}
