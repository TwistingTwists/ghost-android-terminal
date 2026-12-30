package dev.local.ghostterm.config

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import dev.local.ghostterm.core.config.TerminalTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Whether the terminal is light, from `terminal.theme` and Android's night mode.
 *
 * [apply] switches the terminal engine and always runs before [light] changes, so a screen that
 * repaints when it sees the new value gets the new colours. The first value is ready when the
 * constructor returns, before any session can start.
 */
internal class TerminalAppearance(
    config: StateFlow<ConfigState>,
    night: StateFlow<Boolean>,
    scope: CoroutineScope,
    private val apply: (light: Boolean) -> Unit,
) {
    // The engine's own default, so the default setting never has to touch it.
    private val shown = MutableStateFlow(false)
    val light: StateFlow<Boolean> = shown.asStateFlow()

    init {
        show(isLight(config.value, night.value))
        scope.launch { combine(config, night, ::isLight).collect(::show) }
    }

    private fun show(light: Boolean) {
        if (shown.value == light) return
        apply(light)
        shown.value = light
    }
}

/** Android's dark theme, for as long as the process lives. */
internal fun nightMode(context: Context): StateFlow<Boolean> {
    val night = MutableStateFlow(context.resources.configuration.isNightModeActive)
    context.applicationContext.registerComponentCallbacks(object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            night.value = newConfig.isNightModeActive
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onLowMemory() = Unit
    })
    return night.asStateFlow()
}

private fun isLight(state: ConfigState, night: Boolean): Boolean = when (state.config.terminal.theme) {
    TerminalTheme.Dark -> false
    TerminalTheme.Light -> true
    TerminalTheme.System -> !night
}
