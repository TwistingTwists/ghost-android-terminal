package dev.local.ghostterm.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.R
import dev.local.ghostterm.TerminalApp
import dev.local.ghostterm.core.Installation
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.runtime.DictationRecorder
import dev.local.ghostterm.runtime.PhononModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private sealed interface DictationState {
    data object Idle : DictationState
    data object Starting : DictationState
    data class Recording(val stop: CompletableDeferred<Unit>) : DictationState
    data object Transcribing : DictationState
    data object PermissionDenied : DictationState
    data class Review(val text: String, val error: String? = null) : DictationState
    data class Failed(val message: String) : DictationState
}

private class TerminalDictation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val model: PhononModel,
) {
    var state by mutableStateOf<DictationState>(DictationState.Idle)
        private set
    private var work: Job? = null

    fun dictate(requestPermission: () -> Unit) {
        if (state != DictationState.Idle) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            record()
        } else {
            requestPermission()
        }
    }

    fun permissionResult(granted: Boolean) {
        if (state != DictationState.Idle) return
        if (granted) record() else state = DictationState.PermissionDenied
    }

    private fun record() {
        state = DictationState.Starting
        val stop = CompletableDeferred<Unit>()
        work = scope.launch {
            try {
                val recording = DictationRecorder.record({ stop.isCompleted }) {
                    state = DictationState.Recording(stop)
                    model.preload()
                }
                state = DictationState.Transcribing
                val text = if (recording.pcm.any { it != 0.toShort() }) {
                    model.transcribe(recording.pcm, recording.sampleRate).singleLine().trim()
                } else ""
                state = if (text.isBlank()) DictationState.Failed("No speech detected.") else DictationState.Review(text)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                state = DictationState.Failed(error.message ?: "Could not transcribe the recording.")
            }
        }
    }

    fun edit(text: String) {
        state = DictationState.Review(text.singleLine())
    }

    fun insert(session: TerminalSession) {
        val draft = state as? DictationState.Review ?: return
        val text = draft.text.singleLine()
        if (text.isBlank()) return
        try {
            session.paste(text)
            state = DictationState.Idle
        } catch (error: Exception) {
            state = draft.copy(error = error.message ?: "Could not insert the transcript.")
        }
    }

    fun cancel() {
        work?.cancel()
        work = null
        state = DictationState.Idle
    }
}

private fun String.singleLine(): String = buildString(length) {
    for (character in this@singleLine.replace("\r\n", "\n")) {
        when (character) {
            '\r', '\n', '\t', '\u0085', '\u2028', '\u2029' -> append(' ')
            else -> if (!character.isISOControl()) append(character)
        }
    }
}

@Composable
internal fun DictationButton(session: TerminalSession) {
    val context = LocalContext.current.applicationContext
    val model = (context as TerminalApp).phononModel
    val scope = rememberCoroutineScope()
    val dictation = remember(session) { TerminalDictation(context, scope, model) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), dictation::permissionResult)
    val installation by model.installation.collectAsStateWithLifecycle()
    var offerSetup by remember { mutableStateOf(false) }
    val pickArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { archive ->
        if (archive != null) {
            offerSetup = false
            model.install(archive)
        }
    }
    DisposableEffect(dictation) { onDispose { dictation.cancel() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { dictation.cancel() }

    val state = dictation.state
    val recording = state is DictationState.Recording
    IconButton(
        onClick = {
            if (state is DictationState.Recording) state.stop.complete(Unit)
            else if (installation == Installation.Installed) {
                dictation.dictate { permission.launch(Manifest.permission.RECORD_AUDIO) }
            } else offerSetup = true
        },
        modifier = Modifier.size(48.dp).then(if (recording) Modifier.keepScreenOn() else Modifier),
        enabled = state == DictationState.Idle || recording,
    ) {
        if (state == DictationState.Starting) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp))
        } else {
            Icon(
                painterResource(if (recording) R.drawable.ic_dictation_stop else R.drawable.ic_dictation_mic),
                contentDescription = if (recording) "Stop dictation" else "Dictate",
                tint = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        }
    }

    when (state) {
        DictationState.Idle -> ModelSetupDialog(
            installation = installation,
            offerSetup = offerSetup,
            onDownload = {
                offerSetup = false
                model.install()
            },
            onImport = { pickArchive.launch(arrayOf("*/*")) },
            onDismiss = {
                offerSetup = false
                model.dismissFailure()
            },
            onCancel = model::cancelInstall,
        )
        DictationState.Starting, is DictationState.Recording -> Unit
        DictationState.Transcribing -> AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Transcribing") },
            text = { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = dictation::cancel) { Text("Cancel") } },
        )
        DictationState.PermissionDenied -> AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Microphone access") },
            text = { Text("Allow microphone access for Ghost Terminal in Android settings to dictate.") },
            confirmButton = {
                TextButton(onClick = {
                    dictation.cancel()
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = dictation::cancel) { Text("Cancel") } },
        )
        is DictationState.Review -> AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Review dictation") },
            text = {
                OutlinedTextField(
                    value = state.text,
                    onValueChange = dictation::edit,
                    label = { Text("Transcript") },
                    isError = state.error != null,
                    supportingText = state.error?.let { { Text(it) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = { dictation.insert(session) }, enabled = state.text.isNotBlank()) { Text("Insert") }
            },
            dismissButton = { TextButton(onClick = dictation::cancel) { Text("Discard") } },
        )
        is DictationState.Failed -> AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Dictation") },
            text = { Text(state.message) },
            confirmButton = { TextButton(onClick = dictation::cancel) { Text("OK") } },
        )
    }
}

@Composable
private fun ModelSetupDialog(
    installation: Installation,
    offerSetup: Boolean,
    onDownload: () -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
) {
    when (installation) {
        Installation.Installed -> Unit
        is Installation.Installing -> AlertDialog(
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
        Installation.Absent, is Installation.Failed -> {
            if (!offerSetup && installation == Installation.Absent) return
            val failure = installation as? Installation.Failed
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(if (failure == null) "Set up offline dictation" else "Could not install Phonon 2.5") },
                text = {
                    Column {
                        Text(failure?.message ?: "Download Phonon 2.5 (183 MB) to transcribe speech on this device.")
                        TextButton(onClick = onImport) { Text("Install from file") }
                    }
                },
                confirmButton = {
                    TextButton(onClick = onDownload) { Text(if (failure == null) "Download" else "Retry download") }
                },
                dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
            )
        }
    }
}
