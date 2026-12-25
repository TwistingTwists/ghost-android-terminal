package dev.local.ghostterm.core

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The sessions the app has open.
 *
 * A session owns one [SessionCommand], chosen when it opens and kept for its whole life: the child
 * that runs first and every child that runs after it read that one value. A `oneShot` command's
 * exit removes the session; a `supervised` command's exit is a drop, and the
 * session's supervisor runs the command again while the frame and the gate hold — unless the
 * command reports the far end closed the session, which ends it the same way a one-shot's does.
 */
class SessionStore(
    private val launcher: Shells,
    private val timers: Scheduler = ThreadTimers(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onExplicitClose: (SessionId) -> Unit = {},
) : Sessions {
    /** One open session: the command it runs, the shell behind it, and the gate in front of it. */
    private class Open(
        val shell: Shell,
        val command: SessionCommand,
        val gate: InputGate = InputGate(),
        var supervisor: Supervisor? = null,
    )

    private val lock = Any()
    private val sessions = mutableMapOf<SessionId, Open>()
    private val items = MutableStateFlow<List<SessionInfo>>(emptyList())
    override val list = items.asStateFlow()

    override fun open(
        environment: Environment,
        mission: Mission,
        title: String?,
        grid: Grid,
        command: SessionCommand?,
    ): SessionId {
        check(synchronized(lock) { sessions.size } < 24) { "Close a session before opening another." }
        val name = title?.let(::sessionTitle) ?: when (mission) {
            Mission.ServeSsh -> "Connect via SSH"
            else -> environment.label
        }
        val chosen = command ?: launcher.command(environment, mission)
        val gate = InputGate()
        val shell = launcher.open(chosen, grid)
        val id = SessionId(UUID.randomUUID().toString())
        val session = Open(shell, chosen, gate)
        session.supervisor = supervised(chosen, shell, gate, id)
        synchronized(lock) { sessions[id] = session }
        items.update { list ->
            val label = if (title != null) name else uniqueTitle(name, list)
            list + SessionInfo(id, environment, label, command = chosen)
        }
        try {
            session.supervisor?.start() ?: shell.start { remove(id) }
        } catch (failure: Exception) {
            close(id)
            throw failure
        }
        return id
    }

    /** A supervised command runs under a supervisor; the rest end with their child. */
    private fun supervised(command: SessionCommand, shell: Shell, gate: InputGate, id: SessionId): Supervisor? {
        if (command.mode != SessionMode.Supervised) return null
        return Supervisor(
            shell, gate, timers, scope,
            report = { state -> report(id, state) },
            endsOnCleanExit = command.reportsEndedSession,
        )
    }

    /** What the supervisor sees, as the drawer and the control API see it. */
    private fun report(id: SessionId, state: Supervision) {
        if (state.exitCode != null) {
            remove(id)
            return
        }
        items.update { list ->
            list.map {
                if (it.id != id) it
                else it.copy(
                    disconnected = state.disconnected,
                    attempt = state.attempt,
                    lastError = state.lastError,
                )
            }
        }
    }

    override fun attach(id: SessionId): TerminalSession = synchronized(lock) {
        val session = sessions[id] ?: throw NoSuchElementException("Session not found.")
        GatedSession(session.shell, session.gate)
    }

    override fun rename(id: SessionId, title: String) {
        val name = sessionTitle(title)
        synchronized(lock) { check(id in sessions) { "Session not found." } }
        items.update { list -> list.map { if (it.id == id) it.copy(title = name) else it } }
    }

    override fun close(id: SessionId) {
        if (remove(id)) onExplicitClose(id)
    }

    // A final exit releases the same resources as Close, but keeps any saved reading copy.
    private fun remove(id: SessionId): Boolean {
        val session = synchronized(lock) { sessions.remove(id) ?: return false }
        items.update { list -> list.filterNot { it.id == id } }
        session.supervisor?.stop()
        session.gate.close()
        session.shell.close()
        return true
    }

    private fun sessionTitle(title: String): String = title.trim().also {
        require(it.length in 1..80 && it.none(Char::isISOControl)) { "Enter a session name of 1–80 characters." }
    }
}

/**
 * One session as the rest of the app sees it: the shell behind the input gate.
 *
 * Everything that only reads the frozen frame or moves through it goes straight through, so a
 * disconnected session can still be scrolled, selected and copied. Only input is gated.
 */
private class GatedSession(private val shell: Shell, private val gate: InputGate) : TerminalSession by shell {
    override fun send(bytes: ByteArray) = gate.write { shell.send(bytes) }

    override fun key(key: TerminalKey, modifiers: KeyModifiers) = gate.write { shell.key(key, modifiers) }

    override fun capturePaste() = gate.capturePaste(shell::paste)
    override fun captureEdit(write: () -> Unit) = gate.captureEdit(write)
    override fun paste(text: String) = capturePaste()?.submit(text) == true
}

internal fun uniqueTitle(base: String, list: List<SessionInfo>): String {
    val used = list.map { it.title }.toSet()
    if (base !in used) return base
    var number = 2
    while ("$base $number" in used) number++
    return "$base $number"
}
