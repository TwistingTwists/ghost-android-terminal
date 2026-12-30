package dev.local.ghostterm.link

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.local.ghostterm.core.GuestPorts
import dev.local.ghostterm.core.config.DevicesConfig
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkOp
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_HANDSHAKE_BYTES = 24 * 1024
private const val HANDSHAKE_PEEK_CHUNK = 8 * 1024
private const val MAX_ERR_BYTES = 8 * 1024
private const val HANDSHAKE_TIMEOUT_MS = 10_000
private const val MAX_CONCURRENT_EXECS = 8
private const val READY_WAIT_TIMEOUT_MS = 2_000L
private const val FRAME_ERR: Byte = 6

/**
 * Explicit lifecycle state machine for [LinkExecSocket]:
 *
 * ```
 *   Stopped --[startAsync]--> Starting(gen, signal, job) --[open ok]--> Running(signal, handle)
 *      ^     \                                      |                       |
 *      |      +-[start]-----> Starting(gen, signal) +-[fail/cancel]---------+
 *      +-------------------------[stop]-------------+-----------------------+
 * ```
 *
 * Each start cycle creates a fresh readiness signal so `stop()` -> `startAsync()` / `start()`
 * restarts cleanly. Cancelling the launch scope/job completes the signal with `false` so
 * [awaitReady] and [awaitReadyBlocking] can never hang.
 */
internal class ExecSocketLifecycle<H : Any>(
    private val open: () -> H?,
    private val close: (H) -> Unit,
) {
    private class StartSignal {
        val deferred = CompletableDeferred<Boolean>()
        private val latch = CountDownLatch(1)
        @Volatile private var ready = false

        fun complete(value: Boolean) {
            if (deferred.complete(value)) {
                ready = value
                latch.countDown()
            }
        }

        fun awaitBlocking(timeoutMs: Long): Boolean {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return false
            return ready
        }
    }

    private sealed interface State<out H> {
        data object Stopped : State<Nothing>
        data class Starting(
            val generation: Long,
            val signal: StartSignal,
            var job: Job? = null,
        ) : State<Nothing>
        data class Running<H>(
            val signal: StartSignal,
            val handle: H,
        ) : State<H>
    }

    private val lock = Any()
    private val ioLock = Any()
    private var generation = 0L
    private var state: State<H> = State.Stopped

    fun startAsync(scope: CoroutineScope, dispatcher: CoroutineDispatcher): Job {
        val starting = synchronized(lock) {
            when (val current = state) {
                is State.Running -> return CompletableDeferred(Unit)
                is State.Starting -> {
                    val existing = current.job
                    if (existing != null && existing.isActive) return existing
                    current.signal.complete(false)
                    newStartingLocked()
                }
                State.Stopped -> newStartingLocked()
            }
        }
        val job = scope.launch(dispatcher) {
            runStart(starting)
        }
        val shouldCancel = synchronized(lock) {
            if (state === starting) {
                starting.job = job
                false
            } else {
                true
            }
        }
        if (shouldCancel) job.cancel()
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                synchronized(lock) {
                    if (state === starting) state = State.Stopped
                }
                starting.signal.complete(false)
            }
        }
        return job
    }

    fun start(): Boolean {
        val previousJob: Job?
        val previousSignal: StartSignal?
        val starting = synchronized(lock) {
            when (val current = state) {
                is State.Running -> return true
                is State.Starting -> {
                    previousJob = current.job
                    previousSignal = current.signal
                    newStartingLocked()
                }
                State.Stopped -> {
                    previousJob = null
                    previousSignal = null
                    newStartingLocked()
                }
            }
        }
        previousJob?.cancel()
        previousSignal?.complete(false)
        return runStart(starting)
    }

    suspend fun awaitReady(): Boolean {
        val deferred = synchronized(lock) {
            when (val current = state) {
                is State.Running -> current.signal.deferred
                is State.Starting -> current.signal.deferred
                State.Stopped -> return false
            }
        }
        return deferred.await()
    }

    fun awaitReadyBlocking(timeoutMs: Long = READY_WAIT_TIMEOUT_MS): Boolean {
        val signal = synchronized(lock) {
            when (val current = state) {
                is State.Running -> return true
                is State.Starting -> current.signal
                State.Stopped -> return false
            }
        }
        return signal.awaitBlocking(timeoutMs)
    }

    fun stop() {
        val toClose: H?
        val toCancel: Job?
        val toFail: StartSignal?
        synchronized(lock) {
            when (val current = state) {
                State.Stopped -> return
                is State.Starting -> {
                    state = State.Stopped
                    toClose = null
                    toCancel = current.job
                    toFail = current.signal
                }
                is State.Running -> {
                    state = State.Stopped
                    toClose = current.handle
                    toCancel = null
                    toFail = null
                }
            }
        }
        toCancel?.cancel()
        toFail?.complete(false)
        if (toClose != null) {
            synchronized(ioLock) { runCatching { close(toClose) } }
        }
    }

    private fun newStartingLocked(): State.Starting {
        val starting = State.Starting(++generation, StartSignal())
        state = starting
        return starting
    }

    private fun runStart(starting: State.Starting): Boolean {
        synchronized(ioLock) {
            if (synchronized(lock) { state !== starting }) {
                starting.signal.complete(false)
                return false
            }
            val opened = runCatching { open() }.getOrNull()
            var orphan: H? = null
            val succeeded = synchronized(lock) {
                if (opened != null && state === starting) {
                    state = State.Running(starting.signal, opened)
                    true
                } else {
                    if (state === starting) state = State.Stopped
                    orphan = opened
                    false
                }
            }
            orphan?.let { runCatching { close(it) } }
            starting.signal.complete(succeeded)
            return succeeded
        }
    }
}

