package dev.local.ghostterm.runtime

import android.content.Context
import android.net.ConnectivityManager
import dev.local.ghostterm.config.TERMINAL_CONFIG_DIR
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.Mission
import dev.local.ghostterm.core.Shell
import dev.local.ghostterm.core.Shells
import java.io.File
import java.net.Inet4Address
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal class LocalShells(
    context: Context,
    distroRoot: (Environment) -> File,
    phoneStorage: PhoneStorage,
) : Shells {
    private val temp = File(context.cacheDir, "proot").apply { mkdirs() }
    private val assets = AssetStaging(context)

    // The canonical file lives at filesDir/config/terminal.toml; the directory is bound into every
    // distro. The app's config store creates the file before any session starts, so a shell never
    // starts against a missing directory.
    private val configDirectory = File(context.filesDir, TERMINAL_CONFIG_DIR).apply { mkdirs() }

    // One writable directory shared by both guests: the prompt, completion, fzf and alias settings
    // live here, so editing the file in either shell changes the other.
    private val dotfiles = File(context.filesDir, "dotfiles").apply { mkdirs() }
    private val proot = PRootCommand(
        File(context.applicationInfo.nativeLibraryDir),
        temp,
        File(context.filesDir, PastedImages.DIRECTORY).apply { mkdirs() },
        configDirectory,
        dotfiles,
        assets,
    )
    private val alpine = AlpineLauncher(context, { distroRoot(Environment.Alpine) }, proot, phoneStorage, assets)
    private val launchers = mapOf(
        Environment.Android to AndroidLauncher(File(context.filesDir, "home").apply { mkdirs() }, temp),
        Environment.Alpine to alpine,
        Environment.Ubuntu to UbuntuLauncher({ distroRoot(Environment.Ubuntu) }, proot, assets),
    )

    override fun open(environment: Environment, mission: Mission, grid: Grid): Shell {
        val launch = launchers.getValue(environment).launch(mission)
        return PtyShell.open(launch.argv, launch.variables, grid)
    }

    fun backgroundServices(): Map<Environment, BackgroundServices> =
        mapOf(Environment.Alpine to BackgroundServices(alpine.serviceDirectory, Environment.Alpine, this))
}

private interface EnvironmentLauncher {
    fun launch(mission: Mission): Launch
}

private class Launch(
    prefix: List<String>,
    val variables: Map<String, String>,
    mounts: List<Mount> = emptyList(),
    command: List<String> = emptyList(),
) {
    val argv = prefix + mounts.flatMap(Mount::arguments) + command
}

internal data class Mount(val source: String, val guest: String? = null) {
    fun arguments(): List<String> =
        if (guest == null) listOf("-b", source) else listOf("--bind=$source:$guest!")
}

private val terminalVariables = mapOf("TERM" to "xterm-256color", "COLORTERM" to "truecolor", "LANG" to "C.UTF-8")
private val loginCommand = listOf("/bin/sh", "-l")
private val setupCommand = listOf("/bin/sh", "/usr/local/bin/ghost-guest-bootstrap")

/**
 * The setup script and the two steps it calls. Both guests mount the same three files, because the
 * setup path is one script with the distro detected inside it.
 */
private fun setupTools(assets: AssetStaging): List<Mount> = listOf(
    Mount(assets.file("guest-bootstrap.sh", executable = true).path, "/usr/local/bin/ghost-guest-bootstrap"),
    Mount(assets.file("guest-prerequisites.sh", executable = true).path, "/usr/local/bin/guest-prerequisites"),
    Mount(assets.file("mise-bootstrap.sh", executable = true).path, "/usr/local/bin/mise-bootstrap"),
)

private class AndroidLauncher(private val home: File, private val temp: File) : EnvironmentLauncher {
    override fun launch(mission: Mission): Launch {
        require(mission == Mission.LoginShell) { "This shell is only available on Alpine." }
        return Launch(
            listOf("/system/bin/sh", "-c", "cd \"\$HOME\" && exec /system/bin/sh -i"),
            terminalVariables + mapOf(
                "HOME" to home.path,
                "TMPDIR" to temp.path,
                "PATH" to "/system/bin:/system/xbin",
            ),
        )
    }
}

private class UbuntuLauncher(
    private val root: () -> File,
    private val proot: PRootCommand,
    private val assets: AssetStaging,
) : EnvironmentLauncher {
    override fun launch(mission: Mission): Launch = when (mission) {
        Mission.LoginShell -> proot.launch(Environment.Ubuntu, root(), loginCommand)
        Mission.SetupTools -> proot.launch(Environment.Ubuntu, root(), setupCommand) { setupTools(assets) }
        else -> throw IllegalArgumentException("This shell is only available on Alpine.")
    }
}

