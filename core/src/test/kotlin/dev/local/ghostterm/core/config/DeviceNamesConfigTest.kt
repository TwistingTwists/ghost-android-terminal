package dev.local.ghostterm.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNamesConfigTest {
    @Test
    fun parsesDeviceNamesWithBareAndQuotedKeysAndResolvesFallbacks() {
        val text = """
            version = 1

            [devices.names]
            aaaa1111bbbb2222 = "Work MacBook"
            "node.tailnet.ts.net" = "  Office Linux  "
            "aa:bb:cc" = "Lab Box"
        """.trimIndent()

        val result = loadConfig(text)

        assertTrue(result.valid)
        assertEquals(emptyList<ConfigProblem>(), result.problems)
        val devices = result.config.devices
        assertEquals("Work MacBook", devices.localName("aaaa1111bbbb2222"))
        assertEquals("Office Linux", devices.localName("node.tailnet.ts.net"))
        assertEquals("Lab Box", devices.localName("aa:bb:cc"))
        assertNull(devices.localName("unknown"))
        assertEquals("Work MacBook", devices.displayName("aaaa1111bbbb2222", "Mac"))
        assertEquals("Mac", devices.displayName("unknown", "Mac"))
    }

    @Test
    fun unknownSettingsUnderDevicesWarnWithoutBlocking() {
        val text = """
            version = 1
            [devices]
            future_flag = true

            [devices.names]
            host1 = "Studio"
        """.trimIndent()

        val result = parseConfig(text)

        assertTrue(result.valid)
        assertEquals(1, result.warnings.size)
        assertEquals(3, result.warnings.single().line)
        assertEquals("Studio", result.config.devices.localName("host1"))
    }

    @Test
    fun rejectsInvalidDeviceNamesAndDuplicateIdsWithLineNumbers() {
        val text = """
            version = 1
            [devices.names]
            "" = "Empty ID"
            bad_type = 42
            blank_val = "   "
            ctrl_val = "Line1\nLine2"
            trailing_nl = "Box\n"
            too_long = "${"x".repeat(MAX_DEVICE_NAME_LENGTH + 1)}"
            dup = "First"
            dup = "Second"
        """.trimIndent()

        val result = parseConfig(text)

        assertFalse(result.valid)
        assertEquals(TerminalConfig(), result.config)
        assertEquals(listOf(3, 4, 5, 6, 7, 8, 10), result.errors.map { it.line })
    }

    @Test
    fun editorSetsUpdatesQuotesAndRemovesDeviceNamesWithoutTouchingComments() {
        val initial = """
            version = 1
            # Keep my comment
            [bar]
            visible = "always"
        """.trimIndent() + "\n"

        val added = updateConfigEntry(
            initial,
            DEVICE_NAMES_SECTION,
            "node.ts.net",
            quoteTomlStringLiteral("1234"),
        )
        assertTrue(added.contains("[devices.names]\n\"node.ts.net\" = \"1234\"\n"))
        assertEquals("1234", loadConfig(added).config.devices.localName("node.ts.net"))

        val second = updateConfigEntry(
            added,
            DEVICE_NAMES_SECTION,
            "abcdef01",
            quoteTomlStringLiteral("true"),
        )
        assertTrue(second.contains("abcdef01 = \"true\"\n"))
        assertEquals("true", loadConfig(second).config.devices.localName("abcdef01"))

        val renamed = updateConfigEntry(
            second,
            DEVICE_NAMES_SECTION,
            "node.ts.net",
            quoteTomlStringLiteral("Mac \"Pro\" \\1"),
        )
        assertEquals("Mac \"Pro\" \\1", loadConfig(renamed).config.devices.localName("node.ts.net"))
        assertTrue(renamed.contains("# Keep my comment"))

        val removed = removeConfigEntry(renamed, DEVICE_NAMES_SECTION, "node.ts.net")
        val afterRemove = loadConfig(removed)
        assertTrue(afterRemove.valid)
        assertNull(afterRemove.config.devices.localName("node.ts.net"))
        assertEquals("true", afterRemove.config.devices.localName("abcdef01"))
        assertTrue(removed.contains("# Keep my comment"))
    }

    @Test
    fun removeAndUpdateHandleIndentationBomAndDuplicates() {
        val indentedAndDup = "\uFEFFversion = 1\n[devices.names]\n  h1 = \"Old\"\n\th1 = \"New\"\n  h2 = \"Keep\"\n"

        val updated = updateConfigEntry(
            indentedAndDup,
            DEVICE_NAMES_SECTION,
            "h1",
            quoteTomlStringLiteral("Final"),
        )
        val parsedUpdated = loadConfig(updated)
        assertTrue(parsedUpdated.valid)
        assertEquals(mapOf("h1" to "Final", "h2" to "Keep"), parsedUpdated.config.devices.names)

        val removed = removeConfigEntry(indentedAndDup, DEVICE_NAMES_SECTION, "h1")
        assertTrue(removed.startsWith("\uFEFFversion = 1\n"))
        assertFalse(removed.contains("h1"))
        val parsedRemoved = loadConfig(removed)
        assertTrue(parsedRemoved.valid)
        assertEquals(mapOf("h2" to "Keep"), parsedRemoved.config.devices.names)
        assertEquals(removed, removeConfigEntry(removed, DEVICE_NAMES_SECTION, "missing"))
    }
}
