package dev.local.ghostterm.runtime

import android.content.Context
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.CellRange
import dev.local.ghostterm.core.CursorStyle
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.KeyModifiers
import dev.local.ghostterm.core.Shell
import dev.local.ghostterm.core.SelectionEdit
import dev.local.ghostterm.core.ShellProvider
import dev.local.ghostterm.core.TerminalKey
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class LocalShells(
    private val context: Context,
    private val distros: DistroStore,
    private val phoneStorage: PhoneStorage,
) : ShellProvider {
    private val libraryDir = File(context.applicationInfo.nativeLibraryDir)
    private val home = File(context.filesDir, "home").apply { mkdirs() }
    private val pastedImages = File(context.filesDir, PastedImages.DIRECTORY).apply { mkdirs() }
    private val temp = File(context.cacheDir, "proot").apply { mkdirs() }
    private val sshTool by lazy { "--bind=${stageExecutable("ghost-ssh").path}:/usr/local/bin/ghost-ssh!" }
    private val catalogTool by lazy {
        "--bind=${stageExecutable("ghost-android-mcp").path}:/usr/local/bin/ghost-android-mcp!"
    }
    private val alpineBootstrap by lazy {
        "--bind=${stageExecutable("alpine-bootstrap.sh").path}:/usr/local/bin/ghost-alpine-bootstrap!"
    }
    private val serviceManagerTools by lazy {
        mapOf(
            "oxmgr-cli" to "oxmgr",
            "oxmgr-bin" to ".ghost-oxmgr",
        ).map { (asset, executable) ->
            "--bind=${stageExecutable(asset).path}:/usr/local/bin/$executable!"
        }
    }
    private val servicePorts = mapOf(Environment.Alpine to 4750)
    private val serviceDirectories by lazy {
        servicePorts.mapValues { (environment, port) ->
            File(context.filesDir, "services/${environment.name.lowercase()}").apply {
                mkdirs()
                File(this, "port").writeText("$port\n")
            }
        }
    }

    fun backgroundServices(): Map<Environment, BackgroundServices> =
        serviceDirectories.mapValues { (environment, directory) ->
            BackgroundServices(directory) {
                launch(environment, Grid(120, 12), listOf("/usr/local/bin/oxmgr", "--ghost-terminal-service"))
            }
        }

    private fun stageExecutable(asset: String): File {
        val executable = File(context.filesDir, asset)
        val staged = File.createTempFile("$asset-", ".tmp", context.filesDir)
        try {
            context.assets.open(asset).use { source ->
                staged.outputStream().use { source.copyTo(it) }
            }
            check(staged.setExecutable(true, true)) { "Could not make $asset executable." }
            Files.move(staged.toPath(), executable.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
        return executable
    }

    override fun create(environment: Environment, grid: Grid): Shell =
        launch(environment, grid, listOf("/bin/sh", "-l"))

    fun bootstrapAlpine(): Shell = launch(
        Environment.Alpine, Grid(120, 24), listOf("/bin/sh", "/usr/local/bin/ghost-alpine-bootstrap"),
        bootstrap = true,
    )

    fun openAlpineCommand(command: List<String>): Shell = launch(Environment.Alpine, Grid(80, 24), command)

    private fun launch(environment: Environment, grid: Grid, guestCommand: List<String>, bootstrap: Boolean = false): Shell {
        val command: List<String>
        val variables = mutableMapOf(
            "TERM" to "xterm-256color",
            "COLORTERM" to "truecolor",
            "LANG" to "C.UTF-8",
            "HOME" to home.path,
            "TMPDIR" to temp.path,
            "PATH" to "/system/bin:/system/xbin",
        )
        if (environment == Environment.Android) {
            command = listOf("/system/bin/sh", "-c", "cd \"\$HOME\" && exec /system/bin/sh -i")
        } else {
            val root = distros.root(environment)
            check(root.isDirectory) { "Install ${environment.label} first." }
            val proot = File(libraryDir, "libproot.so")
            val loader = File(libraryDir, "libproot-loader.so")
            check(proot.canExecute() && loader.canExecute()) { "The APK is missing the PRoot runtime." }
            variables.putAll(
                mapOf(
                    "LD_LIBRARY_PATH" to libraryDir.path,
                    "PROOT_LOADER" to loader.path,
                    "PROOT_TMP_DIR" to temp.path,
                    "PROOT_NO_SECCOMP" to "1",
                    "HOME" to "/root",
                    "USER" to "root",
                    "SHELL" to "/bin/sh",
                    "TMPDIR" to "/tmp",
                    "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                ),
            )
            command = buildList {
                addAll(listOf(proot.path, "--kill-on-exit", "--link2symlink", "-0", "-r", root.path))
                addAll(listOf("-b", "/dev", "-b", "/proc", "-b", "/sys"))
                add("--bind=${pastedImages.path}:${PastedImages.GUEST_PATH}!")
                serviceDirectories[environment]?.let { directory ->
                    addAll(serviceManagerTools)
                    add("--bind=${directory.path}:/run/ghost-terminal-services!")
                }
                if (environment == Environment.Alpine) {
                    add(sshTool)
                    add(catalogTool)
                    if (bootstrap) add(alpineBootstrap)
                    else phoneStorage.sharedDirectory()?.let { add("--bind=${it.path}:${PhoneStorage.ALPINE_PATH}!") }
                }
                addAll(listOf("-w", "/root"))
                addAll(guestCommand)
            }
        }
        val (fd, pid) = Native.spawn(command.toTypedArray(), variables.map { "${it.key}=${it.value}" }.toTypedArray(),
            grid.columns, grid.rows)
        return try {
            PtyShell(fd, pid, Native.create(fd, grid.columns, grid.rows), grid)
        } catch (failure: Exception) {
            Native.reap(fd, pid, true)
            throw failure
        }
    }
}

private class PtyShell(
    private val fd: Int,
    private val pid: Int,
    private var handle: Long,
    private var grid: Grid,
) : Shell {
    private val lock = Any()
    @Volatile private var stopping = false
    private var started = false
    private var ended = false
    private val latest = MutableStateFlow(Frame(emptyList(), 0xff101214.toInt(), null))
    override val frame = latest.asStateFlow()

    override fun start(onExit: (Int) -> Unit) {
        synchronized(lock) {
            check(!started)
            publish()
            thread(name = "terminal-$pid", isDaemon = true) {
                try {
                    while (!stopping) {
                        val ready = Native.pump(handle)
                        if (ready == 0) continue
                        val count = synchronized(lock) {
                            val result = if (ready < 0) -1 else Native.consume(handle)
                            if (result != 0) publish()
                            result
                        }
                        if (count < 0) break
                        Thread.sleep(16)
                    }
                } finally {
                    synchronized(lock) {
                        ended = true
                        if (stopping) destroyEngine()
                    }
                    onExit(Native.reap(fd, pid, stopping))
                }
            }
            started = true
        }
    }

    override fun close() {
        stopping = true
        synchronized(lock) {
            if ((!started || ended) && handle != 0L) {
                destroyEngine()
                if (!started) Native.reap(fd, pid, true)
            }
        }
    }

    private fun destroyEngine() {
        Native.destroy(handle)
        handle = 0
    }

    override fun send(bytes: ByteArray) = active {
        require(bytes.size <= 65_536) { "Send up to 64 KiB at a time." }
        Native.send(handle, bytes)
    }

    override fun key(key: TerminalKey, modifiers: KeyModifiers) = active {
        Native.key(handle, key.ordinal, modifiers.shift, modifiers.ctrl, modifiers.alt)
    }

    override fun paste(text: String) = active {
        val safeText = text.replace("\u001b", "").replace("\u0000", "")
        val payload = if (Native.bracketedPaste(handle)) "\u001b[200~${safeText}\u001b[201~" else safeText
        send(payload.toByteArray())
    }

    override fun resize(grid: Grid) = synchronized(lock) {
        if (this.grid != grid && handle != 0L && !stopping && !ended) {
            this.grid = grid
            Native.resize(handle, grid.columns, grid.rows, grid.cellWidth, grid.cellHeight)
            publish()
        }
    }

    override fun scroll(lines: Int) = synchronized(lock) {
        if (handle != 0L && !stopping) {
            Native.scroll(handle, lines)
            publish()
        }
    }

    override fun scrollAt(lines: Int, x: Float, y: Float) = synchronized(lock) {
        if (lines == 0 || handle == 0L || stopping) return@synchronized
        if (!ended && Native.scrollInput(handle, lines, x, y)) return@synchronized
        scroll(lines)
    }

    override fun tap(x: Float, y: Float, modifiers: KeyModifiers): Boolean = synchronized(lock) {
        handle != 0L && !stopping && !ended &&
            Native.tapInput(handle, x, y, modifiers.shift, modifiers.ctrl, modifiers.alt)
    }

    override fun selectCell(column: Int, row: Int, edit: SelectionEdit): Boolean = synchronized(lock) {
        if (handle == 0L || stopping) return false
        val selected = Native.selectCell(handle, column, row, edit.ordinal)
        publish()
        selected
    }

    override fun selectionText(): String? = synchronized(lock) {
        if (handle == 0L || stopping) null else Native.selectionText(handle)?.decodeToString()
    }

    override fun selectRange(frame: Frame, range: CellRange): Boolean = synchronized(lock) {
        if (handle == 0L || stopping || latest.value !== frame) return false
        val (start, end) = range
        val selected = Native.selectRange(handle, start.first, start.second, end.first, end.second)
        if (selected) publish()
        selected
    }

    private fun active(action: () -> Unit) = synchronized(lock) {
        check(handle != 0L && !stopping && !ended) { "This session has ended." }
        action()
    }

    private fun publish() {
        val chars = ByteBuffer.wrap(Native.frame(handle) ?: return).order(ByteOrder.nativeOrder()).asCharBuffer()
        fun number() = chars.get().code
        fun color(): Int = 0xff000000.toInt() or (number() shl 8) or number()
        val columns = number()
        val rows = number()
        val x = number()
        val y = number()
        val cursorStyle = CursorStyle.entries.getOrElse(number()) { CursorStyle.Bar }
        val cursorBlinking = number() != 0
        val background = color()
        fun endpoint(): Pair<Int, Int>? {
            val column = number()
            val row = number()
            return if (column < columns && row < rows) column to row else null
        }
        val selectionStart = endpoint()
        val selectionEnd = endpoint()
        val links = List(number()) { ByteArray(number()) { number().toByte() }.decodeToString() }
        val continuedRows = mutableSetOf<Int>()
        var lastRowWraps = false
        val cells = List(rows) { row ->
            val wrap = number()
            if (wrap and 2 != 0) continuedRows.add(row)
            if (row == rows - 1) lastRowWraps = wrap and 1 != 0
            List(columns) {
                val fg = color()
                val bg = color()
                val style = number()
                val span = number()
                val link = links.getOrNull(number() - 1)
                val length = number()
                val text = if (length == 0) "" else CharArray(length).also { chars.get(it) }.concatToString()
                Cell(text, fg, bg, style, span, link)
            }
        }
        val cursor = if (x < columns && y < rows) x to y else null
        latest.value = Frame(cells, background, cursor, cursorStyle, cursorBlinking,
            selectionStart, selectionEnd, continuedRows, lastRowWraps)
    }
}
