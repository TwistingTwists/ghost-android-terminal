package dev.local.ghostterm.core.config

import org.junit.Assert.*
import org.junit.Test

class LinkConfigTest {
    @Test fun debugIsOptionalAndCanBeToggledWithoutChangingTheBar() {
        val initial = "version = 1\n[bar]\nvisible = \"always\"\n"
        assertFalse(loadConfig(initial).config.linkDebug)
        val updated = updateConfigSetting(initial, "link.debug", "true")
        val result = loadConfig(updated)
        assertTrue(result.problems.isEmpty())
        assertTrue(result.config.linkDebug)
        assertEquals(loadConfig(initial).config.bar, result.config.bar)
        assertFalse(loadConfig(updateConfigSetting(updated, "link.debug", "false")).config.linkDebug)
        assertFalse(loadConfig(updateConfigSetting(updated, "link.debug", "17")).valid)
    }
}
