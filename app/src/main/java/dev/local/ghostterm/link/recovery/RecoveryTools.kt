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

/**
 * Local command draft lifecycle for one attached remote shell.
 *
 * ```
 *   Empty --[open()]--> Editing(text) --[dismiss() w/ text]--> Ready(text)
 *     ^                    |     ^                                 |
 *     +--[clear()]---------+     +------------[open()]-------------+
 *     +--[dismiss() empty]-+
 * ```
 */
internal sealed interface DraftState {
    val text: String get() = ""
    data object Empty : DraftState
    data class Editing(override val text: String) : DraftState
    data class Ready(override val text: String) : DraftState
}

/** Scoped to one shell. Drafts never enter saved state, history or a retry queue. */
internal class LinkTools {
    var state by mutableStateOf<DraftState>(DraftState.Empty)
        private set

    fun open() {
        when (val current = state) {
            DraftState.Empty -> state = DraftState.Editing("")
            is DraftState.Ready -> state = DraftState.Editing(current.text)
            is DraftState.Editing -> Unit
        }
    }

    fun edit(value: String) {
        if (state is DraftState.Editing && (value.isEmpty() || validDraft(value))) {
            state = DraftState.Editing(value)
        }
    }

    fun dismiss() {
        val editing = state as? DraftState.Editing ?: return
        state = if (editing.text.isEmpty()) DraftState.Empty else DraftState.Ready(editing.text)
    }

    fun clear() { state = DraftState.Empty }
}

internal fun validDraft(text: String) = text.isNotEmpty() && text.length <= 4096 &&
    text.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

@Composable
internal fun BoxScope.RecoveryTools(
    tools: LinkTools, session: RemoteTerminal, ready: Boolean, fullscreenStatus: String?,
) {
    val current = tools.state
    val hasDraft = current.text.isNotEmpty()
    // Normal mode already has a status line. Never cover the terminal with
    // recovery actions. A draft is the user's explicit request.
    if (hasDraft || fullscreenStatus != null) {
        Surface(
            modifier = Modifier.align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End))
                .padding(4.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = MaterialTheme.shapes.small,
        ) {
            if (hasDraft) {
                TextButton(onClick = tools::open) { Text(fullscreenStatus ?: "Draft ready") }
            } else {
                Text(checkNotNull(fullscreenStatus), Modifier.padding(4.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    val editing = current as? DraftState.Editing ?: return
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = tools::dismiss,
        title = { Text("Draft command") },
        text = {
            Column {
                Text("Local only. Check the prompt before inserting. Press Enter in the terminal to run.")
                OutlinedTextField(value = editing.text,
                    onValueChange = tools::edit,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                    label = { Text(if (ready) "Command" else "Waiting for connection") })
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton(enabled = ready && validDraft(editing.text), onClick = {
                if (session.insertDraft(editing.text)) tools.clear()
            }) { Text("Insert") }
        },
        dismissButton = {
            TextButton(onClick = tools::clear) { Text("Discard") }
        },
    )
}
