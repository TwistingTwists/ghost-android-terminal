package dev.local.ghostterm.ui.terminal

import dev.local.ghostterm.async.NoticeScheduler
import dev.local.ghostterm.async.coroutineNoticeScheduler
import dev.local.ghostterm.async.monotonicMillis
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.PasteTarget
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.core.dictation.Corrections
import dev.local.ghostterm.core.dictation.Dictation
import dev.local.ghostterm.core.dictation.DictationController
import dev.local.ghostterm.core.dictation.Recorder
import dev.local.ghostterm.core.dictation.Transcriber
import dev.local.ghostterm.core.input.*
import dev.local.ghostterm.ui.terminal.scroll.ReadingPosition
import kotlinx.coroutines.*

/** Narrow input and dictation dependencies needed to bind a [SessionWork]. */
internal interface SessionInputServices {
    val io: CoroutineDispatcher
    val recorder: Recorder
    val corrections: Corrections
    fun transcriber(): Transcriber
}

/**
 * Per-shell input attachment ownership.
 *
 * ```
 *   Unbound --[bind(item)]--> Suspended(item) --[focus(item)]--> Focused(item)
 *      ^                          |   ^                              |
 *      |                          |   +----------[blur(item)]--------+
 *      +--------[reset()]---------+----------------------------------+
 *
 *   [close()] from any state --> Closed (terminal)
 * ```
 *
 * Ignore callbacks from a replaced view, including a late focus after detach.
 */
internal sealed interface InputOwner<out T> {
    data object Unbound : InputOwner<Nothing>
    sealed interface Bound<out T> : InputOwner<T> { val item: T }
    data class Suspended<T>(override val item: T) : Bound<T>
    data class Focused<T>(override val item: T) : Bound<T>
    data object Closed : InputOwner<Nothing>
}

internal class InputFocus<T : Any> {
    private var owner: InputOwner<T> = InputOwner.Unbound
    val bound get() = (owner as? InputOwner.Bound)?.item
    val target get() = (owner as? InputOwner.Focused)?.item
    val closed get() = owner == InputOwner.Closed

    fun bind(item: T) {
        check(owner == InputOwner.Unbound)
        owner = InputOwner.Suspended(item)
    }

    fun focus(item: T) {
        if ((owner as? InputOwner.Suspended)?.item === item) owner = InputOwner.Focused(item)
    }

    fun blur(item: T): Boolean {
        if (target !== item) return false
        owner = InputOwner.Suspended(item)
        return true
    }

    fun reset(): T? {
        val current = bound
        if (owner != InputOwner.Closed) owner = InputOwner.Unbound
        return current
    }

    fun close(): T? {
        val current = bound
        owner = InputOwner.Closed
        return current
    }
}

internal class InputBinding(
    val reading: ReadingPosition,
    val terminal: TerminalSession, val paste: PasteController, val dictation: Dictation,
    val feedback: Feedback, val focus: () -> Unit, val blur: () -> Unit,
)

private class BoundInput(
    val source: TerminalSession,
    val ordered: TerminalSession,
    val paste: PasteController,
    val store: ImageStore?,
    val feedback: Feedback,
    val binding: InputBinding,
)

/**
 * Main-thread ownership. One draft and local feedback queue per shell; input belongs to a single attachment.
 *
 * ```
 *   Open(feedback open) --[bind(..., feedback)]--> Bound(InputBinding using caller's feedback or local)
 *     |                                              (local shell uses SessionWork.feedback;
 *     |                                               linked shell passes LinkConnection.feedback)
 *     +--[close()]--> Closed (closes local feedback first, detaches/closes paste, cancels draft)
 * ```
 */
internal class SessionWork(
    private val scope: CoroutineScope,
    clock: () -> Long = ::monotonicMillis,
    scheduler: NoticeScheduler = coroutineNoticeScheduler(scope),
) : AutoCloseable {
    val feedback = Feedback(clock = clock, parentScope = scope, scheduler = scheduler)
    private var draft: Dictation? = null
    private val focus = InputFocus<BoundInput>()

    fun bind(
        session: TerminalSession,
        images: ImageStore?,
        services: SessionInputServices,
        feedback: Feedback = this.feedback,
    ): InputBinding {
        check(!focus.closed) { "Session input is closed." }
        focus.bound?.takeIf { it.source === session && it.store === images && it.feedback === feedback }?.let { return it.binding }
        resetInput()
        val capabilities = if (images == null) PasteCapabilities.TextOnly else PasteCapabilities.TextAndImages
        val reading = ReadingPosition()
        val controller = PasteController(scope, services.io, capabilities, images) {
            session.capturePaste()?.let { target ->
                PasteTarget { text -> target.submit(text).also { if (it) reading.input() } }
            }
        }
        val ordered = OrderedTerminal(session, controller, reading::input)
        lateinit var attached: BoundInput
        val binding = InputBinding(
            reading, ordered, controller, dictation(services), feedback,
            { focus.focus(attached) }, { blur(attached) },
        )
        attached = BoundInput(session, ordered, controller, images, feedback, binding)
        focus.bind(attached)
        return binding
    }

    private fun dictation(services: SessionInputServices): Dictation = draft ?: DictationController(
        { services.transcriber() },
        services.recorder,
        services.corrections,
        scope,
        holdInserted = { delay(450L) },
    ) { text -> check(focus.target?.ordered?.paste(text) == true) { "Terminal input unavailable." } }.also { draft = it }

    private fun blur(attached: BoundInput) {
        if (!focus.blur(attached)) return
        attached.paste.detach()
        draft?.leaveForeground()
    }

    fun resetInput() {
        val focused = focus.target
        val previous = focus.reset()
        previous?.paste?.let {
            it.detach()
            it.close()
        }
        if (focused != null) draft?.leaveForeground()
    }

    override fun close() {
        feedback.close()
        val focused = focus.target
        val previous = focus.close()
        previous?.paste?.let {
            it.detach()
            it.close()
        }
        if (focused != null) draft?.leaveForeground()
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

    fun bind(info: SessionInfo, session: TerminalSession, services: SessionInputServices): InputBinding {
        val store = stores.getOrPut(info.environment) { images(info.environment) }
        return work.getOrPut(info.id) { SessionWork(scope) }.bind(session, store, services)
    }
}
