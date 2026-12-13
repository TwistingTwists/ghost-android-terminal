package dev.local.ghostterm.core

import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

fun interface SetupStep {
    suspend fun run(environment: Environment, progress: (String) -> Unit)
}

class DistroStore(
    private val directory: File,
    private val scope: CoroutineScope,
    private val bootstrap: SetupStep,
    private val chmod: (String, Int) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : Distros {
    private data class Work(val result: Deferred<DistroState>, val includesSetup: Boolean)
    private data class Image(val url: String, val sha256: String)

    private val images = mapOf(
        Environment.Alpine to Image(
            "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/alpine-minirootfs-3.24.4-aarch64.tar.gz",
            "4b14c18f7e90a063b61462ea1462a5732c154bf6adad594974fe6487cd98a8de",
        ),
        Environment.Ubuntu to Image(
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
            "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
        ),
    )
    private val jobs = mutableMapOf<Environment, Work>()
    private val current = MutableStateFlow(images.keys.associateWith(::onDisk))
    override val states = current.asStateFlow()

    private fun root(environment: Environment) = distroRoot(directory, environment)

    /** One marker per distro root; the name is the setup contract, the root is the distro. */
    private fun marker(environment: Environment) = File(root(environment), ".ghost-terminal-setup-v1")

    private fun onDisk(environment: Environment): DistroState = when {
        !root(environment).isDirectory -> DistroState.Absent
        !marker(environment).isFile -> DistroState.NeedsSetup
        else -> DistroState.Ready
    }

    // The v1 control protocol starts an archive install and returns immediately.
    fun installArchive(environment: Environment) { start(environment, setup = false) }

    override suspend fun ready(environment: Environment, rerunSetup: Boolean): DistroState {
        if (environment == Environment.Android) return DistroState.Ready
        val work = start(environment, setup = true, rerunSetup) ?: return onDisk(environment)
        val result = work.result.await()
        return if (!work.includesSetup && result == DistroState.NeedsSetup) ready(environment, rerunSetup)
        else result
    }

    @Synchronized
    private fun start(environment: Environment, setup: Boolean, rerunSetup: Boolean = false): Work? {
        val image = requireNotNull(images[environment]) { "Choose Alpine or Ubuntu." }
        jobs[environment]?.let { return it }

        val initial = onDisk(environment)
        val includesSetup = setup && environment != Environment.Android
        val wasReady = initial == DistroState.Ready
        val needsSetup = includesSetup && (!wasReady || rerunSetup)
        if (initial != DistroState.Absent && !needsSetup) return null
        val setupStage = "Preparing ${environment.label}".takeIf { needsSetup }
        update(environment, if (initial == DistroState.Absent) DistroState.Installing("Downloading", setupStage = setupStage)
            else DistroState.SettingUp(checkNotNull(setupStage), wasReady))

        val result = scope.async(io, start = CoroutineStart.LAZY) {
            try {
                if (initial == DistroState.Absent) install(environment, image, setupStage)
                if (needsSetup) {
                    bootstrap.run(environment) { stage -> update(environment, DistroState.SettingUp(stage, wasReady)) }
                    currentCoroutineContext().ensureActive()
                    check(marker(environment).createNewFile() || marker(environment).isFile) {
                        "Could not save ${environment.label} setup status."
                    }
                }
                onDisk(environment)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val disk = onDisk(environment)
                DistroState.Failed(
                    failure.message ?: if (disk == DistroState.Absent) "Installation failed." else "${environment.label} setup failed.",
                    installed = disk != DistroState.Absent,
                    wasReady = disk.isReady,
                )
            }.also { state ->
                synchronized(this@DistroStore) {
                    update(environment, state)
                    jobs.remove(environment)
                }
            }
        }
        val work = Work(result, includesSetup)
        jobs[environment] = work
        result.invokeOnCompletion { error ->
            synchronized(this) {
                if (error != null && jobs[environment] === work) {
                    update(environment, onDisk(environment))
                    jobs.remove(environment)
                }
            }
        }
        result.start()
        return work
    }

    @Synchronized
    override fun cancel(environment: Environment) {
        jobs[environment]?.result?.cancel()
    }

    private suspend fun install(environment: Environment, image: Image, setupStage: String?) {
        val staging = File(directory, ".${environment.name.lowercase()}")
        val archive = File(staging, "rootfs.tar.gz")
        val unpacked = File(staging, "root")
        try {
            removeTree(staging)
            check(unpacked.mkdirs()) { "Could not create a distro directory." }
            download(image, archive) { bytes, total ->
                update(environment, DistroState.Installing("Downloading", bytes, total, setupStage))
            }
            update(environment, DistroState.Installing("Extracting", setupStage = setupStage))
            extract(archive, unpacked.toPath())
            prepare(unpacked)
            currentCoroutineContext().ensureActive()
            Files.move(unpacked.toPath(), root(environment).toPath(), ATOMIC_MOVE)
        } finally {
            runCatching { removeTree(staging) }
        }
    }

    private fun update(environment: Environment, state: DistroState) {
        current.update { it + (environment to state) }
    }

    private suspend fun download(image: Image, archive: File, progress: (Long, Long?) -> Unit) {
        val connection = httpConnection(image.url)
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        val hash = MessageDigest.getInstance("SHA-256")
        try {
            check(connection.responseCode == 200) { "Download returned HTTP ${connection.responseCode}." }
            check(connection.url.protocol == "https") { "Download needs HTTPS." }
            val total = connection.contentLengthLong.takeIf { it > 0 }
            var bytes = 0L
            var lastUpdate = 0L
            connection.inputStream.use { input ->
                archive.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                        check(bytes <= 256L * 1024 * 1024) { "Distro archive is too large." }
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        if (bytes - lastUpdate >= 256 * 1024) {
                            progress(bytes, total)
                            lastUpdate = bytes
                        }
                    }
                }
            }
            check(hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == image.sha256) {
                "The distro archive failed verification."
            }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun extract(archive: File, root: Path) {
        val hardLinks = mutableListOf<Pair<Path, Path>>()
        val directoryModes = mutableListOf<Pair<Path, Int>>()
        var expanded = 0L
        TarArchiveInputStream(GZIPInputStream(archive.inputStream().buffered())).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = input.nextEntry ?: break
                val path = archivePath(root, entry.name)
                if (path == root) continue
                makeParents(root, path.parent)
                when {
                    entry.isDirectory -> {
                        if (!Files.exists(path, NOFOLLOW_LINKS)) Files.createDirectory(path)
                        require(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Conflicting archive directory." }
                        directoryModes += path to entry.mode
                    }
                    entry.isSymbolicLink -> Files.createSymbolicLink(path, root.fileSystem.getPath(entry.linkName))
                    entry.isLink -> hardLinks += path to archivePath(root, entry.linkName)
                    entry.isFile -> {
                        expanded += entry.size
                        require(expanded <= 1024L * 1024 * 1024) { "Expanded distro is too large." }
                        Files.createFile(path)
                        Files.newOutputStream(path).use { output -> input.copyTo(output) }
                        chmod(path.toString(), (entry.mode and 0x1ff) or 0x180)
                    }
                }
            }
        }
        for ((path, target) in hardLinks) {
            makeParents(root, target.parent)
            require(Files.isRegularFile(target, NOFOLLOW_LINKS)) { "Invalid archive hard link." }
            // Android's app sandbox can deny hard links even inside app-private storage.
            Files.createSymbolicLink(path, path.parent.relativize(target))
        }
        for ((path, mode) in directoryModes.asReversed()) {
            chmod(path.toString(), (mode and 0x1ff) or 0x1c0)
        }
    }

    private fun archivePath(root: Path, name: String): Path =
        root.resolve(name).normalize().also {
            require(!name.startsWith("/") && it.startsWith(root)) { "Archive path leaves the distro." }
        }

    private fun makeParents(root: Path, parent: Path) {
        var path = root
        for (part in root.relativize(parent)) {
            path = path.resolve(part)
            if (!Files.exists(path, NOFOLLOW_LINKS)) Files.createDirectory(path)
            require(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Archive path traverses a link." }
        }
    }

    private fun prepare(root: File) {
        val rootPath = root.toPath()
        listOf("etc", "root", "tmp", "proc", "dev", "sys").forEach { makeParents(rootPath, rootPath.resolve(it)) }
        val resolv = rootPath.resolve("etc/resolv.conf")
        Files.deleteIfExists(resolv)
        Files.write(resolv, "nameserver 1.1.1.1\nnameserver 8.8.8.8\n".toByteArray())
        val prompt = rootPath.resolve("root/.profile")
        if (!Files.exists(prompt, NOFOLLOW_LINKS)) Files.write(prompt, "export PS1='# '\n".toByteArray())
    }

    private fun removeTree(directory: File) {
        if (!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) return
        Files.walk(directory.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
        }
    }
}

/**
 * The HTTP connection behind [url], or a failure that says what went wrong.
 *
 * Every download in this project pins an `https` URL, so a connection that is not an
 * [HttpURLConnection] means the URL is not the one this code was written for. A plain cast reports
 * that as a `ClassCastException` naming two types nobody can act on; this names the URL instead.
 */
fun httpConnection(url: String): HttpURLConnection =
    URI(url).toURL().openConnection() as? HttpURLConnection
        ?: error("Download did not open an HTTP connection for $url.")

fun distroRoot(directory: File, environment: Environment): File =
    File(directory, environment.name.lowercase())
