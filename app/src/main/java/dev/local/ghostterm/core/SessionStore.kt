package dev.local.ghostterm.core

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal interface Shell : TerminalSession {
    fun start(onExit: (Int) -> Unit)
    fun close()
}

internal fun interface ShellProvider {
    fun create(environment: Environment, grid: Grid): Shell
}

internal class SessionStore(private val provider: ShellProvider) : Sessions {
    private val lock = Any()
    private val shells = mutableMapOf<SessionId, Shell>()
    private val items = MutableStateFlow<List<SessionInfo>>(emptyList())
    override val list = items.asStateFlow()

    override fun open(environment: Environment, title: String?, grid: Grid): SessionId =
        open(environment, title) { provider.create(environment, grid) }

    fun open(environment: Environment, title: String?, create: () -> Shell): SessionId = synchronized(lock) {
        check(shells.size < 24) { "Close a session before opening another." }
        val name = title?.let(::sessionTitle) ?: environment.label
        val id = SessionId(UUID.randomUUID().toString())
        val shell = create()
        shells[id] = shell
        items.value += SessionInfo(id, environment, name)
        try {
            shell.start { code ->
                synchronized(lock) {
                    items.value = items.value.map { if (it.id == id) it.copy(exitCode = code) else it }
                }
            }
        } catch (failure: Exception) {
            close(id)
            throw failure
        }
        id
    }

    override fun attach(id: SessionId): TerminalSession = synchronized(lock) {
        shells[id] ?: throw NoSuchElementException("Session not found.")
    }

    override fun rename(id: SessionId, title: String) {
        val name = sessionTitle(title)
        synchronized(lock) {
            check(id in shells) { "Session not found." }
            items.value = items.value.map { if (it.id == id) it.copy(title = name) else it }
        }
    }

    override fun close(id: SessionId) {
        val shell = synchronized(lock) {
            val removed = shells.remove(id) ?: return
            items.value = items.value.filterNot { it.id == id }
            removed
        }
        shell.close()
    }

    private fun sessionTitle(title: String): String = title.trim().also {
        require(it.length in 1..80 && it.none(Char::isISOControl)) { "Enter a session name of 1–80 characters." }
    }
}
