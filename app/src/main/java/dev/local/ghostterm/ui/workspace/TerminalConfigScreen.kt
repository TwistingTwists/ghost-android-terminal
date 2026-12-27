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
import dev.local.ghostterm.core.config.configName
import dev.local.ghostterm.runtime.GuestTools
import dev.local.ghostterm.ui.components.SectionLabel
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.components.settingsOperation
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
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
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss) { Text("‹ Back") }
                Text(
                    "Terminal config",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                TextButton(enabled = !busy, onClick = { perform { config.reload() } }) { Text("Reload") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

            ConfigLocation(state.path, busy, ::openInEditor)
            ScrollOnInputPicker(state.config.terminal.scrollOnInput, enabled = !busy && state.valid) { mode ->
                perform { config.set("terminal.scroll_on_input", mode.configName) }
            }
            ConfigDetails(state)

            SectionLabel("File actions")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { export.launch("terminal.toml") },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Text("Export") }
                OutlinedButton(
                    onClick = { import.launch(arrayOf("text/plain", "application/toml", "*/*")) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Text("Import") }
            }
            OutlinedButton(
                onClick = { confirmReset = true },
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

            SectionLabel("History · ${state.history.size} saved")
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(12.dp)) {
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
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmReset = false },
            title = { Text("Reset the config file?") },
            text = { Text("The current file is saved in the history if it validates, then the defaults are written.") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    confirmReset = false
                    perform { config.reset() }
                }) { Text("Reset") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmReset = false }) { Text("Cancel") } },
        )
    }
    confirmRollback?.let { version ->
        AlertDialog(
            onDismissRequest = { if (!busy) confirmRollback = null },
            title = { Text("Restore this version?") },
            text = { Text("Saved ${savedAt(version)}. The current file is kept in the history first when it validates.") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    confirmRollback = null
                    perform { config.rollback(version) }
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmRollback = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ScrollOnInputPicker(current: ScrollOnInput, enabled: Boolean, choose: (ScrollOnInput) -> Unit) {
    SectionLabel("Typing or pasting in scrollback")
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.selectableGroup()) {
            ScrollOnInput.entries.forEach { mode ->
                val selected = current == mode
                val (label, detail) = when (mode) {
                    ScrollOnInput.Stay -> "Stay where I am" to "Keep reading while the terminal receives input."
                    ScrollOnInput.Follow -> "Follow input" to "Jump to live output."
                    ScrollOnInput.Back -> "Back to reading" to "Jump to live output and show a button to return."
                }
                Row(
                    Modifier.fillMaxWidth()
                        .selectable(selected, enabled, Role.RadioButton) { if (!selected) choose(mode) }
                        .heightIn(min = 48.dp).padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected, onClick = null, enabled = enabled)
                    Column(Modifier.weight(1f)) {
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        TextButton(enabled = enabled, onClick = onRestore) { Text("Restore") }
    }
}

private fun savedAt(version: ConfigVersion): String = savedAt(version.savedAt)

private fun savedAt(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

@Composable
private fun ConfigDetails(state: ConfigState) {
    SectionLabel("Active settings")
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
    }

    SectionLabel("Resolved values")
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ResolvedValue("version", state.config.version.toString())
            ResolvedValue("terminal.margin_top_dp", state.config.terminal.marginTopDp.toString())
            ResolvedValue("terminal.margin_left_dp", state.config.terminal.marginLeftDp.toString())
            ResolvedValue("terminal.scroll_on_input", state.config.terminal.scrollOnInput.configName)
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
        }
    }

    SectionLabel("Problems")
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
}

@Composable
private fun ConfigLocation(path: String, busy: Boolean, openInEditor: () -> Unit) {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    SectionLabel("File on this phone")
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
}
