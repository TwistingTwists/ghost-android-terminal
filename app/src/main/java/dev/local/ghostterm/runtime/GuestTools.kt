package dev.local.ghostterm.runtime

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap

/**
 * The guest half of the contracts in `docs/config.md` and the shell setup in `README.md`.
 *
 * The phone path is canonical: `filesDir/config/terminal.toml`. Every supported PRoot distro binds
 * the *directory* `filesDir/config` here, so an editor in the guest and the app both write the same
 * file and an atomic replace on either side is visible to the other without a remount.
 *
 * The same idea serves the Zsh settings: one file under `filesDir/dotfiles` is bound into every
 * guest, so a prompt, completion, fzf or alias edit is one edit and both guests see it. Startup
 * files stay per-distro in the distro root, because Alpine and Ubuntu set their shells up
 * differently.
 *
 * The helper is a bind mount, so it is always the copy that shipped with the running APK, and it
 * carries no token: reaching the control API is the user's explicit opt-in in the app. The skill is
 * written into the distro's home instead, because PiG looks for a plain file at
 * `~/.agents/skills/terminal-config/SKILL.md`.
 */
internal object GuestTools {
    private const val GUEST_DIRECTORY = "root/.config/ghost-terminal"
    private const val CONFIG_RELATIVE = "$GUEST_DIRECTORY/app"
    private const val SKILL_RELATIVE = "root/.agents/skills/terminal-config/SKILL.md"
    private const val STARTUP_RELATIVE = "root/.zshrc"
    private const val PROFILE_RELATIVE = "root/.profile"
    private const val LEGACY_STARTUP_RELATIVE = "$GUEST_DIRECTORY/alpine.zsh"
    private const val LOCAL_STARTUP_RELATIVE = "$GUEST_DIRECTORY/local.zsh"

    /** Mount the app config below the directory that contains the guest’s shell setup. */
    const val CONFIG_DIRECTORY = "/$CONFIG_RELATIVE"

    const val HELPER = "/usr/local/bin/ghost-terminal-config"

    /** Where PiG discovers the skill in any distro. */
    const val SKILL = "/$SKILL_RELATIVE"

    /** The shared dotfiles directory, mounted from `filesDir/dotfiles` in every guest. */
    const val DOTFILES = "/root/.config/ghost-terminal/shared"

    /** The one file both guests source; it lives on the phone, under [DOTFILES] in the guest. */
    const val SHELL_CONFIGURATION = "$DOTFILES/ghost-shell.zsh"

    /** The one line a distro startup file needs; the app writes it, a user may retype it. */
    const val SHELL_CONFIGURATION_SOURCE =
        "source \"\$HOME/.config/ghost-terminal/shared/ghost-shell.zsh\""
    private const val LEGACY_SOURCE = "source \"\$HOME/.config/ghost-terminal/alpine.zsh\""

    private data class SkillStamp(
        val name: String,
        val path: String,
        val length: Long,
        val modified: Long,
    )

    private data class PreparedStamp(
        val rootKey: Any,
        val alpine: Boolean,
        val skills: List<SkillStamp>,
    )

    private val preparedRoots = ConcurrentHashMap<String, PreparedStamp>()

    /** Drops cached preparation state for [root], e.g. after a distro reinstall or removal. */
    fun invalidate(root: File) {
        preparedRoots.remove(root.path)
    }

    /** Clears all cached root preparation entries (used by tests). */
    fun clearCache() {
        preparedRoots.clear()
    }

    /**
     * Runs mount-point creation, startup recovery, shell startup checks and skill installation for
     * [root], skipping redundant guest file reads when [root] (matched by inode/fileKey, `.zshrc`
     * presence and source skill stamps) has already been prepared in this process. Returns whether
     * full preparation ran.
     */
    @Synchronized
    fun prepareForLaunch(
        root: File,
        alpine: Boolean,
        configDirectory: File,
        skills: List<Pair<String, File>>,
    ): Boolean {
        val rootKey = directoryKey(root)
        val cached = preparedRoots[root.path]
        if (cached != null && rootKey != null &&
            cached.rootKey == rootKey && cached.alpine == alpine &&
            matchesSkills(cached.skills, skills) && File(root, STARTUP_RELATIVE).isFile
        ) {
            return false
        }
        prepareRoot(root)
        if (alpine) restoreAlpineStartup(root, configDirectory)
        ensureShellStartup(root)
        for ((name, skill) in skills) installSkill(root, skill, name)
        val stamps = captureSkillStamps(skills)
        if (rootKey != null && stamps != null) {
            preparedRoots[root.path] = PreparedStamp(rootKey, alpine, stamps)
        } else {
            preparedRoots.remove(root.path)
        }
        return true
    }

    private fun directoryKey(root: File): Any? = runCatching {
        val attrs = Files.readAttributes(root.toPath(), BasicFileAttributes::class.java)
        if (attrs.isDirectory) attrs.fileKey() else null
    }.getOrNull()

    private fun matchesSkills(cached: List<SkillStamp>, skills: List<Pair<String, File>>): Boolean {
        if (cached.size != skills.size) return false
        for (i in skills.indices) {
            val expected = cached[i]
            val (name, file) = skills[i]
            if (expected.name != name || expected.path != file.path) return false
            if (file.length() != expected.length || file.lastModified() != expected.modified) return false
        }
        return true
    }

    private fun captureSkillStamps(skills: List<Pair<String, File>>): List<SkillStamp>? = runCatching {
        skills.map { (name, file) ->
            SkillStamp(name, file.path, file.length(), file.lastModified())
        }
    }.getOrNull()

