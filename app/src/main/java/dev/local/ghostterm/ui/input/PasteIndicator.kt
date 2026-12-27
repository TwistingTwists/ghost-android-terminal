package dev.local.ghostterm.ui.input

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.async.NoticeId
import dev.local.ghostterm.async.PresentationToken
import dev.local.ghostterm.core.input.*
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass
import kotlinx.coroutines.delay

/**
 * Begins presenting [id] on [controller] with a fresh [PresentationToken] and returns a
 * cleanup lambda that releases only that token.
 */
internal fun bindPastePresentation(
    controller: PasteController,
    id: NoticeId,
    nextToken: () -> PresentationToken = PresentationToken::next,
): () -> Unit {
    val token = nextToken()
    controller.present(id, token)
    return { controller.hide(token) }
}

/** A floating label leaves the terminal grid, cursor and scrollback untouched. */
@Composable
internal fun PasteIndicator(controller: PasteController, modifier: Modifier) {
    val status by controller.observe().collectAsStateWithLifecycle()
    Column(modifier) {
        status.active?.let { step ->
            var tick by remember(controller) { mutableIntStateOf(0) }
            LaunchedEffect(controller) {
                while (true) {
                    delay(120)
                    tick = (tick + 1) % 4
                }
            }
            PasteLine(step, tick)
        }
        status.notice?.let { notice ->
            DisposableEffect(controller, notice.id) {
                val release = bindPastePresentation(controller, notice.id)
                onDispose(release)
            }
            PasteLine(notice.result, 0, notice.omitted)
        }
    }
}

@Composable
private fun PasteLine(status: PasteState, tick: Int, omitted: Int = 0) {
    val warning = status is PasteState.Finished && status != PasteState.PathSent
    val shape = RoundedCornerShape(6.dp)
    val ink = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Surface(
        modifier = Modifier.glass(role = if (warning) GlassRole.Error else GlassRole.Raised, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = ink,
    ) {
        Text(
            pasteLabel(status, tick, omitted), Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            color = ink,
            style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace,
        )
    }
}

internal fun pasteLabel(state: PasteState, tick: Int, omitted: Int = 0): String {
    val spinner = "|/-\\"[tick % 4]
    val base = when (state) {
        PasteState.EnterBlocked -> "! Enter skipped. Review before sending."
        PasteState.Preparing -> "$spinner Preparing image"
        is PasteState.Copying -> "$spinner Copying ${byteCount(state.bytes)}"
        is PasteState.Uploading -> "$spinner Uploading ${byteCount(state.bytes)}"
        PasteState.WaitingForHost -> "$spinner Waiting for host"
        PasteState.UploadUnconfirmed -> "! Upload unconfirmed. Path not sent."
        PasteState.Submitting -> "$spinner Sending path"
        PasteState.PathSent -> "+ Path sent"
        PasteState.SavedOnly -> "! Image saved. Path not sent."
        PasteState.PathUnconfirmed -> "! Image saved. Path delivery unconfirmed."
        PasteState.Cancelled -> "- Paste cancelled"
        is PasteState.Failed -> "! ${state.reason}"
    }
    return if (omitted > 0) "$base (+$omitted omitted)" else base
}

private fun byteCount(bytes: Long) = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KiB"
    else -> "${bytes / 1048576}.${bytes * 10 / 1048576 % 10} MiB"
}