/**
 * Private abstract Unix socket allowing Ghost Terminal's own PRoot guests (`ghost-rsh`) to run
 * 8-bit clean remote commands (`ghost/exec/1`) over paired Iroh hosts.
 *
 * Security boundary:
 *  - Per-launch 128-bit random abstract socket name published only in `<filesDir>/exec/socket`
 *    (`0600`, mounted into PRoot at `/run/ghost-terminal-exec`) prevents squatting and MITM.
 *  - Kernel `SO_PEERCRED` proves the client shares Ghost Terminal's Android UID.
 *  - Biometric-protected identities only work while unlocked in Ghost Link, and enabling or
 *    resetting the identity immediately zeroes any cached plaintext access.
 */
internal class LinkExecSocket(
    private val context: Context,
    private val vault: Vault,
    private val deviceNames: StateFlow<DevicesConfig> = MutableStateFlow(DevicesConfig()),
) {
    private class ActiveServer(
        val listener: LocalServerSocket,
        val pool: ExecutorService,
    )

    private val execDirectory = File(context.filesDir, GuestPorts.EXEC_DIR_NAME)
    private val socketFile = File(execDirectory, "socket")
    private val unlocked = AtomicReference<LinkAccess?>(null)
    private var sharedPlain: LinkAccess? = null
    private val lifecycle = ExecSocketLifecycle(
        open = ::openServer,
        close = ::closeServer,
    )

    @Synchronized
    fun setUnlockedAccess(access: LinkAccess?) {
        unlocked.set(access)
        closePlainLocked()
    }

    @Synchronized
    fun clearPlainAccess() {
        closePlainLocked()
    }

    /** Starts the abstract Unix socket on [dispatcher] so cold app launch never blocks the main thread. */
    fun startAsync(scope: CoroutineScope, dispatcher: CoroutineDispatcher): Job =
        lifecycle.startAsync(scope, dispatcher)

    suspend fun awaitReady(): Boolean = lifecycle.awaitReady()

    fun awaitReadyBlocking(timeoutMs: Long = READY_WAIT_TIMEOUT_MS): Boolean =
        lifecycle.awaitReadyBlocking(timeoutMs)

    fun start() {
        lifecycle.start()
    }

    fun stop() {
        lifecycle.stop()
        synchronized(this) { closePlainLocked() }
    }

    private fun openServer(): ActiveServer? {
        val nonce = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val socketName = "${context.packageName}.exec.$nonce"
        val server = runCatching { LocalServerSocket(socketName) }.getOrNull() ?: return null
        if (!runCatching { publishSocketName(socketName) }.isSuccess) {
            runCatching { server.close() }
            return null
        }
        val workers = Executors.newFixedThreadPool(MAX_CONCURRENT_EXECS)
        val acceptThread = Thread({
            try {
                while (true) {
                    val client = server.accept()
                    workers.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                // Socket closed on shutdown.
            }
        }, "ghost-exec-accept")
        acceptThread.isDaemon = true
        acceptThread.start()
        return ActiveServer(server, workers)
    }

    private fun closeServer(active: ActiveServer) {
        runCatching { active.listener.close() }
        runCatching { active.pool.shutdownNow() }
        runCatching { socketFile.delete() }
    }

    private fun closePlainLocked() {
        runCatching { sharedPlain?.close() }
        sharedPlain = null
    }

    private fun publishSocketName(socketName: String) {
        execDirectory.mkdirs()
        execDirectory.setReadable(false, false)
        execDirectory.setWritable(false, false)
        execDirectory.setExecutable(false, false)
        execDirectory.setReadable(true, true)
        execDirectory.setWritable(true, true)
        execDirectory.setExecutable(true, true)
        val staged = File.createTempFile("socket-", ".tmp", execDirectory)
        try {
            staged.writeText("$socketName\n", Charsets.UTF_8)
            staged.setReadable(false, false)
            staged.setWritable(false, false)
            staged.setReadable(true, true)
            staged.setWritable(true, true)
            Files.move(staged.toPath(), socketFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            staged.delete()
        }
    }

    private fun handleClient(client: LocalSocket) {
        client.use { socket ->
            if (socket.peerCredentials.uid != Process.myUid()) return
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val request = try {
                JSONObject(readLineBounded(socket))
            } catch (failure: Exception) {
                writeReply(socket, JSONObject().put("ok", false).put("error", failure.message ?: "Bad request"))
                return
            }

            if (request.optBoolean("list", false)) {
                val hosts = runCatching { effectiveHosts() }.getOrElse {
                    writeReply(socket, JSONObject().put("ok", false).put("error", "Could not read paired hosts."))
                    return
                }
                val list = JSONArray().apply {
                    hosts.forEach { put(JSONObject().put("id", it.id).put("label", it.label)) }
                }
                writeReply(socket, JSONObject().put("ok", true).put("hosts", list))
                return
            }

            val hostQuery = request.optString("host").trim()
            val command = request.optString("cmd")
            if (hostQuery.isEmpty() || command.isEmpty()) {
                writeReply(socket, JSONObject().put("ok", false).put("error", "Missing host or command."))
                return
            }

            val host = try {
                resolveHost(effectiveHosts(), hostQuery)
            } catch (failure: Exception) {
                writeReply(socket, JSONObject().put("ok", false).put("error", failure.message ?: "Unknown host."))
                return
            }

            val access = try {
                acquireAccess()
            } catch (failure: Exception) {
                writeReply(socket, JSONObject().put("ok", false).put("error", failure.message ?: "Ghost Link is locked."))
                return
            }

            socket.soTimeout = 0
            writeReply(socket, JSONObject().put("ok", true))
            val dup = ParcelFileDescriptor.dup(socket.fileDescriptor)
            try {
                access.call(host.ticket, LinkOp.Exec, command, dup.fd, -1)
            } catch (failure: Exception) {
                writeErrFrame(socket, failure.message ?: "Exec connection failed.")
            } finally {
                runCatching { dup.close() }
            }
        }
    }

    private fun effectiveHosts(): List<Host> {
        val names = deviceNames.value
        return vault.hosts().map { it.withLocalNames(names) }
    }

    @Synchronized
    private fun acquireAccess(): LinkAccess {
        unlocked.get()?.let { return it }
        if (vault.protected()) {
            closePlainLocked()
            throw IllegalStateException("Ghost Link is locked. Unlock Ghost Link in the app first.")
        }
        return sharedPlain ?: LinkAccess(vault.secret(), io = vault.io).also { sharedPlain = it }
    }

    private fun writeReply(socket: LocalSocket, payload: JSONObject) {
        runCatching {
            val out = socket.outputStream
            out.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    private fun writeErrFrame(socket: LocalSocket, message: String) {
        runCatching {
            val bytes = message.toByteArray(Charsets.UTF_8).let {
                if (it.size <= MAX_ERR_BYTES) it else it.copyOf(MAX_ERR_BYTES)
            }
            val header = ByteBuffer.allocate(5).put(FRAME_ERR).putInt(bytes.size).array()
            val out = socket.outputStream
            out.write(header)
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()
        }
    }

    private fun readLineBounded(socket: LocalSocket): String {
        val fd = socket.fileDescriptor
        val input = socket.inputStream
        if (fd == null || !fd.valid()) return readLineBoundedFallback(input)
        return readHandshakeLine(
            peek = { buffer, length -> peekSocket(fd, buffer, length) },
            read = { buffer, offset, length -> input.read(buffer, offset, length) },
        )
    }

    private fun peekSocket(fd: FileDescriptor, buffer: ByteArray, length: Int): Int {
        while (true) {
            try {
                return Os.recvfrom(fd, buffer, 0, length, OsConstants.MSG_PEEK, null)
            } catch (err: ErrnoException) {
                if (err.errno == OsConstants.EINTR) continue
                if (err.errno == OsConstants.EAGAIN) {
                    throw SocketTimeoutException("Handshake timed out.")
                }
                throw err.rethrowAsIOException()
            }
        }
    }

    private fun readLineBoundedFallback(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (out.size() < MAX_HANDSHAKE_BYTES) {
            val byte = input.read()
            if (byte < 0) break
            if (byte == '\n'.code) return out.toString(Charsets.UTF_8.name())
            out.write(byte)
        }
        throw IllegalArgumentException("Handshake too large or incomplete.")
    }
}

/**
 * Reads a newline-terminated handshake line using [peek] + exact [read] without ever consuming
 * bytes past the first `'\n'`. Required because the raw socket FD is handed to Rust `exec_io::run`
 * immediately after the handshake, and pipelining clients may have already sent stdin frames.
 */
internal fun readHandshakeLine(
    peek: (ByteArray, Int) -> Int,
    read: (ByteArray, Int, Int) -> Int,
    maxBytes: Int = MAX_HANDSHAKE_BYTES,
    chunkSize: Int = HANDSHAKE_PEEK_CHUNK,
): String {
    val chunk = ByteArray(minOf(chunkSize, maxBytes))
    var out: ByteArrayOutputStream? = null
    var total = 0
    while (total < maxBytes) {
        val limit = minOf(chunk.size, maxBytes - total)
        val peeked = peek(chunk, limit)
        if (peeked <= 0) break
        var nl = -1
        for (i in 0 until peeked) {
            if (chunk[i] == '\n'.code.toByte()) {
                nl = i
                break
            }
        }
        val toConsume = if (nl >= 0) nl + 1 else peeked
        var consumed = 0
        while (consumed < toConsume) {
            val n = read(chunk, consumed, toConsume - consumed)
            if (n <= 0) throw IllegalArgumentException("Handshake too large or incomplete.")
            consumed += n
        }
        if (nl >= 0) {
            return if (out == null) {
                String(chunk, 0, nl, Charsets.UTF_8)
            } else {
                out.write(chunk, 0, nl)
                out.toString(Charsets.UTF_8.name())
            }
        }
        val buffer = out ?: ByteArrayOutputStream(minOf(maxBytes, maxOf(peeked * 2, 256))).also { out = it }
        buffer.write(chunk, 0, peeked)
        total += peeked
    }
    throw IllegalArgumentException("Handshake too large or incomplete.")
}

/** Resolves a paired host by exact label (case-insensitive) or unambiguous ID prefix. */
internal fun resolveHost(hosts: List<Host>, query: String): Host {
    val exactLabel = hosts.filter { it.label.equals(query, ignoreCase = true) }
    if (exactLabel.size == 1) return exactLabel.first()
    if (exactLabel.size > 1) throw IllegalArgumentException("Host label `$query` is ambiguous; use its host ID.")

    val byId = hosts.filter { it.id.startsWith(query, ignoreCase = true) }
    if (byId.size == 1) return byId.first()
    if (byId.size > 1) throw IllegalArgumentException("Host ID prefix `$query` matches multiple hosts.")

    val known = hosts.joinToString(", ") { it.label }.ifEmpty { "none paired" }
    throw IllegalArgumentException("Unknown host `$query` (paired: $known).")
}
