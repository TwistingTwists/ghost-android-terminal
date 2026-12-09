package dev.local.ghostterm.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.dictationSingleLine
import dev.local.ghostterm.runtime.DictationStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun DictationSettings(store: DictationStore, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var aliases by remember { mutableStateOf(emptyList<DictationAlias>()) }
    var editing by remember { mutableStateOf<DictationAlias?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun runAction(action: suspend () -> Unit) {
        if (busy) return
        error = null
        busy = true
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "Dictation settings could not be updated."
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(store) {
        runAction { aliases = store.aliases() }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) runAction {
            val count = store.export(uri)
            Toast.makeText(context, "Exported $count dictations with audio.", Toast.LENGTH_SHORT).show()
        }
    }

    fun closeEditor() {
        editing = null
        error = null
    }

    val alias = editing
    when {
        alias != null -> {
            val isNew = alias.phrase.isEmpty()
            AliasEditor(alias, busy, error, ::closeEditor, onSave = { phrase, replacement ->
                runAction {
                    store.saveAlias(alias.phrase.takeUnless { isNew }, phrase, replacement)
                    aliases = store.aliases()
                    closeEditor()
                }
            }, onDelete = if (isNew) null else {
                {
                    runAction {
                        store.deleteAlias(alias.phrase)
                        aliases = store.aliases()
                        closeEditor()
                    }
                }
            })
        }
        confirmClear -> AlertDialog(
            onDismissRequest = { if (!busy) confirmClear = false },
            title = { Text("Clear dictation history?") },
            text = {
                Column {
                    Text("Delete saved dictations and their audio from this device.")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    runAction {
                        store.clearCorrections()
                        confirmClear = false
                    }
                }) { Text("Clear") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmClear = false }) { Text("Cancel") } },
        )
        else -> AlertDialog(
            onDismissRequest = { if (!busy) onDismiss() },
            title = { Text("Dictation settings") },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    Text("Personal aliases", style = MaterialTheme.typography.titleSmall)
                    for (item in aliases) {
                        ListItem(
                            headlineContent = { Text(item.phrase) },
                            supportingContent = { Text(item.replacement) },
                            modifier = Modifier.clickable(enabled = !busy) {
                                error = null
                                editing = item
                            },
                        )
                    }
                    TextButton(enabled = !busy, onClick = {
                        error = null
                        editing = DictationAlias("", "")
                    }) { Text("Add alias") }
                    TextButton(enabled = !busy, onClick = { export.launch("ghost-terminal-dictation.zip") }) {
                        Text("Export corpus")
                    }
                    TextButton(enabled = !busy, onClick = {
                        error = null
                        confirmClear = true
                    }) { Text("Clear dictation history") }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Done") } },
        )
    }
}

@Composable
private fun AliasEditor(
    alias: DictationAlias,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var phrase by remember(alias) { mutableStateOf(alias.phrase) }
    var replacement by remember(alias) { mutableStateOf(alias.replacement) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (onDelete == null) "Add alias" else "Edit alias") },
        text = {
            Column {
                OutlinedTextField(
                    value = phrase,
                    onValueChange = { phrase = it.dictationSingleLine() },
                    label = { Text("Spoken phrase") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = replacement,
                    onValueChange = { replacement = it.dictationSingleLine() },
                    label = { Text("Replacement") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (onDelete != null) TextButton(enabled = !busy, onClick = onDelete) { Text("Delete alias") }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && phrase.isNotBlank() && replacement.isNotBlank(), onClick = {
                onSave(phrase, replacement)
            }) { Text("Save") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}
