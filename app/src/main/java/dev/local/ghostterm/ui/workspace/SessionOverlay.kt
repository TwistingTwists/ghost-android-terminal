package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.SessionInfo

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
internal fun sessionOverlay(info: SessionInfo): SessionOverlay? {
    val exitCode = info.exitCode
    return when {
        exitCode != null -> SessionOverlay.Ended(exitCode)
        info.disconnected -> SessionOverlay.Reconnecting(info.attempt, info.lastError)
        else -> null
    }
}

/** The notice's one line: what the user needs to know, in as few words as the app uses anywhere. */
internal fun SessionOverlay.text(): String = when (this) {
    is SessionOverlay.Reconnecting -> if (attempt > 0) "Reconnecting… attempt $attempt" else "Reconnecting…"
    is SessionOverlay.Ended -> "Session ended"
}

/**
 * The overlay itself: a status chip over the terminal, in the app's own colours, with the reason
 * underneath when there is one. It only reads state, so it can never repaint the grid. An ended
 * session offers [onNewSession], because keeping its last frame is all the app can do for it.
 */
@Composable
internal fun SessionOverlayBanner(
    overlay: SessionOverlay,
    modifier: Modifier = Modifier,
    onNewSession: (() -> Unit)? = null,
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (overlay is SessionOverlay.Reconnecting) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            }
            Column {
                Text(overlay.text(), style = MaterialTheme.typography.labelLarge)
                val reason = (overlay as? SessionOverlay.Reconnecting)?.reason
                if (reason != null) {
                    Text(
                        reason,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (overlay is SessionOverlay.Ended && onNewSession != null) {
                    TextButton(onClick = onNewSession, contentPadding = PaddingValues(horizontal = 0.dp)) {
                        Text("New session", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}
