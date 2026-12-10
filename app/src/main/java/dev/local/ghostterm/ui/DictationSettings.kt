package dev.local.ghostterm.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.dictationSingleLine
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.runtime.ModelInstallation
import dev.local.ghostterm.runtime.dictation.DictationEngine
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.runtime.dictation.canSelectDictationEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun DictationSettings(store: DictationStore, engines: DictationEngines, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var aliases by remember { mutableStateOf(emptyList<DictationAlias>()) }
    var editing by remember { mutableStateOf<DictationAlias?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val active by engines.active.collectAsStateWithLifecycle()
    val phononInstallation by engines.phonon.model.installation.collectAsStateWithLifecycle()
    val whistleInstallation by engines.whistle.model.installation.collectAsStateWithLifecycle()
    var importing by rememberSaveable { mutableStateOf<String?>(null) }
    val installing = phononInstallation is ModelInstallation.Installing ||
        whistleInstallation is ModelInstallation.Installing
    val pickArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { archive ->
        val target = importing
        importing = null
        if (archive != null && target != null) engines.install(target, archive)
    }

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
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                    Text("Speech engine", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Phonon 2.5 is the default.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    val installations = mapOf(
                        engines.phonon.info.id to phononInstallation,
                        engines.whistle.info.id to whistleInstallation,
                    )
                    Column(Modifier.selectableGroup()) {
                        for (engine in engines.engines) {
                            EngineOption(
                                engine = engine,
                                selected = active.info.id == engine.info.id,
                                installation = installations.getValue(engine.info.id),
                                busy = busy || installing,
                                onSelect = { engines.select(engine.info.id) },
                                onInstall = { engines.install(engine.info.id) },
                                onCancel = { engines.cancelInstall(engine.info.id) },
                                onImport = {
                                    importing = engine.info.id
                                    pickArchive.launch(arrayOf("*/*"))
                                },
                                onDismissFailure = { engines.dismissFailure(engine.info.id) },
                            )
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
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

/**
 * One engine row: its name, what it is for, and the only place that can install or select it.
 * Selecting an optional engine is disabled until its installation is verified, so a failed or
 * unfinished Whistle download cannot take dictation away from the working Phonon engine.
 */
@Composable
private fun EngineOption(
    engine: DictationEngine,
    selected: Boolean,
    installation: ModelInstallation,
    busy: Boolean,
    onSelect: () -> Unit,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
    onImport: () -> Unit,
    onDismissFailure: () -> Unit,
) {
    val installed = installation == ModelInstallation.Installed
    val selectable = !selected && !busy && canSelectDictationEngine(engine.info, installed)
    val download = engine.info.downloadAction
    val retry = engine.info.retryAction
    Row(
        Modifier.fillMaxWidth()
            .selectable(
                selected = selected,
                enabled = selectable,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = selectable || selected,
        )
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(engine.info.label, style = MaterialTheme.typography.titleSmall)
                if (engine.info.optional) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Optional",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                engine.info.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(2.dp))
            when (installation) {
                ModelInstallation.Installed -> Text(
                    if (selected) "In use" else "Installed",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ModelInstallation.Absent -> Column {
                    Text(
                        if (selected) "Selected · not installed" else "Not installed",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Stacked so the size stays next to Download on a 320 dp phone.
                    TextButton(enabled = !busy, onClick = onInstall) { Text(download) }
                    TextButton(enabled = !busy, onClick = onImport) { Text("Install from file") }
                }
                is ModelInstallation.Installing -> Column {
                    Text(installation.stage, style = MaterialTheme.typography.bodySmall)
                    val total = installation.total
                    if (total == null) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                    } else {
                        LinearProgressIndicator(
                            progress = { installation.bytes.toFloat() / total },
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        )
                    }
                    TextButton(onClick = onCancel) { Text("Cancel download") }
                }
                is ModelInstallation.Failed -> Column {
                    Text(
                        installation.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(enabled = !busy, onClick = onInstall) { Text(retry) }
                    TextButton(enabled = !busy, onClick = onImport) { Text("Install from file") }
                    TextButton(enabled = !busy, onClick = onDismissFailure) { Text("Dismiss") }
                }
            }
        }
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