private class PRootCommand(
    private val libraryDir: File,
    private val temp: File,
    private val pastedImages: File,
    private val configDirectory: File,
    private val dotfiles: File,
    private val assets: AssetStaging,
) {
    private val helper by lazy { assets.file("ghost-terminal-config", executable = true) }
    private val skill by lazy { assets.file("terminal-config-skill.md") }

    /** The shared Zsh settings, written once so a guest edit is never overwritten. */
    private val shellConfiguration by lazy {
        assets.fileOnce("ghost-shell.zsh", File(dotfiles, "ghost-shell.zsh"))
    }

    /** The config, the helper and the shared shell settings every PRoot distro gets. */
    private val guestTools by lazy {
        check(shellConfiguration.isFile) { "Could not stage the shared shell configuration." }
        guestConfigMounts(configDirectory = configDirectory, helper = helper, dotfiles = dotfiles)
    }

    fun launch(
        environment: Environment,
        root: File,
        command: List<String>,
        extraMounts: () -> List<Mount> = { emptyList() },
    ): Launch {
        check(root.isDirectory) { "Install ${environment.label} first." }
        // The config directory and the skill's home have to exist under the distro root before
        // PRoot translates the bind targets.
        GuestTools.prepareRoot(root)
        if (environment == Environment.Alpine) GuestTools.restoreAlpineStartup(root, configDirectory)
        GuestTools.ensureShellStartup(root)
        GuestTools.installSkill(root, skill)
        val proot = File(libraryDir, "libproot.so")
        val loader = File(libraryDir, "libproot-loader.so")
        check(proot.canExecute() && loader.canExecute()) { "The APK is missing the PRoot runtime." }
        return Launch(
            listOf(proot.path, "--kill-on-exit", "--link2symlink", "-0", "-r", root.path),
            terminalVariables + mapOf(
                "HOME" to "/root",
                "TMPDIR" to "/tmp",
                "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "LD_LIBRARY_PATH" to libraryDir.path,
                "PROOT_LOADER" to loader.path,
                "PROOT_TMP_DIR" to temp.path,
                "PROOT_NO_SECCOMP" to "1",
                "USER" to "root",
                "SHELL" to "/bin/sh",
            ),
            mounts = listOf(
                Mount("/dev"), Mount("/proc"), Mount("/sys"), Mount(pastedImages.path, PastedImages.GUEST_PATH),
            ) + guestTools + extraMounts(),
            command = listOf("-w", "/root") + command,
        )
    }
}

private class AlpineLauncher(
    private val context: Context,
    private val root: () -> File,
    private val proot: PRootCommand,
    private val phoneStorage: PhoneStorage,
    private val assets: AssetStaging,
) : EnvironmentLauncher {
    val serviceDirectory by lazy {
        File(context.filesDir, "services/alpine").apply {
            mkdirs()
            File(this, "port").writeText("4750\n")
        }
    }
    private val tools by lazy {
        val serviceMount = Mount(serviceDirectory.path, "/run/ghost-terminal-services")
        listOf(
            tool("oxmgr-cli", "oxmgr"),
            tool("oxmgr-bin", ".ghost-oxmgr"),
            serviceMount,
            tool("ghost-ssh"),
            tool("ghost-android-mcp"),
        )
    }

    override fun launch(mission: Mission): Launch {
        val command = when (mission) {
            Mission.LoginShell -> loginCommand
            Mission.ServeSsh -> sshCommand()
            Mission.ManageServices -> listOf("/usr/local/bin/oxmgr", "--ghost-terminal-service")
            Mission.SetupTools -> setupCommand
        }
        return proot.launch(Environment.Alpine, root(), command) {
            val alpineTools = tools
            val extra = if (mission == Mission.SetupTools) setupTools(assets)
            else listOfNotNull(phoneStorage.sharedDirectory()?.let { Mount(it.path, PhoneStorage.ALPINE_PATH) })
            alpineTools + extra
        }
    }

    private fun sshCommand(): List<String> {
        val command = listOf("/bin/sh", "-c", "oxmgr enable && exec ghost-ssh --background", "ghost-ssh")
        val network = context.getSystemService(ConnectivityManager::class.java) ?: return command
        val address = network.getLinkProperties(network.activeNetwork)?.linkAddresses
            ?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        return if (address == null) command else listOf("/usr/bin/env", "GHOST_SSH_DISPLAY_ADDRESS=$address") + command
    }

    private fun tool(asset: String, command: String = asset): Mount =
        Mount(assets.file(asset, executable = true).path, "/usr/local/bin/$command")
}

/**
 * Copies an asset into `filesDir` once per launch, atomically, so a running shell keeps the bytes it
 * started with and the next shell picks up an updated APK.
 */
private class AssetStaging(private val context: Context) {
    /**
     * Writes [asset] to [target] only when it is absent, so a file the user edits in a guest keeps
     * the edit across app restarts and upgrades.
     */
    fun fileOnce(asset: String, target: File): File {
        if (target.isFile) return target
        val staged = File.createTempFile("$asset-", ".tmp", target.parentFile)
        try {
            context.assets.open(asset).use { source ->
                staged.outputStream().use { source.copyTo(it) }
            }
            Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
        return target
    }

    fun file(asset: String, executable: Boolean = false): File {
        val target = File(context.filesDir, asset)
        val staged = File.createTempFile("$asset-", ".tmp", context.filesDir)
        try {
            context.assets.open(asset).use { source ->
                staged.outputStream().use { source.copyTo(it) }
            }
            if (executable) check(staged.setExecutable(true, true)) { "Could not make $asset executable." }
            Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
        return target
    }
}
