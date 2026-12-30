package dev.local.ghostterm.ui.workspace

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.local.ghostterm.config.ConfigActivation
import dev.local.ghostterm.config.ConfigState
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.config.ConfigVersion
import dev.local.ghostterm.config.TERMINAL_CONFIG_FILE
import dev.local.ghostterm.core.config.ConfigProblem
import dev.local.ghostterm.core.config.ConfigSeverity
import dev.local.ghostterm.core.config.ScrollOnInput
import dev.local.ghostterm.core.config.TerminalTheme
import dev.local.ghostterm.core.config.configName
import dev.local.ghostterm.runtime.GuestTools
import dev.local.ghostterm.ui.components.SectionLabel
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.components.settingsOperation
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.SelectedInk
import dev.local.ghostterm.ui.theme.glass
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.withContext

/**
 * Terminal options → Terminal config.
 *
 * Shows the canonical file's absolute path, the values the bar is actually using, and every
 * warning and error with its line. The mode picker, editor and import picker
 * go through the same atomic replace as `config.set` and the guest, and the
 * screen follows the watcher, so an edit made in Alpine appears here without a reload tap.
 */
@Composable
internal fun TerminalConfigScreen(
    config: ConfigStore,
    state: ConfigState,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val io = LocalTerminalServices.current.dispatchers.io
    val operation = settingsOperation("terminal-config")
    val busy = operation.busy
    val error = operation.error
    var confirmReset by remember { mutableStateOf(false) }
    var confirmRollback by remember { mutableStateOf<ConfigVersion?>(null) }

    fun perform(action: () -> Unit) = operation.run("The config file could not be changed.") {
        withContext(io) { action() }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) perform { config.exportTo(uri) }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform { config.importFrom(uri) }
    }

    fun openInEditor() = operation.run("Cannot open editor.") {
        val uri = config.shareUri()
        val intent = Intent(Intent.ACTION_EDIT)
            .setDataAndType(uri, "text/plain")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            error("No app on this phone can edit a text file.")
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize()
                .edgeToEdgeScroll()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ConfigHeader(onDismiss = onDismiss, busy = busy, onReload = { perform { config.reload() } })
            if (busy) {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }
            error?.let { message ->
                ConfigCard(role = GlassRole.Error) {
                    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }

            ConfigLocation(state.path, busy, ::openInEditor)
            TerminalThemePicker(state.config.terminal.theme, enabled = !busy && state.valid) { theme ->
                perform { config.set("terminal.theme", theme.configName) }
            }
            ScrollOnInputPicker(state.config.terminal.scrollOnInput, enabled = !busy && state.valid) { mode ->
                perform { config.set("terminal.scroll_on_input", mode.configName) }
            }
            ConfigDetails(state)

            FileActions(
                busy = busy,
                onExport = { export.launch("terminal.toml") },
                onImport = { import.launch(arrayOf("text/plain", "application/toml", "*/*")) },
                onReset = { confirmReset = true },
            )

            SectionLabel("History · ${state.history.size} saved")
            ConfigCard {
                if (state.history.isEmpty()) {
                    Text("No saved versions yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    state.history.forEach { version ->
                        HistoryRow(version, enabled = !busy) { confirmRollback = version }
                    }
                }
            }
        }
    }

    if (confirmReset) {
        ResetConfirmDialog(busy, onDismiss = { confirmReset = false }, onConfirm = {
            confirmReset = false
            perform { config.reset() }
        })
    }
    confirmRollback?.let { version ->
        RollbackConfirmDialog(version, busy, onDismiss = { confirmRollback = null }, onConfirm = {
            confirmRollback = null
            perform { config.rollback(version) }
        })
    }
}

/** The disabled glass face dims to 55%, matching the compact shortcut keys. */
internal fun configButtonFaceAlpha(enabled: Boolean): Float = if (enabled) 1f else 0.55f

@Composable
private fun ConfigHeader(onDismiss: () -> Unit, busy: Boolean, onReload: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("‹ Back") }
        Text(
            "Terminal config",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        val reloadShape = MaterialTheme.shapes.medium
        val reloadFace = configButtonFaceAlpha(enabled = !busy)
        Box(Modifier.heightIn(min = 48.dp)) {
            Box(
                Modifier.matchParentSize()
                    .graphicsLayer { alpha = reloadFace }
                    .glass(role = GlassRole.Raised, shape = reloadShape),
            )
            OutlinedButton(
                enabled = !busy,
                onClick = onReload,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = reloadShape,
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                ),
                border = null,
            ) { Text("Reload") }
        }
    }
}

