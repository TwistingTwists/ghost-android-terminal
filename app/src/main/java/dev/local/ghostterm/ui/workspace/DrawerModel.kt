package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.ui.RowStatus

/**
 * The drawer's view of a session list.
 *
 * The drawer is the only place sessions appear, so the mapping from [SessionInfo] to a row lives
 * here, once, as pure functions: the drawer itself renders and never decides status. Every session
 * in this app is a shell on this phone, so the environment is the whole context and the exit code
 * belongs to the status word rather than the detail line.
 */
internal fun SessionInfo.drawerRow(current: SessionId?): DrawerSession {
    val status = when {
        exitCode != null -> RowStatus.Exited
        disconnected -> RowStatus.Reconnecting
        id == current -> RowStatus.Active
        else -> RowStatus.Running
    }
    return DrawerSession(
        id = id,
        name = title,
        detail = listOfNotNull(environment.label.takeIf { it != title }, "This phone").joinToString(" · "),
        status = status,
        statusText = exitCode?.let { "Exited ($it)" },
    )
}

/**
 * Live shells first, in the order the store opened them. A disconnected session is still open —
 * the engine holds its last frame — so it stays here rather than joining the exited shells.
 */
internal fun List<SessionInfo>.drawerRunning(current: SessionId?): List<DrawerSession> =
    filter { it.exitCode == null }.map { it.drawerRow(current) }

/** Shells that have exited keep a row so their output can be read back, but never lead the list. */
internal fun List<SessionInfo>.drawerExited(current: SessionId?): List<DrawerSession> =
    filter { it.exitCode != null }.map { it.drawerRow(current) }

internal fun SessionInfo.canCloseDirectly(program: String?): Boolean =
    exitCode != null || (connected && command?.mode != dev.local.ghostterm.core.SessionMode.Supervised &&
        program in setOf("sh", "bash", "zsh", "ash", "mksh", "fish"))
