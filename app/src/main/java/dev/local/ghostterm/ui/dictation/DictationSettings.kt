package dev.local.ghostterm.ui.dictation

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.config.describe
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.dictationSingleLine
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.ui.components.SettingsOperation
import dev.local.ghostterm.ui.components.settingsOperation
import dev.local.ghostterm.ui.notices.NoticeCandidate
import dev.local.ghostterm.ui.notices.NoticeHostBar
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Active dialog mode for [DictationSettings].
 *
 * ```
 *   Overview --[edit/add]--> EditAlias(alias) --[close/save/delete]--> Overview
 *      ^                                                                  |
 *      +--------[cancel/clear]-------- ConfirmClear <----[clear]----------+
 * ```
 */
private sealed interface DictationDialog {
    data object Overview : DictationDialog
    data class EditAlias(val alias: DictationAlias) : DictationDialog
    data object ConfirmClear : DictationDialog
}

@Composable
internal fun DictationSettings(
    store: DictationStore,
    engines: DictationEngines,
    io: CoroutineDispatcher,
    onDismiss: () -> Unit,
) {
    val operation = settingsOperation("dictation-settings")
    val sessionId by rememberSaveable { mutableLongStateOf(operation.beginDialogSession()) }
    var aliases by remember { mutableStateOf(emptyList<DictationAlias>()) }
    var dialog by remember { mutableStateOf<DictationDialog>(DictationDialog.Overview) }
    val busy = operation.busy
    val error = operation.error

    var importing by rememberSaveable { mutableStateOf<String?>(null) }
    var exporting by rememberSaveable { mutableStateOf(false) }
    val pickArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { archive ->
        val target = importing
        importing = null
        if (archive != null && target != null) engines.install(target, archive)
    }

    fun runAction(action: suspend () -> Unit) = operation.run("Dictation settings could not be updated.", action)

    val configFlow = remember(store) { store.configState() }
    val configState = configFlow?.collectAsStateWithLifecycle()?.value
    LaunchedEffect(store, configFlow) {
        if (configFlow == null) runAction { aliases = store.aliases() }
    }
    LaunchedEffect(configState?.active?.aliases) {
        configState?.let { aliases = it.active.aliases }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        exporting = false
        if (uri != null) {
            val exportSession = sessionId
            runAction {
                val count = store.export(uri)
                operation.reportSuccess("Exported $count dictations with audio.", exportSession)
            }
        }
    }

    fun dismissSettings() {
        operation.clearNotice()
        onDismiss()
    }

    fun closeEditor() {
        dialog = DictationDialog.Overview
        operation.clearError()
    }

    when (val current = dialog) {
        is DictationDialog.EditAlias -> {
            val alias = current.alias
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
        DictationDialog.ConfirmClear -> ClearDictationDialog(
            busy = busy,
            error = error,
            onConfirm = {
                runAction {
                    store.clearCorrections()
                    dialog = DictationDialog.Overview
                }
            },
            onDismiss = { dialog = DictationDialog.Overview },
        )
        DictationDialog.Overview -> AlertDialog(
            onDismissRequest = { if (!busy) dismissSettings() },
            title = { Text("Dictation settings") },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                    EngineOptions(engines, busy) { id ->
                        importing = id
                        pickArchive.launch(arrayOf("*/*"))
                    }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    PhononBackendOptions(engines, busy) { backend ->
                        runAction {
                            check(engines.selectPhononBackend(backend)) {
                                "Wait for dictation to finish before switching the Phonon backend."
                            }
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    PhononLanguageOptions(engines, busy) { language ->
                        runAction {
                            withContext(io) { engines.setPhononLanguage(language) }
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    PersonalAliasesSection(
                        aliases = aliases,
                        configError = configState?.takeUnless { it.valid }
                            ?.let { state ->
                                (state.problems.firstOrNull { it.fatal } ?: state.problems.firstOrNull())?.describe()
                                    ?: "dictation.toml is invalid"
                            },
                        busy = busy,
                        onEdit = { item ->
                            operation.clearError()
                            dialog = DictationDialog.EditAlias(item)
                        },
                        onAdd = {
                            operation.clearError()
                            dialog = DictationDialog.EditAlias(DictationAlias("", ""))
                        },
                        onExport = {
                            exporting = true
                            export.launch("ghost-terminal-dictation.zip")
                        },
                        onClear = {
                            operation.clearError()
                            dialog = DictationDialog.ConfirmClear
                        },
                    )
                    error?.let { message -> SettingsErrorCard(message) }
                    DictationExportNoticeBar(operation = operation, eligible = importing == null && !exporting)
                }
            },
            confirmButton = { TextButton(enabled = !busy, onClick = ::dismissSettings) { Text("Done") } },
        )
    }
}

@Composable
private fun ClearDictationDialog(busy: Boolean, error: String?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Clear dictation history?") },
        text = {
            Column {
                Text("Delete saved dictations and their audio from this device.")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onConfirm) { Text("Clear") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}

/** An operation failure reads on the Error glass face, with the message still in error ink. */
@Composable
private fun SettingsErrorCard(message: String) {
    val shape = MaterialTheme.shapes.medium
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp).glass(role = GlassRole.Error, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Text(
            message,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun DictationExportNoticeBar(operation: SettingsOperation, eligible: Boolean) {
    val exportReceipt by operation.observeNotice().collectAsStateWithLifecycle()
    val candidates = remember(exportReceipt, operation) {
        exportReceipt?.let { receipt ->
            listOf(
                NoticeCandidate(
                    id = receipt.id,
                    admittedAtMs = receipt.admittedAtMs,
                    source = NoticeSourceOrder.ACTION_FEEDBACK,
                    text = receipt.value,
                    tone = NoticeTone.Success,
                    omitted = receipt.omitted,
                    dismiss = { operation.dismissNotice(receipt.id) },
                    present = operation::presentNotice,
                    hide = operation::hideNotice,
                ),
            )
        }.orEmpty()
    }
    NoticeHostBar(
        liveChips = emptyList(),
        receipts = candidates,
        eligible = eligible,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun PersonalAliasesSection(
    aliases: List<DictationAlias>,
    configError: String?,
    busy: Boolean,
    onEdit: (DictationAlias) -> Unit,
    onAdd: () -> Unit,
    onExport: () -> Unit,
    onClear: () -> Unit,
) {
    Text("Personal aliases", style = MaterialTheme.typography.titleSmall)
    Text(
        "Stored in ~/.config/ghost-terminal/app/dictation.toml",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (configError != null) {
        val shape = MaterialTheme.shapes.medium
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp).glass(role = GlassRole.Error, shape = shape),
            shape = shape,
            color = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Text(
                "Invalid dictation.toml ($configError). Keeping previous active settings.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
    }
    val shape = MaterialTheme.shapes.large
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp).glass(role = GlassRole.Panel, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            for (item in aliases) {
                Column(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = !busy) { onEdit(item) }
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(item.phrase, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        item.replacement,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            TextButton(enabled = !busy, onClick = onAdd, modifier = Modifier.heightIn(min = 48.dp)) { Text("Add alias") }
            TextButton(enabled = !busy, onClick = onExport, modifier = Modifier.heightIn(min = 48.dp)) { Text("Export corpus") }
            TextButton(enabled = !busy, onClick = onClear, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear dictation history") }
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
