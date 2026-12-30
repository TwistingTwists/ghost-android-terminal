package dev.local.ghostterm.config

import dev.local.ghostterm.core.config.TerminalConfig
import dev.local.ghostterm.core.config.TerminalLayoutConfig
import dev.local.ghostterm.core.config.TerminalTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalAppearanceTest {
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private val config = MutableStateFlow(state(TerminalTheme.Dark))
    private val night = MutableStateFlow(false)
    /** Every engine switch, paired with what the screen could see at that moment. */
    private val applied = mutableListOf<Pair<Boolean, Boolean?>>()
    private var appearance: TerminalAppearance? = null

    @After fun stop() = scope.cancel()

    private fun open(theme: TerminalTheme, night: Boolean): TerminalAppearance {
        config.value = state(theme)
        this.night.value = night
        return TerminalAppearance(config, this.night, scope) { light -> applied += light to appearance?.light?.value }
            .also { appearance = it }
    }

    @Test fun theDefaultNeverTouchesTheEngine() {
        val appearance = open(TerminalTheme.Dark, night = false)
        night.value = true
        night.value = false
        assertFalse(appearance.light.value)
        assertTrue(applied.isEmpty())
    }

    @Test fun aSavedLightThemeIsReadyBeforeTheFirstSession() {
        assertTrue(open(TerminalTheme.Light, night = true).light.value)
        assertEquals(listOf(true to null), applied)
    }

    @Test fun theEngineSwitchesBeforeTheScreenHears() {
        val appearance = open(TerminalTheme.Dark, night = true)
        config.value = state(TerminalTheme.Light)
        assertTrue(appearance.light.value)
        config.value = state(TerminalTheme.Dark)
        assertFalse(appearance.light.value)
        assertEquals(listOf<Pair<Boolean, Boolean?>>(true to false, false to true), applied)
    }

    @Test fun systemFollowsAndroidAndFixedThemesDoNot() {
        val appearance = open(TerminalTheme.System, night = true)
        assertFalse(appearance.light.value)
        night.value = false
        assertTrue(appearance.light.value)
        night.value = true
        assertFalse(appearance.light.value)

        config.value = state(TerminalTheme.Light)
        night.value = false
        night.value = true
        assertTrue(appearance.light.value)
        assertEquals(listOf(true, false, true), applied.map { it.first })
    }

    private fun state(theme: TerminalTheme): ConfigState {
        val settings = TerminalConfig(terminal = TerminalLayoutConfig(theme = theme))
        return ConfigState("terminal.toml", "", ConfigActivation.Active("", settings, null), emptyList(), emptyList())
    }
}
