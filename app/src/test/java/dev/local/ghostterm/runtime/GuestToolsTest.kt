package dev.local.ghostterm.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guest-facing half of the terminal config contract: the config directory is bound (not the
 * file) into every PRoot distro, and the skill lands where PiG scans for it.
 */
class GuestToolsTest {
    @Test
    fun theConfigDirectoryIsBoundAtTheDocumentedGuestPath() {
        val mounts = guestConfigMounts(
            configDirectory = File("/data/files/config"),
            helper = File("/data/files/ghost-terminal-config"),
            dotfiles = File("/data/files/dotfiles"),
        )
        assertEquals(
            listOf(
                "/root/.config/ghost-terminal/app",
                "/usr/local/bin/ghost-terminal-config",
                "/root/.config/ghost-terminal/shared",
            ),
            mounts.map { it.guest },
        )
        assertEquals(
            "the canonical directory, so an atomic replace on either side is read live",
            "config",
            File(mounts.first().source).name,
        )
    }

    @Test
    fun theSkillIsInstalledWherePigDiscoversIt() {
        assertTrue(GuestTools.SKILL.startsWith("/root/.agents/skills/"))
        assertTrue(GuestTools.SKILL.endsWith("/terminal-config/SKILL.md"))
        assertTrue(GuestTools.CONFIG_DIRECTORY.endsWith("/.config/ghost-terminal/app"))
    }

    @Test
    fun aDistroRootGetsTheMountPointsBeforeProotStarts() {
        val root = Files.createTempDirectory("distro").toFile()
        try {
            GuestTools.prepareRoot(root)
            listOf(
                "root/.config/ghost-terminal/app",
                "root/.config/ghost-terminal/shared",
                "root/.agents/skills/terminal-config",
            ).forEach { assertTrue("$it exists", File(root, it).isDirectory) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun startupRecoveryRestoresTheMaskedFileAndPreservesGuestEdits() {
        val root = Files.createTempDirectory("distro").toFile()
        val shared = Files.createTempDirectory("shared-config").toFile()
        try {
            GuestTools.prepareRoot(root)
            val legacy = File(shared, "alpine.zsh").apply { writeText("autoload -Uz add-zsh-hook\n") }
            val startup = File(root, "root/.config/ghost-terminal/alpine.zsh")
            GuestTools.restoreAlpineStartup(root, shared)
            assertFalse("a fresh distro has no startup file to recover", startup.exists())

            File(root, "root/.zshrc").writeText("source \"\$HOME/.config/ghost-terminal/alpine.zsh\"\n")
            GuestTools.restoreAlpineStartup(root, shared)
            assertEquals("autoload -Uz add-zsh-hook\n", startup.readText())

            startup.writeText("# guest customization\n")
            GuestTools.restoreAlpineStartup(root, shared)
            assertEquals("# guest customization\n", startup.readText())
            assertEquals("autoload -Uz add-zsh-hook\n", legacy.readText())
        } finally {
            root.deleteRecursively()
            shared.deleteRecursively()
        }
    }

    @Test
    fun aFreshDistroSourcesTheSharedShellConfiguration() {
        val root = Files.createTempDirectory("distro").toFile()
        try {
            GuestTools.prepareRoot(root)
            assertTrue(GuestTools.ensureShellStartup(root))
            assertEquals(
                "one source line into the shared file",
                true,
                File(root, "root/.zshrc").readText().trim().endsWith(GuestTools.SHELL_CONFIGURATION_SOURCE),
            )
            assertTrue("the login shell is pointed at Zsh", File(root, "root/.profile").readText().contains("exec \"\$SHELL\" -l"))
            assertFalse("the second launch writes nothing", GuestTools.ensureShellStartup(root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun anExistingAlpineStartupKeepsItsEditsAndMovesToTheSharedFile() {
        val root = Files.createTempDirectory("distro").toFile()
        try {
            GuestTools.prepareRoot(root)
            File(root, "root/.zshrc").writeText(
                "source \"\$HOME/.config/ghost-terminal/alpine.zsh\"\nalias work='cd ~/src'\n",
            )
            File(root, "root/.config/ghost-terminal/alpine.zsh").writeText("# guest prompt tweak\n")

            assertTrue(GuestTools.ensureShellStartup(root))

            val zshrc = File(root, "root/.zshrc").readText()
            assertTrue("the shared file is sourced", zshrc.contains(GuestTools.SHELL_CONFIGURATION_SOURCE))
            assertTrue("the edit survives", zshrc.contains("alias work='cd ~/src'"))
            assertFalse("the old path is gone", zshrc.contains("/alpine.zsh"))
            assertEquals(
                "the old per-distro file is kept and sourced last",
                "# guest prompt tweak\n",
                File(root, "root/.config/ghost-terminal/local.zsh").readText(),
            )
            assertFalse(File(root, "root/.config/ghost-terminal/alpine.zsh").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun theSkillIsWrittenOnceAndReplacedWhenItChanges() {
        val root = Files.createTempDirectory("distro").toFile()
        val source = Files.createTempDirectory("assets").toFile()
        try {
            val skill = File(source, "terminal-config-skill.md").apply { writeText("# one\n") }
            assertTrue("first launch writes the skill", GuestTools.installSkill(root, skill))
            val installed = File(root, "root/.agents/skills/terminal-config/SKILL.md")
            assertEquals("# one\n", installed.readText())
            assertFalse("an unchanged skill is not rewritten", GuestTools.installSkill(root, skill))

            val tools = File(source, "ghost-tools-skill.md").apply { writeText("# tools\n") }
            assertTrue(GuestTools.installSkill(root, tools, "ghost-tools"))
            assertEquals("# tools\n", File(root, "root/.agents/skills/ghost-tools/SKILL.md").readText())
            assertEquals("# one\n", installed.readText())

            skill.writeText("# two\n")
            assertTrue("an upgraded APK replaces the skill", GuestTools.installSkill(root, skill))
            assertEquals("# two\n", installed.readText())
            assertEquals("no staging file is left behind", 1, installed.parentFile!!.listFiles()!!.size)
        } finally {
            root.deleteRecursively()
            source.deleteRecursively()
        }
    }
}