    /**
     * Creates the config directory, the dotfiles mount point and the skill's home inside a distro
     * root. PRoot creates a missing bind target, but doing it here keeps a deep path from depending
     * on that.
     */
    fun prepareRoot(root: File) {
        File(root, CONFIG_RELATIVE).mkdirs()
        File(root, DOTFILES.removePrefix("/")).mkdirs()
        File(root, SKILL_RELATIVE).parentFile?.mkdirs()
    }

    /** Restores the startup file if Alpine setup wrote it into the 0.20.1 mount. */
    @Synchronized
    fun restoreAlpineStartup(root: File, configDirectory: File) {
        val legacy = File(configDirectory, "alpine.zsh").toPath()
        if (!Files.isRegularFile(legacy, NOFOLLOW_LINKS) || !File(root, STARTUP_RELATIVE).isFile) return
        val startup = File(root, LEGACY_STARTUP_RELATIVE).toPath()
        try {
            Files.copy(legacy, startup)
        } catch (_: FileAlreadyExistsException) {
            // The distro already has its own startup file.
        }
    }

    /**
     * Points a distro's own startup files at the shared Zsh configuration on every launch.
     *
     * A fresh distro gets a `.zshrc` with the one source line. An install from before the shared
     * file keeps its startup file byte for byte except for the source line, which moves from the
     * distro-local `alpine.zsh` to the shared file; the old file is kept as `local.zsh` and sourced
     * last, so guest additions still win. Returns whether any file changed.
     */
    @Synchronized
    fun ensureShellStartup(root: File): Boolean {
        var changed = false
        val legacy = File(root, LEGACY_STARTUP_RELATIVE)
        val local = File(root, LOCAL_STARTUP_RELATIVE)
        if (legacy.isFile && !local.exists() && legacy.renameTo(local)) changed = true

        val zshrc = File(root, STARTUP_RELATIVE)
        val text = if (zshrc.isFile) zshrc.readText() else ""
        if (!text.contains(SHELL_CONFIGURATION_SOURCE)) {
            val migrated = when {
                text.isBlank() -> "# Zsh settings shared by every Ghost Terminal guest.\n$SHELL_CONFIGURATION_SOURCE\n"
                text.contains(LEGACY_SOURCE) -> text.replace(LEGACY_SOURCE, SHELL_CONFIGURATION_SOURCE)
                else -> text.trimEnd() + "\n\n" + SHELL_CONFIGURATION_SOURCE + "\n"
            }
            writeAtomically(zshrc, migrated)
            changed = true
        }

        val profile = File(root, PROFILE_RELATIVE)
        val profileText = if (profile.isFile) profile.readText() else ""
        if (!profileText.contains(PROFILE_MARKER) && !profileText.contains(LEGACY_PROFILE_MARKER)) {
            writeAtomically(profile, profileText.trimEnd().let { if (it.isEmpty()) "" else "$it\n" } + PROFILE_BLOCK)
            changed = true
        }
        return changed
    }

    /**
     * Writes [skill] into the named guest skill directory when the copy there is missing or stale, so an
     * upgraded APK replaces the instructions with the ones it shipped. Returns whether it wrote.
     */
    fun installSkill(root: File, skill: File, name: String = "terminal-config"): Boolean {
        val target = File(root, "root/.agents/skills/$name/SKILL.md")
        val text = skill.readText()
        if (target.isFile && target.readText() == text) return false
        val directory = target.parentFile ?: return false
        directory.mkdirs()
        writeAtomically(target, text)
        return true
    }

    private fun writeAtomically(target: File, text: String) {
        val directory = target.parentFile ?: return
        directory.mkdirs()
        val staged = File.createTempFile("${target.name}-", ".tmp", directory)
        try {
            staged.writeText(text)
            staged.setReadable(true, false)
            Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
    }

    private const val PROFILE_MARKER = "# >>> ghost-terminal shell setup >>>"
    private const val LEGACY_PROFILE_MARKER = "# >>> ghost-terminal alpine bootstrap >>>"

    /**
     * Ghost Terminal starts a guest with an interactive sh login shell. `.profile` puts the guest
     * tools on PATH and hands an interactive session to Zsh once setup has installed it.
     */
    private val PROFILE_BLOCK = """
        |$PROFILE_MARKER
        |case ":${'$'}PATH:" in
        |    *":${'$'}HOME/.local/bin:"*) ;;
        |    *) export PATH="${'$'}HOME/.local/bin:${'$'}PATH" ;;
        |esac
        |case "${'$'}-" in
        |    *i*)
        |        if [ "${'$'}{SHELL:-/bin/sh}" = /bin/sh ] && command -v zsh >/dev/null 2>&1; then
        |            export SHELL="${'$'}(command -v zsh)"
        |            exec "${'$'}SHELL" -l
        |        fi
        |        ;;
        |esac
        |# <<< ghost-terminal shell setup <<<
        |""".trimMargin()
}

/**
 * The mounts every PRoot distro gets, in bind order: the config directory, the helper and the
 * shared dotfiles. Alpine and Ubuntu both get them; the helper is a plain `sh` script that reaches
 * the app over loopback with `nc` (Alpine) or bash's `/dev/tcp` (Ubuntu).
 */
internal fun guestConfigMounts(configDirectory: File, helper: File, dotfiles: File): List<Mount> = listOf(
    Mount(configDirectory.path, GuestTools.CONFIG_DIRECTORY),
    Mount(helper.path, GuestTools.HELPER),
    Mount(dotfiles.path, GuestTools.DOTFILES),
)
