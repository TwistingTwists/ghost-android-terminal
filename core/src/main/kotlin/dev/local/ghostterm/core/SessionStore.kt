package dev.local.ghostterm.core

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class SessionStore(private val launcher: Shells) : Sessions {
    /** One open session: the shell behind it, and the gate every keystroke has to pass. */
    private class Open(val shell: Shell, val gate: InputGate = InputGate())

    private val lock = Any()
    private val sessions = mutableMapOf<SessionId, Open>()
    private val items = MutableStateFlow<List<SessionInfo>>(emptyList())
    override val list = items.asStateFlow()

    override fun open(
        environment: Environment,
        mission: Mission,
        title: String?,
        grid: Grid,
    ): SessionId = synchronized(lock) {
        check(sessions.size < 24) { "Close a session before opening another." }
        val name = title?.let(::sessionTitle) ?: when (mission) {
            Mission.ServeSsh -> "Connect via SSH"
            else -> environment.label
        }
        val id = SessionId(UUID.randomUUID().toString())
        val session = Open(launcher.open(environment, mission, grid))
        sessions[id] = session
        items.value += SessionInfo(id, environment, name)
        try {
            // A login shell is a session the user keeps: its child leaving freezes the frame and
            // turns the session disconnected. The mission shells print and exit, so they end.
            session.shell.start { code -> exited(id, code, resumable = mission == Mission.LoginShell) }
        } catch (failure: Exception) {
            close(id)
            throw failure
        }
        id
    }

    /**
     * The child left. A resumable session keeps its engine and its last frame, shuts its input
     * gate and goes on saying [SessionInfo.disconnected]; anything else is over, which
     * [SessionInfo.exitCode] records.
     */
    private fun exited(id: SessionId, code: Int, resumable: Boolean) = synchronized(lock) {
        val session = sessions[id] ?: return@synchronized
        if (resumable) session.gate.close()
        items.value = items.value.map {
            when {
                it.id != id -> it
                resumable -> it.copy(disconnected = true, attempt = 0)
                else -> it.copy(exitCode = code)
            }
        }
    }

    override fun attach(id: SessionId): TerminalSession = synchronized(lock) {
        val session = sessions[id] ?: throw NoSuchElementException("Session not found.")
        GatedSession(session.shell, session.gate)
    }

    override fun rename(id: SessionId, title: String) {
        val name = sessionTitle(title)
        synchronized(lock) {
            check(id in sessions) { "Session not found." }
            items.value = items.value.map { if (it.id == id) it.copy(title = name) else it }
        }
    }

    override fun close(id: SessionId) {
        val session = synchronized(lock) {
            val removed = sessions.remove(id) ?: return
            items.value = items.value.filterNot { it.id == id }
            removed
        }
        session.gate.close()
        session.shell.close()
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

    override fun paste(text: String) = gate.write { shell.paste(text) }
}