@Composable
private fun FileActions(busy: Boolean, onExport: () -> Unit, onImport: () -> Unit, onReset: () -> Unit) {
    SectionLabel("File actions")
    ConfigCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onExport,
                enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) { Text("Export") }
            OutlinedButton(
                onClick = onImport,
                enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) { Text("Import") }
        }
        OutlinedButton(
            onClick = onReset,
            enabled = !busy,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("Reset to defaults") }
        Text(
            "Reset and a restore both save the current file into the history first. " +
                "Export is the backup path: this file does not survive a factory reset.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ResetConfirmDialog(busy: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Reset the config file?") },
        text = { Text("The current file is saved in the history if it validates, then the defaults are written.") },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onConfirm) { Text("Reset") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun RollbackConfirmDialog(version: ConfigVersion, busy: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Restore this version?") },
        text = { Text("Saved ${savedAt(version)}. The current file is kept in the history first when it validates.") },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onConfirm) { Text("Restore") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}

/** One glass group card on this screen; [role] carries error state when the file is rejected. */
@Composable
private fun ConfigCard(
    role: GlassRole = GlassRole.Panel,
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(6.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = role, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = verticalArrangement,
            content = content,
        )
    }
}

/** One option of a [ModePicker]: its name and a line saying what it does. */
private data class ModeText(val label: String, val detail: String)

@Composable
private fun ScrollOnInputPicker(current: ScrollOnInput, enabled: Boolean, choose: (ScrollOnInput) -> Unit) =
    ModePicker("Typing or pasting in scrollback", ScrollOnInput.entries, current, enabled, choose) { mode ->
        when (mode) {
            ScrollOnInput.Stay -> ModeText("Stay where I am", "Keep reading while the terminal receives input.")
            ScrollOnInput.Follow -> ModeText("Follow input", "Jump to live output.")
            ScrollOnInput.Back -> ModeText("Back to reading", "Jump to live output and show a button to return.")
        }
    }

@Composable
private fun TerminalThemePicker(current: TerminalTheme, enabled: Boolean, choose: (TerminalTheme) -> Unit) =
    ModePicker("Terminal colours", TerminalTheme.entries, current, enabled, choose) { theme ->
        when (theme) {
            TerminalTheme.Dark -> ModeText("Dark", "Light text on a dark background.")
            TerminalTheme.Light -> ModeText("Light", "Dark text on a cream background.")
            TerminalTheme.System -> ModeText("Follow Android", "Switch with the phone’s dark theme.")
        }
    }

