package dev.local.ghostterm.ui.components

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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.config.describe
import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.DictationLanguage
import dev.local.ghostterm.core.dictation.dictationSingleLine
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.runtime.ModelInstallation
import dev.local.ghostterm.runtime.dictation.DictationEngine
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.runtime.dictation.canSelectDictationEngine
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.notices.NoticeCandidate
import dev.local.ghostterm.ui.notices.NoticeHostBar
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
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
internal fun DictationSettings(store: DictationStore, engines: DictationEngines, onDismiss: () -> Unit) {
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
                operation.reportExported(count, exportSession)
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
        DictationDialog.ConfirmClear -> AlertDialog(
            onDismissRequest = { if (!busy) dialog = DictationDialog.Overview },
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
                        dialog = DictationDialog.Overview
                    }
                }) { Text("Clear") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { dialog = DictationDialog.Overview }) { Text("Cancel") } },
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
                    PhononLanguageOptions(engines, busy) { language ->
                        runAction {
                            withContext(terminalIo) { engines.setPhononLanguage(language) }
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
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    DictationExportNoticeBar(operation = operation, eligible = importing == null && !exporting)
                }
            },
            confirmButton = { TextButton(enabled = !busy, onClick = ::dismissSettings) { Text("Done") } },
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
                    text = receipt.value.label(),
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
        Text(
            "Invalid dictation.toml ($configError). Keeping previous active settings.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    for (item in aliases) {
        ListItem(
            headlineContent = { Text(item.phrase) },
            supportingContent = { Text(item.replacement) },
            modifier = Modifier.clickable(enabled = !busy) { onEdit(item) },
        )
    }
    TextButton(enabled = !busy, onClick = onAdd) { Text("Add alias") }
    TextButton(enabled = !busy, onClick = onExport) { Text("Export corpus") }
    TextButton(enabled = !busy, onClick = onClear) { Text("Clear dictation history") }
}

@Composable
private fun EngineOptions(engines: DictationEngines, busy: Boolean, onImport: (String) -> Unit) {
    val active by engines.active.collectAsStateWithLifecycle()
    val installations = engines.engines.associate { engine ->
        engine.info.id to engine.model.installation.collectAsStateWithLifecycle().value
    }
    val installing = installations.values.any { it is ModelInstallation.Installing }
    Text("Speech engine", style = MaterialTheme.typography.titleSmall)
    Text(
        "Phonon 2.5 is the default.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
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
                onImport = { onImport(engine.info.id) },
                onDismissFailure = { engines.dismissFailure(engine.info.id) },
            )
        }
    }
}

@Composable
private fun PhononLanguageOptions(
    engines: DictationEngines,
    busy: Boolean,
    onSelect: (DictationLanguage) -> Unit,
) {
    val selected by engines.phononLanguage.collectAsStateWithLifecycle()
    Text("Phonon language", style = MaterialTheme.typography.titleSmall)
    Text(
        "English only blocks non-ASCII tokens during decoding.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    Column(Modifier.selectableGroup()) {
        LanguageOption(
            label = "English only",
            summary = "Prevents foreign-language drift on short or noisy takes.",
            selected = selected == DictationLanguage.English,
            enabled = !busy,
            onSelect = { onSelect(DictationLanguage.English) },
        )
        LanguageOption(
            label = "Auto (multilingual)",
            summary = "Detects the spoken language automatically.",
            selected = selected == DictationLanguage.Auto,
            enabled = !busy,
            onSelect = { onSelect(DictationLanguage.Auto) },
        )
    }
}

@Composable
private fun LanguageOption(
    label: String,
    summary: String,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .selectable(
                selected = selected,
                enabled = enabled && !selected,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled || selected,
        )
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * One engine row: its name, what it is for, and the only place that can install or select it.
 * Selecting an optional engine is disabled until its installation is verified, so a failed or
 * unfinished download cannot take dictation away from the working Phonon engine.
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
