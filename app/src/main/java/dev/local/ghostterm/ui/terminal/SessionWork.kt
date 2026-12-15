package dev.local.ghostterm.ui.terminal

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.runtime.dictation.DictationEngine
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.core.dictation.Dictation
import dev.local.ghostterm.core.dictation.DictationController
import dev.local.ghostterm.core.input.*
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.*

internal class InputBinding(
    val terminal: TerminalSession, val paste: PasteController, val dictation: Dictation,
    val engine: () -> DictationEngine?, val focus: () -> Unit, val blur: () -> Unit,
)

/** Main-thread ownership. One draft per shell, but input belongs to a single attachment. */
internal class SessionWork(private val scope: CoroutineScope) : AutoCloseable {
    private var draft: Dictation? = null
    private var target: TerminalSession? = null
    private var paste: PasteController? = null
    private var store: ImageStore? = null

    private var takeEngine: DictationEngine? = null
    private var binding: InputBinding? = null

    fun bind(session: TerminalSession, images: ImageStore?, services: TerminalServices): InputBinding {
        binding?.takeIf { store === images }?.let { return it }
        val controller = paste(session, images)
        val ordered = OrderedTerminal(session, controller)
        return InputBinding(
            ordered, controller, dictation(services), { takeEngine },
            { target = ordered }, { blur(ordered) },
        ).also { binding = it }
    }

    private fun paste(session: TerminalSession, images: ImageStore?): PasteController {
        resetInput()
        store = images
        val capabilities = if (images == null) PasteCapabilities.TextOnly else PasteCapabilities.TextAndImages
        return PasteController(scope, terminalIo, capabilities, images, session::capturePaste).also { paste = it }
    }

    private fun dictation(services: TerminalServices): Dictation = draft ?: DictationController(
        {
            takeEngine = services.dictationEngines.active.value
            services.dictationEngines.transcriber()
        }, services.recorder, services.dictationStore, scope,
    ) { text -> check(target?.paste(text) == true) { "Terminal input unavailable." } }.also { draft = it }

    private fun blur(session: TerminalSession) {
        if (target !== session) return
        target = null
        paste?.detach()
        draft?.leaveForeground()
    }

    fun resetInput() {
        target?.let(::blur)
        paste?.close()
        binding = null
        paste = null
        store = null
    }

    override fun close() {
        resetInput()
        draft?.cancel()
        draft = null
    }
}

internal class LocalSessionWork(private val scope: CoroutineScope, sessions: Sessions, private val images: (Environment) -> ImageStore) {
    private val stores = mutableMapOf<Environment, ImageStore>()

    private val work = mutableMapOf<SessionId, SessionWork>()

    init {
        scope.launch {
            sessions.list.collect { active ->
                val ids = active.mapTo(mutableSetOf()) { it.id }
                (work.keys - ids).forEach { work.remove(it)?.close() }
            }
        }
    }

    fun bind(info: SessionInfo, session: TerminalSession, services: TerminalServices): InputBinding {
        val store = stores.getOrPut(info.environment) { images(info.environment) }
        return work.getOrPut(info.id) { SessionWork(scope) }.bind(session, store, services)
    }
}
