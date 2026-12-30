package dev.local.ghostterm.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import dev.local.ghostterm.config.TERMINAL_CONFIG_DIR
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.GuestPorts
import dev.local.ghostterm.core.Mission
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.core.Shell
import dev.local.ghostterm.core.Shells
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal class LocalShells(
    private val context: Context,
    distroRoot: (Environment) -> File,
    phoneStorage: PhoneStorage,
    private val awaitExecSocketReady: () -> Unit = {},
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
    private val services = File(context.filesDir, "services").apply { mkdirs() }
    private val serviceDirectories = mutableMapOf<Environment, File>()
    private val execDirectory = File(context.filesDir, GuestPorts.EXEC_DIR_NAME).apply { mkdirs() }
    private val proot = PRootCommand(
        File(context.applicationInfo.nativeLibraryDir),
        temp,
        File(context.filesDir, LocalImageStore.DIRECTORY).apply { mkdirs() },
        configDirectory,
        dotfiles,
        assets,
    )
    private val launchers = mapOf(
        Environment.Android to AndroidLauncher(File(context.filesDir, "home").apply { mkdirs() }, temp),
        Environment.Alpine to GuestLauncher(
            Environment.Alpine, { distroRoot(Environment.Alpine) }, proot, assets,
            serviceDirectory = serviceDirectory(Environment.Alpine),
            execDirectory = execDirectory,
            awaitExecSocketReady = awaitExecSocketReady,
            sshAddress = ::reachableAddress,
            extraMounts = {
                phoneStorage.sharedDirectory()?.let { Mount(it.path, PhoneStorage.ALPINE_PATH) }
            },
        ),
        Environment.Ubuntu to GuestLauncher(
            Environment.Ubuntu, { distroRoot(Environment.Ubuntu) }, proot, assets,
            serviceDirectory = serviceDirectory(Environment.Ubuntu),
            execDirectory = execDirectory,
            awaitExecSocketReady = awaitExecSocketReady,
            sshAddress = ::reachableAddress,
        ),
    )

    /** A mission's command: one child that prints and exits, so every child is the last one. */
    override fun command(environment: Environment, mission: Mission): SessionCommand {
        val launch = launchers.getValue(environment).launch(mission)
        return SessionCommand(launch.argv, launch.variables)
    }

    override fun open(command: SessionCommand, grid: Grid): Shell = PtyShell.open(command, grid)

    /**
     * One supervisor per guest, each with its own state directory and management port, so
     * enabling background services in Alpine says nothing about Ubuntu and vice versa.
     */
    fun backgroundServices(): Map<Environment, BackgroundServices> =
        listOf(Environment.Alpine, Environment.Ubuntu).associateWith { environment ->
            BackgroundServices(serviceDirectory(environment), environment, this)
        }

    /** The first non-loopback IPv4 address, so the SSH help line names the phone rather than a wildcard. */
    private fun reachableAddress(): String? {
        val network = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return network.getLinkProperties(network.activeNetwork)?.linkAddresses
            ?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }

    /**
     * One state directory per guest, because each guest runs its own Oxmgr daemon on its own
     * loopback port. The port file is what `oxmgr` reads inside the guest.
     */
    @Synchronized
    fun serviceDirectory(environment: Environment): File {
        serviceDirectories[environment]?.takeIf { File(it, "port").isFile }?.let { return it }
        return File(services, environment.name.lowercase()).apply {
            mkdirs()
            val portFile = File(this, "port")
            val expected = "${GuestPorts.services(environment)}\n"
            if (!portFile.isFile || runCatching { portFile.readText() }.getOrNull() != expected) {
                portFile.writeText(expected)
            }
            serviceDirectories[environment] = this
        }
    }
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

/**
 * One PRoot guest: Alpine and Ubuntu differ in their root and in the mounts a login shell adds
 * (phone storage is Alpine-only), not in the commands or the tool set. The setup script and the
 * Oxmgr tools are the same files in both, so a mission is one `when` for every distro.
 */
private class GuestLauncher(
    private val environment: Environment,
    private val root: () -> File,
    private val proot: PRootCommand,
    private val assets: AssetStaging,
    private val serviceDirectory: File,
    private val execDirectory: File,
    private val awaitExecSocketReady: () -> Unit,
    private val sshAddress: () -> String?,
    private val extraMounts: (Mission) -> Mount? = { null },
) : EnvironmentLauncher {
    private val setup by lazy {
        listOf(
            tool("guest-bootstrap.sh", "ghost-guest-bootstrap"),
            tool("guest-prerequisites.sh", "guest-prerequisites"),
            tool("mise-bootstrap.sh", "mise-bootstrap"),
        )
    }
    private val tools by lazy {
        listOf(
            tool("oxmgr-cli", "oxmgr"),
            tool("oxmgr-bin", ".ghost-oxmgr"),
            Mount(serviceDirectory.path, "/run/ghost-terminal-services"),
            Mount(execDirectory.path, GuestPorts.EXEC_GUEST_DIR),
            tool("ghost-ssh"),
            tool("ghost-rsh"),
        )
    }

    override fun launch(mission: Mission): Launch {
        if (mission != Mission.SetupTools) awaitExecSocketReady()
        val command = when (mission) {
            Mission.LoginShell -> GuestCommands.login()
            Mission.ServeSsh -> GuestCommands.ssh(environment, sshAddress())
            Mission.ManageServices -> GuestCommands.manageServices()
            Mission.SetupTools -> GuestCommands.setup()
        }
        return proot.launch(environment, root(), command) {
            val mounted = if (mission == Mission.SetupTools) setup else tools
            mounted + listOfNotNull(extraMounts(mission))
        }
    }

    private fun tool(asset: String, command: String = asset): Mount =
        Mount(assets.file(asset, executable = true).path, "/usr/local/bin/$command")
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
    private val agentSkill by lazy { assets.file("ghost-tools-skill.md") }
    private val skill by lazy { assets.file("terminal-config-skill.md") }

    /** The shared Zsh settings, written once so a guest edit is never overwritten. */
    private val shellConfiguration by lazy {
        assets.fileOnce("ghost-shell.zsh", File(dotfiles, "ghost-shell.zsh"))
    }

    /** The config, the helper and the shared shell settings every PRoot distro gets. */
    private val guestTools by lazy {
        check(shellConfiguration.isFile) { "Could not stage the shared shell configuration." }
        guestConfigMounts(configDirectory = configDirectory, helper = helper, dotfiles = dotfiles) +
            Mount(assets.file("ghost-tools", executable = true).path, "/usr/local/bin/ghost-tools")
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
        GuestTools.prepareForLaunch(
            root = root,
            alpine = environment == Environment.Alpine,
            configDirectory = configDirectory,
            skills = listOf("terminal-config" to skill, "ghost-tools" to agentSkill),
        )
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
                Mount("/dev"), Mount("/proc"), Mount("/sys"), Mount(pastedImages.path, LocalImageStore.GUEST_PATH),
            ) + guestTools + extraMounts(),
            command = listOf("-w", "/root") + command,
        )
    }
}

