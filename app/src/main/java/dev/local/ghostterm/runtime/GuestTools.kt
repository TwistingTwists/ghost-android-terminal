package dev.local.ghostterm.runtime

import java.io.File
import java.nio.file.Files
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
    private const val CONFIG_RELATIVE = "root/.config/ghost-terminal"
    private const val SKILL_RELATIVE = "root/.agents/skills/terminal-config/SKILL.md"

    /** `~/.config/ghost-terminal` in a PRoot distro, where HOME is `/root`. */
    const val CONFIG_DIRECTORY = "/$CONFIG_RELATIVE"

    const val HELPER = "/usr/local/bin/ghost-terminal-config"

    /** Where PiG discovers the skill in any distro. */
    const val SKILL = "/$SKILL_RELATIVE"

    /**
     * Creates the config directory and the skill's home inside a distro root. PRoot creates a
     * missing bind target, but doing it here keeps a deep path from depending on that and costs two
     * `mkdir` calls on launch.
     */
    fun prepareRoot(root: File) {
        listOf(CONFIG_RELATIVE, SKILL_RELATIVE).forEach { File(root, it).parentFile?.mkdirs() }
        File(root, CONFIG_RELATIVE).mkdirs()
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
