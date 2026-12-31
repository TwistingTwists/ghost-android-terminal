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
            val directory = File(root, "root/.agents/skills/terminal-config")
            val installed = File(directory, "SKILL.md")
            assertEquals("# one\n", installed.readText())
            assertFalse("an unchanged skill is not rewritten", GuestTools.installSkill(root, skill))

            val tools = File(source, "ghost-tools-skill.md").apply { writeText("# tools\n") }
            assertTrue(GuestTools.installSkill(root, tools, "ghost-tools"))
            assertEquals("# tools\n", File(root, "root/.agents/skills/ghost-tools/SKILL.md").readText())
            assertEquals("# one\n", installed.readText())

            skill.writeText("# two\n")
            assertTrue("an upgraded APK replaces the skill", GuestTools.installSkill(root, skill))
            assertEquals("# two\n", installed.readText())
            assertEquals("no staging file is left behind", listOf(installed), directory.listFiles()?.toList())
        } finally {
            root.deleteRecursively()
            source.deleteRecursively()
        }
    }

    @Test
    fun prepareForLaunchCachesPerRootAndInvalidatesOnReinstallOrSkillUpdate() {
        GuestTools.clearCache()
        val parent = Files.createTempDirectory("distro-parent").toFile()
        val root = File(parent, "alpine").apply { mkdirs() }
        val ubuntu = File(parent, "ubuntu").apply { mkdirs() }
        val configDir = Files.createTempDirectory("config-dir").toFile()
        val assets = Files.createTempDirectory("skill-assets").toFile()
        try {
            val skill = File(assets, "terminal-config-skill.md").apply { writeText("# v1\n") }
            val tools = File(assets, "ghost-tools-skill.md").apply { writeText("# tools v1\n") }
            val skills = listOf("terminal-config" to skill, "ghost-tools" to tools)

            assertTrue(
                "first launch prepares the root",
                GuestTools.prepareForLaunch(root, alpine = true, configDirectory = configDir, skills = skills),
            )
            assertFalse(
                "second launch hits cache",
                GuestTools.prepareForLaunch(root, alpine = true, configDirectory = configDir, skills = skills),
            )

            // Another distro root is tracked independently.
            assertTrue(
                "ubuntu root prepares independently",
                GuestTools.prepareForLaunch(ubuntu, alpine = false, configDirectory = configDir, skills = skills),
            )
            assertFalse(
                "ubuntu second launch hits cache",
                GuestTools.prepareForLaunch(ubuntu, alpine = false, configDirectory = configDir, skills = skills),
            )

            // Updating a staged skill invalidates and refreshes the guest copy.
            skill.writeText("# v2 updated skill\n")
            skill.setLastModified(skill.lastModified() + 2_000L)
            assertTrue(
                "skill update re-prepares root",
                GuestTools.prepareForLaunch(root, alpine = true, configDirectory = configDir, skills = skills),
            )
            assertEquals(
                "# v2 updated skill\n",
                File(root, "root/.agents/skills/terminal-config/SKILL.md").readText(),
            )
            assertFalse(
                "cached again after refresh",
                GuestTools.prepareForLaunch(root, alpine = true, configDirectory = configDir, skills = skills),
            )

            // Deleting .zshrc inside the root forces re-preparation.
            assertTrue(File(root, "root/.zshrc").delete())
            assertTrue(
                "missing startup file triggers re-preparation",
                GuestTools.prepareForLaunch(root, alpine = true, configDirectory = configDir, skills = skills),
            )
            assertTrue(File(root, "root/.zshrc").isFile)

            // Reinstalling the distro (delete + recreate root directory at same path) invalidates via inode.
            assertTrue(root.deleteRecursively())
            assertTrue(root.mkdirs())
            assertTrue(
                "reinstalled root directory invalidates cache",
                GuestTools.prepareForLaunch(root, alpine = true, configDirectory = configDir, skills = skills),
            )
            assertTrue(File(root, "root/.zshrc").isFile)

            // Explicit invalidation forces re-preparation.
            GuestTools.invalidate(root)
            assertTrue(
                "explicit invalidate forces re-preparation",
                GuestTools.prepareForLaunch(root, alpine = true, configDirectory = configDir, skills = skills),
            )
        } finally {
            GuestTools.clearCache()
            parent.deleteRecursively()
            configDir.deleteRecursively()
            assets.deleteRecursively()
        }
    }
}
