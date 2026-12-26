package dev.local.ghostterm.ui.dictation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.dictation.DictationLanguage
import dev.local.ghostterm.runtime.ModelInstallation
import dev.local.ghostterm.runtime.dictation.DictationEngine
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.runtime.dictation.PhononBackend
import dev.local.ghostterm.runtime.dictation.canSelectDictationEngine

@Composable
internal fun EngineOptions(engines: DictationEngines, busy: Boolean, onImport: (String) -> Unit) {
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
internal fun PhononBackendOptions(
    engines: DictationEngines,
    busy: Boolean,
    onSelect: (PhononBackend) -> Unit,
) {
    val selected by engines.phononBackend.collectAsStateWithLifecycle()
    val held by engines.phononHeld.collectAsStateWithLifecycle()
    Text("Phonon backend", style = MaterialTheme.typography.titleSmall)
    Text(
        if (held) "Wait for dictation to finish before switching." else "Both options use the same Phonon download.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    Column(Modifier.selectableGroup()) {
        PhononOption(
            label = "C++ (default)",
            summary = "Runs on the CPU.",
            selected = selected == PhononBackend.Cpp,
            enabled = !busy && !held,
            onSelect = { onSelect(PhononBackend.Cpp) },
        )
        PhononOption(
            label = "Zig / Vulkan (experimental)",
            summary = if (engines.zigSupported) {
                "Uses the GPU when available. Falls back to the CPU. Results may vary."
            } else {
                "Requires Android 10 or later."
            },
            selected = selected == PhononBackend.Zig,
            enabled = !busy && !held && engines.zigSupported,
            onSelect = { onSelect(PhononBackend.Zig) },
        )
    }
}

@Composable
internal fun PhononLanguageOptions(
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
        PhononOption(
            label = "English only",
            summary = "Prevents foreign-language drift on short or noisy takes.",
            selected = selected == DictationLanguage.English,
            enabled = !busy,
            onSelect = { onSelect(DictationLanguage.English) },
        )
        PhononOption(
            label = "Auto (multilingual)",
            summary = "Detects the spoken language automatically.",
            selected = selected == DictationLanguage.Auto,
            enabled = !busy,
            onSelect = { onSelect(DictationLanguage.Auto) },
        )
    }
}

@Composable
private fun PhononOption(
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
                    ModelProgress(installation)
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