@Composable
private fun <T> ModePicker(
    title: String,
    modes: List<T>,
    current: T,
    enabled: Boolean,
    choose: (T) -> Unit,
    describe: (T) -> ModeText,
) {
    SectionLabel(title)
    val shape = MaterialTheme.shapes.large
    val rowShape = MaterialTheme.shapes.medium
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Panel, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.fillMaxWidth().selectableGroup().padding(6.dp)) {
            modes.forEach { mode ->
                val selected = current == mode
                val highlight = if (selected) Modifier.glass(role = GlassRole.Selected, shape = rowShape) else Modifier
                val (label, detail) = describe(mode)
                Row(
                    Modifier.fillMaxWidth()
                        .then(highlight)
                        .selectable(selected, enabled, Role.RadioButton) { if (!selected) choose(mode) }
                        .heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected, onClick = null, enabled = enabled)
                    Column(Modifier.weight(1f)) {
                        Text(
                            label,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (selected) SelectedInk else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (selected) SelectedInk.copy(alpha = 0.82f) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ResolvedValue(name: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            name,
            modifier = Modifier.weight(1f),
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            modifier = Modifier.weight(1.4f),
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ActivationStatus(activation: ConfigActivation) {
    val (label, color) = when (activation) {
        is ConfigActivation.Active -> "terminal.toml · accepted" to MaterialTheme.colorScheme.primary
        is ConfigActivation.Retained -> "last accepted settings · retained" to MaterialTheme.colorScheme.tertiary
        ConfigActivation.Defaults -> "built-in defaults" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(label, color = color, style = MaterialTheme.typography.bodyMedium)
    val acceptedAt = activation.acceptedAt
    if (acceptedAt != null) {
        Text(
            "Accepted ${savedAt(acceptedAt)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ProblemRow(problem: ConfigProblem) {
    val (label, color) = when (problem.severity) {
        ConfigSeverity.Error -> "Error" to MaterialTheme.colorScheme.error
        ConfigSeverity.Warning -> "Warning" to MaterialTheme.colorScheme.tertiary
    }
    val where = if (problem.line > 0) "Line ${problem.line}" else "File"
    Text("$where · $label: ${problem.message}", color = color, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun HistoryRow(version: ConfigVersion, enabled: Boolean, onRestore: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            savedAt(version),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(enabled = enabled, onClick = onRestore, modifier = Modifier.heightIn(min = 48.dp)) { Text("Restore") }
    }
}

private fun savedAt(version: ConfigVersion): String = savedAt(version.savedAt)

private fun savedAt(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

@Composable
private fun ConfigDetails(state: ConfigState) {
    SectionLabel("Active settings")
    val activationRole = when (state.activation) {
        is ConfigActivation.Retained -> GlassRole.Error
        else -> GlassRole.Panel
    }
    ConfigCard(role = activationRole) {
        ActivationStatus(state.activation)
        if (state.activation is ConfigActivation.Retained) {
            Text(
                "terminal.toml was rejected, so the terminal keeps the settings it last accepted. " +
                    "Fix the errors below and save; the file on disk is untouched until it validates.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (state.activation is ConfigActivation.Defaults) {
            Text(
                "Nothing has been accepted yet, so the terminal is using the built-in defaults.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    SectionLabel("Resolved values")
    ConfigCard {
        ResolvedValue("version", state.config.version.toString())
        ResolvedValue("terminal.margin_top_dp", state.config.terminal.marginTopDp.toString())
        ResolvedValue("terminal.margin_left_dp", state.config.terminal.marginLeftDp.toString())
        ResolvedValue("terminal.scroll_on_input", state.config.terminal.scrollOnInput.configName)
        ResolvedValue("terminal.theme", state.config.terminal.theme.configName)
        ResolvedValue("bar.visible", state.config.bar.visible.name.lowercase())
        ResolvedValue("bar.fullscreen", state.config.bar.fullscreen.name.lowercase())
        ResolvedValue("bar.reveal_on_tap", state.config.bar.revealOnTap.toString())
        ResolvedValue("bar.keys", state.config.bar.keys.joinToString(" ") { it.configName })
        ResolvedValue("bar.expanded_row", state.config.bar.expandedRow.toString())
        ResolvedValue(
            "bar.expanded_keys",
            state.config.bar.expandedKeys.joinToString(" ") { it.configName },
        )
        ResolvedValue("bar.pin_modifiers", state.config.bar.pinModifiers.name.lowercase())
        ResolvedValue(
            "bar.labels",
            state.config.bar.labels.entries.joinToString(" ") { (key, label) ->
                "${key.configName}=$label"
            }.ifEmpty { "none" },
        )
        ResolvedValue(
            "bar.custom",
            state.config.bar.custom.joinToString(" ") { custom ->
                val send = custom.send
                val key = custom.key
                when {
                    send != null -> "${custom.label}→${send.replace("\n", "\\n")}"
                    key != null -> "${custom.label}→${key.configName}"
                    else -> custom.label
                }
            }.ifEmpty { "none" },
        )
        ResolvedValue(
            "devices.names",
            state.config.devices.names.entries.joinToString(" ") { (id, name) ->
                "${id.take(12)}=$name"
            }.ifEmpty { "none" },
        )
    }

    SectionLabel("Problems")
    val problemsRole = if (state.errors.isNotEmpty()) GlassRole.Error else GlassRole.Panel
    ConfigCard(role = problemsRole) {
        Text(
            when {
                state.errors.isNotEmpty() ->
                    "The file is rejected. Fix every error; warnings do not block the file."
                state.warnings.isNotEmpty() ->
                    "The file is accepted with warnings. The settings this release knows still apply."
                else -> "The file is accepted with no problems."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state.problems.isEmpty()) {
            Text("No problems.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            state.problems.forEach { problem -> ProblemRow(problem) }
        }
    }
}

@Composable
private fun ConfigLocation(path: String, busy: Boolean, openInEditor: () -> Unit) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    SectionLabel("File on this phone")
    ConfigCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SelectionContainer {
            Text(
                path,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text("Shared by Alpine and Ubuntu", style = MaterialTheme.typography.bodySmall)
        SelectionContainer {
            Text("${GuestTools.CONFIG_DIRECTORY}/$TERMINAL_CONFIG_FILE", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("Config path", path)) },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) { Text("Copy path") }
            OutlinedButton(
                onClick = openInEditor,
                enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) { Text("Open in editor") }
        }
    }
}
