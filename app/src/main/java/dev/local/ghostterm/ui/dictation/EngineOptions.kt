package dev.local.ghostterm.ui.dictation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.dictation.DictationLanguage
import dev.local.ghostterm.runtime.ModelInstallation
import dev.local.ghostterm.runtime.dictation.DictationEngine
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.runtime.dictation.PhononBackend
import dev.local.ghostterm.runtime.dictation.canSelectDictationEngine
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.SelectedInk
import dev.local.ghostterm.ui.theme.glass

/** One glass group for a set of radio options. */
@Composable
private fun OptionGroup(content: @Composable ColumnScope.() -> Unit) {
    val shape = MaterialTheme.shapes.large
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Panel, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            Modifier.fillMaxWidth().selectableGroup().padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            content = content,
        )
    }
}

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
    OptionGroup {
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
    OptionGroup {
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
    OptionGroup {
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

/**
 * One radio option row: a selected row takes the warm Selected glass, a disabled row mutes its
 * label and radio so busy and unsupported states read apart from the choice in use.
 */
@Composable
private fun PhononOption(
    label: String,
    summary: String,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    val rowShape = MaterialTheme.shapes.medium
    val highlight = if (selected) Modifier.glass(role = GlassRole.Selected, shape = rowShape) else Modifier
    Row(
        Modifier.fillMaxWidth()
            .then(highlight)
            .selectable(
                selected = selected,
                enabled = enabled && !selected,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .heightIn(min = 48.dp)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled || selected,
        )
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.titleSmall,
                color = when {
                    selected -> SelectedInk
                    !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) SelectedInk.copy(alpha = 0.82f) else MaterialTheme.colorScheme.onSurfaceVariant,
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
    val rowShape = MaterialTheme.shapes.medium
    val role = when {
        selected -> GlassRole.Selected
        installation is ModelInstallation.Failed -> GlassRole.Error
        installation is ModelInstallation.Installing -> GlassRole.Raised
        else -> GlassRole.Panel
    }
    val highlight = if (role != GlassRole.Panel) Modifier.glass(role = role, shape = rowShape) else Modifier
    val interactive = selectable || selected
    val titleColor = when {
        selected -> SelectedInk
        !interactive -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }
    val secondaryColor = if (selected) SelectedInk.copy(alpha = 0.82f) else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth()
            .then(highlight)
            .selectable(
                selected = selected,
                enabled = selectable,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = interactive,
        )
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(engine.info.label, style = MaterialTheme.typography.titleSmall, color = titleColor)
                if (engine.info.optional) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (engine.info.downloadSize == null) "Built-in" else "Optional",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) SelectedInk else MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                engine.info.summary,
                style = MaterialTheme.typography.bodySmall,
                color = secondaryColor,
            )
            Spacer(Modifier.height(2.dp))
            when (installation) {
                ModelInstallation.Installed -> Text(
                    if (selected) "In use" else "Installed",
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        selected -> SelectedInk
                        else -> secondaryColor
                    },
                )
                ModelInstallation.Absent -> Column {
                    Text(
                        if (selected) "Selected · not installed" else "Not installed",
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryColor,
                    )
                    // Stacked so the size stays next to Download on a 320 dp phone.
                    TextButton(enabled = !busy, onClick = onInstall, modifier = Modifier.heightIn(min = 48.dp)) { Text(download) }
                    if (engine.info.supportsLocalFile) {
                        TextButton(enabled = !busy, onClick = onImport, modifier = Modifier.heightIn(min = 48.dp)) { Text("Install from file") }
                    }
                }
                is ModelInstallation.Installing -> Column {
                    Text(installation.stage, style = MaterialTheme.typography.bodySmall, color = titleColor)
                    ModelProgress(installation)
                    TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel download") }
                }
                is ModelInstallation.Failed -> Column {
                    Text(
                        installation.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(enabled = !busy, onClick = onInstall, modifier = Modifier.heightIn(min = 48.dp)) { Text(retry) }
                    if (engine.info.supportsLocalFile) {
                        TextButton(enabled = !busy, onClick = onImport, modifier = Modifier.heightIn(min = 48.dp)) { Text("Install from file") }
                    }
                    TextButton(enabled = !busy, onClick = onDismissFailure, modifier = Modifier.heightIn(min = 48.dp)) { Text("Dismiss") }
                }
            }
        }
    }
}
