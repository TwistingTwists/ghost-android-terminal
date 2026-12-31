package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.ui.notices.LiveChip
import dev.local.ghostterm.ui.notices.NoticeAction
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone

/**
 * What the app says over a terminal it cannot take input for.
 *
 * The notice is drawn on top of the grid and never written into it: the engine keeps the last
 * clean frame exactly as the child left it, and no escape sequence leaves the app for this.
 */
internal sealed interface SessionOverlay {
    /** The child has gone and a reconnect is due; [attempt] is 0 before the first try. */
    data class Reconnecting(val attempt: Int, val reason: String? = null) : SessionOverlay

    /**
     * The session is over and only a new one replaces it: a one-shot command finished, or a
     * transport said the far end closed the session. Nothing is coming back, so this is never
     * worded as a reconnect.
     */
    data class Ended(val exitCode: Int) : SessionOverlay
}

/** The overlay a session earns, or null while it is fine and takes input. */
internal fun sessionOverlay(info: SessionInfo): SessionOverlay? = when (val phase = info.phase) {
    is SessionInfo.Phase.Ended -> SessionOverlay.Ended(phase.code)
    is SessionInfo.Phase.Reconnecting -> SessionOverlay.Reconnecting(phase.attempt, phase.reason)
    SessionInfo.Phase.Connected -> null
}

/** The notice's one line: what the user needs to know, in as few words as the app uses anywhere. */
internal fun SessionOverlay.text(): String = when (this) {
    is SessionOverlay.Reconnecting -> if (attempt > 0) "Reconnecting… attempt $attempt" else "Reconnecting…"
    is SessionOverlay.Ended -> "Session ended"
}

/**
 * Projects a local [SessionOverlay] onto a shared [LiveChip] so it renders through
 * [dev.local.ghostterm.ui.notices.TerminalNoticeOverlay] without double-rendering a banner.
 */
internal fun SessionOverlay.toLiveChip(onNewSession: (() -> Unit)? = null): LiveChip = when (this) {
    is SessionOverlay.Reconnecting -> LiveChip(
        key = "local-session-reconnecting",
        text = text(),
        detail = reason?.takeIf { it.isNotBlank() },
        progress = null,
        tone = NoticeTone.Progress,
        action = null,
        source = NoticeSourceOrder.CONNECTION,
    )
    is SessionOverlay.Ended -> LiveChip(
        key = "local-session-ended-$exitCode",
        text = text(),
        detail = null,
        progress = null,
        tone = NoticeTone.Warning,
        action = onNewSession?.let { NoticeAction("New session", it) },
        source = NoticeSourceOrder.CONNECTION,
    )
}
