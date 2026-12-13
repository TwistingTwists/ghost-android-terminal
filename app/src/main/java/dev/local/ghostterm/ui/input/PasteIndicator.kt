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
import dev.local.ghostterm.core.input.*
import kotlinx.coroutines.delay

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
            LaunchedEffect(controller, notice) {
                delay(if (notice.result == PasteState.PathSent) 1400L else 6000L)
                controller.dismiss(notice)
            }
            PasteLine(notice.result, 0)
        }
    }
}

@Composable
private fun PasteLine(status: PasteState, tick: Int) {
    val warning = status is PasteState.Finished && status != PasteState.PathSent
    Surface(shape = RoundedCornerShape(6.dp), color = Color(0xff20272b)) {
        Text(
            pasteLabel(status, tick), Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            color = if (warning) Color(0xffffcb83) else Color(0xffa8efcd),
            style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace,
        )
    }
}

internal fun pasteLabel(state: PasteState, tick: Int): String {
    val spinner = "|/-\\"[tick % 4]
    return when (state) {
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
}

private fun byteCount(bytes: Long) = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KiB"
    else -> "${bytes / 1048576}.${bytes * 10 / 1048576 % 10} MiB"
}