/**
 * Copies an asset into `filesDir` atomically when the APK version or update time changes (or the
 * staged copy is missing/non-executable), so warm app launches skip re-extracting unchanged APK
 * binaries while upgrades and recovery always refresh them.
 */
internal class AssetStaging(
    private val targetDir: File,
    private val openAsset: (String) -> InputStream,
    private val apkStamp: () -> String?,
) {
    constructor(context: Context) : this(
        targetDir = context.filesDir,
        openAsset = { context.assets.open(it) },
        apkStamp = { readApkStamp(context) },
    )

    private val currentStamp: String? by lazy(apkStamp)
    private val manifestFile = File(targetDir, ".asset-stamps")
    private val stagedStamps: MutableMap<String, String> by lazy { loadManifest() }

    /**
     * Writes [asset] to [target] only when it is absent, so a file the user edits in a guest keeps
     * the edit across app restarts and upgrades.
     */
    @Synchronized
    fun fileOnce(asset: String, target: File): File {
        if (target.isFile) return target
        val staged = File.createTempFile("$asset-", ".tmp", target.parentFile)
        try {
            openAsset(asset).use { source ->
                staged.outputStream().use { source.copyTo(it) }
            }
            Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
        return target
    }

    @Synchronized
    fun file(asset: String, executable: Boolean = false): File {
        val target = File(targetDir, asset)
        val stamp = currentStamp
        if (stamp != null && stagedStamps[asset] == stamp &&
            target.isFile && (!executable || target.canExecute())
        ) {
            return target
        }
        val staged = File.createTempFile("$asset-", ".tmp", targetDir)
        try {
            openAsset(asset).use { source ->
                staged.outputStream().use { source.copyTo(it) }
            }
            if (executable) check(staged.setExecutable(true, true)) { "Could not make $asset executable." }
            Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
        if (stamp != null) {
            stagedStamps[asset] = stamp
            saveManifest()
        }
        return target
    }

    private fun loadManifest(): MutableMap<String, String> {
        val result = mutableMapOf<String, String>()
        if (!manifestFile.isFile) return result
        runCatching {
            val content = String(Files.readAllBytes(manifestFile.toPath()), Charsets.UTF_8)
            for (line in content.lineSequence()) {
                val sep = line.indexOf('=')
                if (sep > 0) result[line.substring(0, sep)] = line.substring(sep + 1)
            }
        }
        return result
    }

    private fun saveManifest() {
        runCatching {
            targetDir.mkdirs()
            val staged = File.createTempFile(".asset-stamps-", ".tmp", targetDir)
            try {
                val body = buildString {
                    for ((name, stamp) in stagedStamps) {
                        append(name).append('=').append(stamp).append('\n')
                    }
                }
                Files.write(staged.toPath(), body.toByteArray(Charsets.UTF_8))
                Files.move(staged.toPath(), manifestFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                staged.delete()
            }
        }
    }
}

private fun readApkStamp(context: Context): String? = runCatching {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        info.versionCode.toLong()
    }
    "$versionCode:${info.lastUpdateTime}"
}.getOrNull()
