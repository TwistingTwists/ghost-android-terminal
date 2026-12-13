package dev.local.ghostterm.ui.terminal

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.R
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.core.dictation.Corrections
import dev.local.ghostterm.core.dictation.Dictation
import dev.local.ghostterm.core.dictation.DictationController
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.Recorder
import dev.local.ghostterm.runtime.ModelInstallation
import dev.local.ghostterm.runtime.PermissionGrant
import dev.local.ghostterm.runtime.appPermissionSettings
import dev.local.ghostterm.runtime.dictation.DictationEngine
import dev.local.ghostterm.runtime.dictation.DictationEngines

@Composable
internal fun rememberTerminalDictation(
    session: TerminalSession,
    engines: DictationEngines,
    corrections: Corrections,
    recorder: Recorder,
): Dictation {
    val scope = rememberCoroutineScope()
    return remember(session, engines, corrections, recorder) {
        // The provider is read once per take, so switching engines never splits a recording or
        // changes the engine of a transcript that is already being reviewed.
        DictationController(engines::transcriber, recorder, corrections, scope) { text ->
            check(session.paste(text)) { "Terminal input unavailable." }
        }
    }
}

@Composable
internal fun DictationSubtitle(state: DictationState, modifier: Modifier = Modifier) {
    val subtitle = (state as? DictationState.Recording)?.subtitle.orEmpty()
    if (subtitle.isBlank()) return
    val latest = subtitle.takeLast(100).let { if (subtitle.length > 100) it.substringAfter(' ', it) else it }
    Surface(
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .95f),
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shadowElevation = 4.dp,
    ) {
        Text(
            latest,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The accessible name of the dictation button: the file's `description` when it set one, otherwise
 * the shipped words for what the next tap does.
 */
internal fun dictationDescription(description: String?, recording: Boolean): String =
    description ?: if (recording) "Stop dictation" else "Dictate"

@Composable
internal fun terminalDictationAction(
    dictation: Dictation,
    engines: DictationEngines,
    state: DictationState,
): () -> Unit {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), dictation::start)
    val active by engines.active.collectAsStateWithLifecycle()
    val installation by active.model.installation.collectAsStateWithLifecycle()
    val phononInstallation by engines.phonon.model.installation.collectAsStateWithLifecycle()
    var offerSetup by rememberSaveable { mutableStateOf(false) }
    var importing by rememberSaveable { mutableStateOf<String?>(null) }
    var takeEngine by remember { mutableStateOf(active) }
    // The labels below describe the engine the open take started with. Selecting another engine
    // while a draft is on screen changes the next take, not the transcript already in review.
    LaunchedEffect(state) {
        when (state) {
            DictationState.Idle, DictationState.Starting -> takeEngine = active
            else -> Unit
        }
    }
    val shown = if (state == DictationState.Idle) active else takeEngine
    val pickArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { archive ->
        val target = importing
        importing = null
        if (archive != null && target != null) {
            offerSetup = false
            engines.install(target, archive)
        }
    }
    DisposableEffect(dictation) { onDispose { dictation.cancel() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { dictation.cancel() }

    when (state) {
        DictationState.Idle -> ModelSetupDialog(
            engine = active,
            installation = installation,
            offerSetup = offerSetup,
            onDownload = {
                offerSetup = false
                engines.install(active.info.id)
            },
            onImport = {
                importing = active.info.id
                pickArchive.launch(arrayOf("*/*"))
            },
            onDismiss = {
                offerSetup = false
                engines.dismissFailure(active.info.id)
            },
            onCancel = { engines.cancelInstall(active.info.id) },
            onUseDefault = {
                offerSetup = false
                engines.useDefault()
            },
        )
        DictationState.Starting, is DictationState.Recording -> Unit
        DictationState.Transcribing -> AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Transcribing") },
            text = {
                Column {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        "${shown.info.label} is finishing the recording.",
                        modifier = Modifier.padding(top = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = { TextButton(onClick = dictation::cancel) { Text("Cancel") } },
        )
        DictationState.PermissionDenied -> AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Microphone access") },
            text = { Text("Allow microphone access for Ghost Terminal in Android settings to dictate.") },
            confirmButton = {
                TextButton(onClick = {
                    dictation.cancel()
                    context.startActivity(appPermissionSettings(context))
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = dictation::cancel) { Text("Cancel") } },
        )
        is DictationState.Review -> AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Review ${shown.info.shortLabel} dictation") },
            text = {
                OutlinedTextField(
                    value = state.text,
                    onValueChange = dictation::edit,
                    label = { Text("Transcript") },
                    isError = state.error != null,
                    supportingText = state.error?.let { error -> { Text(error.message ?: "Could not insert the transcript.") } },
                    minLines = 2,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = dictation::confirm, enabled = state.text.isNotBlank()) { Text("Insert") }
            },
            dismissButton = { TextButton(onClick = dictation::cancel) { Text("Discard") } },
        )
        is DictationState.Saving -> if (state.failed) AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Correction not saved") },
            text = { Text("The transcript was inserted. Retry to save the correction.") },
            confirmButton = { TextButton(onClick = dictation::confirm) { Text("Retry") } },
            dismissButton = { TextButton(onClick = dictation::cancel) { Text("Close") } },
        ) else Unit
        is DictationState.Failure -> {
            val message = when (state) {
                DictationState.Failure.NoSpeech -> "No speech detected."
                is DictationState.Failure.Transcription -> state.message ?: "Could not transcribe the recording."
            }
            val canFallBack = shown.info.optional && phononInstallation is ModelInstallation.Installed
            AlertDialog(
                onDismissRequest = dictation::cancel,
                title = { Text("${shown.info.shortLabel} dictation") },
                text = {
                    Column {
                        Text(message)
                        if (canFallBack) {
                            Text(
                                "Phonon 2.5 is installed and can take the next recording.",
                                modifier = Modifier.padding(top = 12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                confirmButton = { TextButton(onClick = dictation::cancel) { Text("OK") } },
                dismissButton = if (canFallBack) {
                    {
                        TextButton(onClick = {
                            dictation.cancel()
                            engines.useDefault()
                        }) { Text("Use Phonon 2.5") }
                    }
                } else null,
            )
        }
    }

    return {
        if (state is DictationState.Recording) dictation.stop()
        else if (installation == ModelInstallation.Installed) {
            val grant = PermissionGrant.Microphone
            if (grant.granted(context)) dictation.start(granted = true)
            else grant.launch({ permission.launch(it.single()) }, context::startActivity)
        } else offerSetup = true
    }
}

@Composable
internal fun DictationButton(
    state: DictationState,
    label: String?,
    description: String?,
    onClick: () -> Unit,
) {
    val recording = state is DictationState.Recording
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp),
        enabled = state == DictationState.Idle || recording,
    ) {
        if (state == DictationState.Starting) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp))
        } else if (label != null) {
            // The file gave this key a label, so it is the key; the shipped icon is the default.
            Text(
                label,
                modifier = Modifier.semantics {
                    if (description != null) contentDescription = description
                    if (recording) stateDescription = "Recording"
                },
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                maxLines = 1,
                color = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        } else {
            Icon(
                painterResource(if (recording) R.drawable.ic_dictation_stop else R.drawable.ic_dictation_mic),
                contentDescription = dictationDescription(description, recording),
                tint = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun ModelSetupDialog(
    engine: DictationEngine,
    installation: ModelInstallation,
    offerSetup: Boolean,
    onDownload: () -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
    onUseDefault: () -> Unit,
) {
    when (installation) {
        ModelInstallation.Installed -> Unit
        is ModelInstallation.Installing -> AlertDialog(
            onDismissRequest = onCancel,
            title = { Text(installation.stage) },
            text = {
                val total = installation.total
                if (total == null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(
                    progress = { installation.bytes.toFloat() / total },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
        )
        ModelInstallation.Absent, is ModelInstallation.Failed -> {
            if (!offerSetup && installation == ModelInstallation.Absent) return
            val failure = installation as? ModelInstallation.Failed
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(if (failure == null) engine.info.setupTitle else engine.info.installFailedTitle) },
                text = {
                    Column {
                        Text(failure?.message ?: engine.info.setupMessage)
                        TextButton(onClick = onImport) { Text("Install from file") }
                        if (engine.info.optional) {
                            TextButton(onClick = onUseDefault) { Text("Use Phonon 2.5") }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = onDownload) {
                        Text(if (failure == null) engine.info.downloadAction else engine.info.retryAction)
                    }
                },
                dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
            )
        }
    }
}
