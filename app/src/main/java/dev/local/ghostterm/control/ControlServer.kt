package dev.local.ghostterm.control

import dev.local.ghostterm.config.ConfigActivation
import dev.local.ghostterm.config.ConfigState
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.config.ConfigValidation
import dev.local.ghostterm.config.ConfigVersion
import dev.local.ghostterm.core.Distros
import dev.local.ghostterm.core.Control
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.core.ParserState
import dev.local.ghostterm.core.Readiness
import dev.local.ghostterm.core.Resync
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionMode
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.core.config.BarKey
import dev.local.ghostterm.core.config.ConfigProblem
import dev.local.ghostterm.core.config.ConfigSeverity
import dev.local.ghostterm.core.config.CustomKey
import dev.local.ghostterm.core.config.TerminalConfig
import dev.local.ghostterm.core.config.configName
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.normalizeDictation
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
    private val config: ConfigStore,
    private val installArchive: (Environment) -> Unit,
    private val aliases: () -> List<DictationAlias>,
) : Control {
    private data class Listener(val socket: ServerSocket, val token: String) {
        var client: Socket? = null
        var normalization = false
    }

    private val state = MutableStateFlow<String?>(null)
    override val token = state.asStateFlow()
    private var active: Listener? = null

    override var allowNormalization: Boolean
        get() = synchronized(this) { active?.normalization == true }
        set(value) = synchronized(this) { active?.normalization = value }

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
            val result = if (request.optString("method") == "dictation.normalize") {
                normalize(request, listener)
            } else if (request.optString("method") == "session.resync") {
                val target = synchronized(this) {
                    check(active === listener) { "Control has been disabled." }
                    sessions.attach(SessionId(request.getString("id")))
                }
                val snapshot = target.resync()
                synchronized(this) { check(active === listener) { "Control has been disabled." } }
                snapshot.json()
            } else synchronized(this) {
                check(active === listener) { "Control has been disabled." }
                dispatch(request)
            }
            JSONObject().put("ok", true).put("result", result)
        } catch (failure: Exception) {
            JSONObject().put("ok", false).put("error", failure.message ?: "Request failed.")
        }
        client.getOutputStream().write((reply.toString() + "\n").toByteArray())
    }

    // SQLite and regex work run on the control thread without holding the UI's disable lock.
    private fun normalize(request: JSONObject, listener: Listener): JSONObject {
        fun checkGrant() = synchronized(this) {
            check(active === listener && listener.normalization) { "In Control, turn on “Allow dictation normalization”." }
        }
        checkGrant()
        val text = request.opt("text")
        require(text is String && text.length <= 8192) { "Expected a string up to 8192 UTF-16 units." }
        val draft = normalizeDictation(text, aliases())
        checkGrant()
        return JSONObject().put("text", draft)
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
                        .put("environment", it.environment.name.lowercase()).put("exitCode", it.exitCode ?: JSONObject.NULL)
                        .put("disconnected", it.disconnected).put("attempt", it.attempt)
                        .put("lastError", it.lastError ?: JSONObject.NULL)
                        .put("command", it.command?.describe() ?: JSONObject.NULL))
                }
            }
            "session.open" -> JSONObject().put("id", sessions.open(
                environment,
                title = request.optString("title").takeIf { request.has("title") },
                grid = request.grid(),
                command = request.command(),
            ).value)
            "session.rename" -> true.also { sessions.rename(id, request.getString("title")) }
            "session.close" -> true.also { sessions.close(id) }
            "session.screen" -> JSONObject().put("text", session.frame.value.text())
                .put("frames", session.frames)
            "session.send" -> true.also { session.send(request.getString("text").toByteArray()) }
            "session.paste" -> session.paste(request.getString("text"))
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
            "config.get" -> config.state().describe()
            "config.validate" -> config.validate(
                text = if (request.has("text") && !request.isNull("text")) request.getString("text") else null,
            ).describe()
            "config.set" -> config.set(
                key = request.getString("key"),
                valueLiteral = request.getString("value"),
            ).describe()
            else -> throw IllegalArgumentException("Unknown method.")
        }
    }

    /**
     * A session's own command, for the callers that need one the missions cannot express: a
     * transport whose argv is a host and a port, run [SessionMode.Supervised] so a child leaving is
     * a drop the supervisor recovers from. [SessionCommand.reportsEndedSession] is how a harness
     * says its transport can tell a closed session from a failed link.
     */
    private fun JSONObject.command(): SessionCommand? = optJSONArray("argv")?.let { argv ->
        SessionCommand(
            argv = List(argv.length()) { argv.getString(it) },
            mode = when (optString("mode", "oneShot")) {
                "supervised" -> SessionMode.Supervised
                "oneShot" -> SessionMode.OneShot
                else -> throw IllegalArgumentException("Choose a mode of oneShot or supervised.")
            },
            reportsEndedSession = optBoolean("reportsEndedSession", false),
        )
    }

    /** What a session runs, as the control API reports it: the argv it spawns, how, and in what. */
    private fun SessionCommand.describe(): JSONObject = JSONObject()
        .put("argv", JSONArray(argv))
        .put("environment", JSONObject(variables.toMap()))
        .put("mode", if (mode == SessionMode.Supervised) "supervised" else "oneShot")
        .put("reportsEndedSession", reportsEndedSession)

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

    /** The resolved values, the file's path and its problems, as `config.get` says. */
    private fun ConfigState.describe(): JSONObject = JSONObject()
        .put("path", path)
        .put("text", text)
        .put("valid", valid)
        .put("config", config.json())
        .put("active", activation.json())
        .put("problems", problemsJson(problems))
        .put("history", JSONArray().apply {
            history.forEach { version -> put(version.json()) }
        })

    /** The verdict `config.validate` returns, with or without a staged candidate. */
    private fun ConfigValidation.describe(): JSONObject = JSONObject()
        .put("path", path)
        .put("valid", valid)
        .put("problems", problemsJson(problems))
        .put("active", active.json())

    /** What a resync found and did, as the harness reads it back. */
    private fun Resync.json(): JSONObject = JSONObject()
        .put("state", state.name.lowercase())
        .put("cancelled", cancelled)
        .put("softReset", softReset)
        .put("jiggled", jiggled)
        .put("ready", ready.name.lowercase())
        .put("ms", waited)
        .put("scanned", scanned)
        .put("written", written)

    private fun ConfigActivation.json(): JSONObject = when (this) {
        is ConfigActivation.Active -> JSONObject()
            .put("status", "file")
            .put("savedAt", acceptedAt ?: JSONObject.NULL)
        is ConfigActivation.Retained -> JSONObject()
            .put("status", "retained")
            .put("savedAt", acceptedAt ?: JSONObject.NULL)
        ConfigActivation.Defaults -> JSONObject().put("status", "defaults")
    }

    private fun TerminalConfig.json(): JSONObject = JSONObject()
        .put("version", version)
        .put("link", JSONObject().put("debug", linkDebug))
        .put("bar", JSONObject()
            .put("visible", bar.visible.name.lowercase())
            .put("fullscreen", bar.fullscreen.name.lowercase())
            .put("reveal_on_tap", bar.revealOnTap)
            .put("keys", keysJson(bar.keys))
            .put("expanded_row", bar.expandedRow)
            .put("expanded_keys", keysJson(bar.expandedKeys))
            .put("pin_modifiers", bar.pinModifiers.name.lowercase())
            .put("labels", JSONObject().apply {
                bar.labels.forEach { (key, label) -> put(key.configName, label) }
            })
            .put("custom", JSONArray().apply {
                bar.custom.forEach { put(it.json()) }
            }))
        .put("terminal", JSONObject()
            .put("scroll_on_input", terminal.scrollOnInput.configName)
            .put("margin_top_dp", terminal.marginTopDp)
            .put("margin_left_dp", terminal.marginLeftDp))

    private fun keysJson(keys: List<BarKey>): JSONArray = JSONArray().apply {
        keys.forEach { put(it.configName) }
    }

    private fun CustomKey.json(): JSONObject = JSONObject().apply {
        put("label", label)
        send?.let { put("send", it) }
        key?.let { put("key", it.configName) }
        if (description.isNotEmpty()) put("description", description)
    }

    private fun problemsJson(problems: List<ConfigProblem>): JSONArray = JSONArray().apply {
        problems.forEach { problem ->
            put(JSONObject()
                .put("line", problem.line)
                .put("severity", problem.severity.name.lowercase())
                .put("message", problem.message)
                .put("fatal", problem.severity == ConfigSeverity.Error))
        }
    }

    private fun ConfigVersion.json(): JSONObject = JSONObject()
        .put("id", id)
        .put("savedAt", savedAt)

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
