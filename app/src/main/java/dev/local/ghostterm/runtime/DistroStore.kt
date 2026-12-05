package dev.local.ghostterm.runtime

import android.system.Os
import dev.local.ghostterm.core.Distros
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Installation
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

internal class DistroStore(private val directory: File, private val scope: CoroutineScope) : Distros {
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
    private val jobs = mutableMapOf<Environment, Job>()
    private val state = MutableStateFlow(images.keys.associateWith { distro ->
        if (root(distro).isDirectory) Installation.Installed else Installation.Absent
    })
    override val installations = state.asStateFlow()

    fun root(environment: Environment): File = File(directory, environment.name.lowercase())

    @Synchronized
    override fun install(environment: Environment) {
        val image = requireNotNull(images[environment]) { "Choose Alpine or Ubuntu." }
        if (root(environment).isDirectory || environment in jobs) return
        update(environment, Installation.Installing("Downloading"))
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val staging = File(directory, ".${environment.name.lowercase()}")
            val archive = File(staging, "rootfs.tar.gz")
            val unpacked = File(staging, "root")
            var result: Installation = Installation.Absent
            try {
                removeTree(staging)
                check(unpacked.mkdirs()) { "Could not create a distro directory." }
                download(image, archive) { bytes, total ->
                    update(environment, Installation.Installing("Downloading", bytes, total))
                }
                update(environment, Installation.Installing("Extracting"))
                extract(archive, unpacked.toPath())
                prepare(unpacked)
                currentCoroutineContext().ensureActive()
                Files.move(unpacked.toPath(), root(environment).toPath(), ATOMIC_MOVE)
                result = Installation.Installed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                result = Installation.Failed(failure.message ?: "Installation failed.")
            } finally {
                runCatching { removeTree(staging) }
                synchronized(this@DistroStore) {
                    jobs.remove(environment)
                    update(environment, result)
                }
            }
        }
        jobs[environment] = job
        job.invokeOnCompletion {
            synchronized(this) {
                if (jobs[environment] === job) {
                    jobs.remove(environment)
                    update(environment, Installation.Absent)
                }
            }
        }
        job.start()
    }

    @Synchronized
    override fun cancel(environment: Environment) {
        jobs[environment]?.cancel()
    }

    suspend fun cancelAndJoin(environment: Environment) {
        val job = synchronized(this) { jobs[environment] }
        job?.cancelAndJoin()
    }

    private fun update(environment: Environment, installation: Installation) {
        state.update { it + (environment to installation) }
    }

    private suspend fun download(image: Image, archive: File, progress: (Long, Long?) -> Unit) {
        val connection = URI(image.url).toURL().openConnection() as HttpURLConnection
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
                        Os.chmod(path.toString(), (entry.mode and 0x1ff) or 0x180)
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
            Os.chmod(path.toString(), (mode and 0x1ff) or 0x1c0)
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
