package dev.local.ghostterm.control

import dev.local.ghostterm.core.Distros
import dev.local.ghostterm.core.Control
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.TerminalKey
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal class ControlServer(
    private val sessions: Sessions,
    private val distros: Distros,
    private val installArchive: (Environment) -> Unit,
) : Control {
    private data class Listener(val socket: ServerSocket, val token: String) {
        var client: Socket? = null
    }

    private val state = MutableStateFlow<String?>(null)
    override val token = state.asStateFlow()
    private var active: Listener? = null

    @Synchronized
    override fun enable() {
        if (active != null) return
        val secret = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val listener = Listener(ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1")), secret)
        active = listener
        state.value = secret
        thread(name = "terminal-control", isDaemon = true) {
            try {
                while (!listener.socket.isClosed) {
                    listener.socket.accept().use { client ->
                        synchronized(this) {
                            if (active !== listener) return@thread
                            listener.client = client
                        }
                        runCatching { handle(client, listener) }
                    }
                }
            } catch (_: java.io.IOException) {
                synchronized(this) {
                    if (active === listener) disable()
                }
            }
        }
    }

    @Synchronized
    override fun disable() {
        val listener = active ?: return
        active = null
        state.value = null
        runCatching { listener.socket.close() }
        runCatching { listener.client?.close() }
    }

    private fun handle(client: Socket, listener: Listener) {
        client.soTimeout = 2000
        val reply = try {
            val request = JSONObject(client.getInputStream().buffered().readLineBounded())
            val provided = request.optString("token").toByteArray()
            require(MessageDigest.isEqual(listener.token.toByteArray(), provided)) { "Unauthorized." }
            val result = synchronized(this) {
                check(active === listener) { "Control has been disabled." }
                dispatch(request)
            }
            JSONObject().put("ok", true).put("result", result)
        } catch (failure: Exception) {
            JSONObject().put("ok", false).put("error", failure.message ?: "Request failed.")
        }
        client.getOutputStream().write((reply.toString() + "\n").toByteArray())
    }

    private fun dispatch(request: JSONObject): Any {
        val id by lazy { SessionId(request.getString("id")) }
        val session by lazy { sessions.attach(id) }
        val environment by lazy {
            val name = request.getString("environment")
            Environment.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: throw IllegalArgumentException("Choose android, alpine, or ubuntu.")
        }
        return when (request.getString("method")) {
            "ping" -> JSONObject().put("version", 1)
            "session.list" -> JSONArray().apply {
                sessions.list.value.forEach {
                    put(JSONObject().put("id", it.id.value).put("title", it.title)
                        .put("environment", it.environment.name.lowercase()).put("exitCode", it.exitCode ?: JSONObject.NULL))
                }
            }
            "session.open" -> JSONObject().put("id", sessions.open(
                environment,
                title = request.optString("title").takeIf { request.has("title") },
                grid = request.grid(),
            ).value)
            "session.rename" -> true.also { sessions.rename(id, request.getString("title")) }
            "session.close" -> true.also { sessions.close(id) }
            "session.screen" -> JSONObject().put("text", session.frame.value.text())
            "session.send" -> true.also { session.send(request.getString("text").toByteArray()) }
            "session.paste" -> true.also { session.paste(request.getString("text")) }
            "session.resize" -> true.also { session.resize(request.grid()) }
            "session.scroll" -> true.also { session.scroll(request.getInt("lines").coerceIn(-5000, 5000)) }
            "session.key" -> true.also {
                val name = request.getString("key")
                val key = TerminalKey.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    ?: throw IllegalArgumentException("Unknown terminal key.")
                session.key(key)
            }
            "distro.list" -> JSONObject().apply {
                distros.states.value.forEach { (environment, state) ->
                    put(environment.name.lowercase(), state.archiveStatus())
                }
            }
            "distro.install" -> true.also { installArchive(environment) }
            "distro.cancel" -> true.also { distros.cancel(environment) }
            else -> throw IllegalArgumentException("Unknown method.")
        }
    }

    private fun DistroState.archiveStatus(): JSONObject = when (this) {
        DistroState.Absent -> JSONObject().put("status", "absent")
        DistroState.NeedsSetup, is DistroState.SettingUp, DistroState.Ready ->
            JSONObject().put("status", "installed")
        is DistroState.Installing -> JSONObject().put("status", "installing")
            .put("stage", stage).put("bytes", bytes).put("total", total)
        is DistroState.Failed -> if (installed) JSONObject().put("status", "installed")
            else JSONObject().put("status", "failed").put("error", message)
    }

    private fun JSONObject.grid() = Grid(optInt("columns", 80), optInt("rows", 24))

    private fun InputStream.readLineBounded(): String {
        val data = ByteArrayOutputStream()
        val deadline = System.nanoTime() + 2_000_000_000L
        while (data.size() < 131_072 && System.nanoTime() < deadline) {
            when (val byte = read()) {
                -1 -> throw IllegalArgumentException("Incomplete request.")
                10 -> return data.toString(Charsets.UTF_8.name())
                else -> data.write(byte)
            }
        }
        throw IllegalArgumentException("Request too large or slow.")
    }

    companion object { const val PORT = 4739 }
}
