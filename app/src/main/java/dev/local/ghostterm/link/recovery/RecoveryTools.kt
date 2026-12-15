package dev.local.ghostterm.link

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/** Scoped to one shell. Drafts never enter saved state, history or a retry queue. */
internal class LinkTools {
    var editing by mutableStateOf(false)
    var draft by mutableStateOf("")
}

internal fun validDraft(text: String) = text.isNotEmpty() && text.length <= 4096 &&
    text.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

@Composable
internal fun BoxScope.RecoveryTools(
    tools: LinkTools, session: RemoteTerminal, ready: Boolean, fullscreenStatus: String?,
) {
    // Normal mode already has a status line. Never cover the terminal with
    // recovery actions. A draft is the user's explicit request.
    if (tools.draft.isNotEmpty() || fullscreenStatus != null) {
        Surface(
            modifier = Modifier.align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End))
                .padding(4.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = MaterialTheme.shapes.small,
        ) {
            if (tools.draft.isNotEmpty()) {
                TextButton(onClick = { tools.editing = true }) { Text(fullscreenStatus ?: "Draft ready") }
            } else {
                Text(checkNotNull(fullscreenStatus), Modifier.padding(4.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    if (!tools.editing) return
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = { tools.editing = false },
        title = { Text("Draft command") },
        text = {
            Column {
                Text("Local only. Check the prompt before inserting. Press Enter in the terminal to run.")
                OutlinedTextField(value = tools.draft,
                    onValueChange = { if (it.isEmpty() || validDraft(it)) tools.draft = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                    label = { Text(if (ready) "Command" else "Waiting for connection") })
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton(enabled = ready && validDraft(tools.draft), onClick = {
                if (session.insertDraft(tools.draft)) {
                    tools.draft = ""
                    tools.editing = false
                }
            }) { Text("Insert") }
        },
        dismissButton = {
            TextButton(onClick = { tools.draft = ""; tools.editing = false }) { Text("Discard") }
        },
    )
}
