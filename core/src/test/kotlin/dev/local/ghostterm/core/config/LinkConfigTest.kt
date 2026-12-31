package dev.local.ghostterm.core.config

import org.junit.Assert.*
import org.junit.Test

class LinkConfigTest {
    @Test fun debugIsEnabledByDefaultAndCanBeToggledWithoutChangingTheBar() {
        val initial = "version = 1\n[bar]\nvisible = \"always\"\n"
        assertTrue(loadConfig(initial).config.linkDebug)
        val hidden = updateConfigSetting(initial, "link.debug", "false")
        val result = loadConfig(hidden)
        assertTrue(result.problems.isEmpty())
        assertFalse(result.config.linkDebug)
        assertEquals(loadConfig(initial).config.bar, result.config.bar)
        assertTrue(loadConfig(updateConfigSetting(hidden, "link.debug", "true")).config.linkDebug)
        assertFalse(loadConfig(updateConfigSetting(hidden, "link.debug", "17")).valid)
    }

    @Test fun adaptiveRecoveryIsDisabledByDefaultAndOnlyEnablesExplicitly() {
        val initial = "version = 1\n[bar]\nvisible = \"always\"\n"
        assertFalse(loadConfig(initial).config.linkAdaptiveRecovery)
        assertTrue(loadConfig(initial).config.linkDebug)
        val enabled = updateConfigSetting(initial, "link.adaptiveRecovery", "true")
        val result = loadConfig(enabled)
        assertTrue(result.problems.isEmpty())
        assertTrue(result.config.linkAdaptiveRecovery)
        assertTrue(result.config.linkDebug)
        assertEquals(loadConfig(initial).config.bar, result.config.bar)
        assertFalse(loadConfig(updateConfigSetting(enabled, "link.adaptiveRecovery", "false")).config.linkAdaptiveRecovery)
        assertFalse(loadConfig(updateConfigSetting(enabled, "link.adaptiveRecovery", "1")).valid)
    }
}
