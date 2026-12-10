package dev.local.ghostterm.runtime

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * The guest half of the terminal config contract in `docs/config.md`.
 *
 * The phone path is canonical: `filesDir/config/terminal.toml`. Every supported PRoot distro binds
 * the *directory* `filesDir/config` here, so an editor in the guest and the app both write the same
 * file and an atomic replace on either side is visible to the other without a remount.
 *
 * The helper is a bind mount, so it is always the copy that shipped with the running APK, and it
 * carries no token: reaching the control API is the user's explicit opt-in in the app. The skill is
 * written into the distro's home instead, because PiG looks for a plain file at
 * `~/.agents/skills/terminal-config/SKILL.md` and Ubuntu has no setup step to install one.
 */
internal object GuestTools {
    private const val GUEST_DIRECTORY = "root/.config/ghost-terminal"
    private const val CONFIG_RELATIVE = "$GUEST_DIRECTORY/app"
    private const val SKILL_RELATIVE = "root/.agents/skills/terminal-config/SKILL.md"

    /** Mount the app config below the directory that contains the guest’s shell setup. */
    const val CONFIG_DIRECTORY = "/$CONFIG_RELATIVE"

    const val HELPER = "/usr/local/bin/ghost-terminal-config"

    /** Where PiG discovers the skill in any distro. */
    const val SKILL = "/$SKILL_RELATIVE"

    /**
     * Creates the config directory and the skill's home inside a distro root. PRoot creates a
     * missing bind target, but doing it here keeps a deep path from depending on that: two
     * `mkdirs` calls on launch, one per path.
     */
    fun prepareRoot(root: File) {
        File(root, CONFIG_RELATIVE).mkdirs()
        File(root, SKILL_RELATIVE).parentFile?.mkdirs()
    }

    /** Restores the startup file if Alpine setup wrote it into the 0.20.1 mount. */
    @Synchronized
    fun restoreAlpineStartup(root: File, configDirectory: File) {
        val legacy = File(configDirectory, "alpine.zsh").toPath()
        if (!Files.isRegularFile(legacy, NOFOLLOW_LINKS) || !File(root, "root/.zshrc").isFile) return
        val startup = File(root, "$GUEST_DIRECTORY/alpine.zsh").toPath()
        try {
            Files.copy(legacy, startup)
        } catch (_: FileAlreadyExistsException) {
            // The distro already has its own startup file.
        }
    }

    /**
     * Writes [skill] into the distro at [SKILL] when the copy there is missing or stale, so an
     * upgraded APK replaces the instructions with the ones it shipped. Returns whether it wrote.
     */
    fun installSkill(root: File, skill: File): Boolean {
        val target = File(root, SKILL_RELATIVE)
        val text = skill.readText()
        if (target.isFile && target.readText() == text) return false
        val directory = target.parentFile ?: return false
        directory.mkdirs()
        val staged = File.createTempFile("SKILL", ".tmp", directory)
        try {
            staged.writeText(text)
            staged.setReadable(true, false)
            Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
        return true
    }
}

/**
 * The mounts every PRoot distro gets, in bind order: the config directory and the helper. Alpine and
 * Ubuntu both get them; the helper is a plain `sh` script that reaches the app over loopback with
 * `nc` (Alpine) or bash's `/dev/tcp` (Ubuntu).
 */
internal fun guestConfigMounts(configDirectory: File, helper: File): List<Mount> = listOf(
    Mount(configDirectory.path, GuestTools.CONFIG_DIRECTORY),
    Mount(helper.path, GuestTools.HELPER),
)
