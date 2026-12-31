package dev.local.ghostterm.ui.workspace

import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.ui.components.RowStatus

internal fun SessionInfo.drawerRow(current: SessionId?): DrawerSession {
    val status = when {
        phase is SessionInfo.Phase.Reconnecting -> RowStatus.Reconnecting
        id == current -> RowStatus.Active
        else -> RowStatus.Running
    }
    return DrawerSession(
        id = id,
        name = title,
        detail = listOfNotNull(environment.label.takeIf { it != title }, "This phone").joinToString(" · "),
        status = status,
    )
}

/** Reconnecting sessions keep their place while their supervisor retries. */
internal fun List<SessionInfo>.drawerRunning(current: SessionId?): List<DrawerSession> =
    filterNot { it.phase is SessionInfo.Phase.Ended }.map { it.drawerRow(current) }

internal fun SessionInfo.canCloseDirectly(program: String?): Boolean =
    connected && command?.mode != dev.local.ghostterm.core.SessionMode.Supervised &&
        program in setOf("sh", "bash", "zsh", "ash", "mksh", "fish")
