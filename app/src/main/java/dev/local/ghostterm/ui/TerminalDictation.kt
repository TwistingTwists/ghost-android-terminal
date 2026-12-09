package dev.local.ghostterm.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.R
import dev.local.ghostterm.TerminalApp
import dev.local.ghostterm.core.Installation
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.runtime.DictationAudioSpan
import dev.local.ghostterm.runtime.DictationCorrection
import dev.local.ghostterm.runtime.DictationDraft
import dev.local.ghostterm.runtime.DictationRecorder
import dev.local.ghostterm.runtime.applyDictationAliases
import dev.local.ghostterm.runtime.dictationSingleLine
import dev.local.ghostterm.runtime.markDictation
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface DictationState {
    data object Idle : DictationState
    data object Starting : DictationState
    data class Recording(val stop: CompletableDeferred<Unit>, val subtitle: String = "") : DictationState
    data object Transcribing : DictationState
    data object PermissionDenied : DictationState
    data class Review(val draft: DictationDraft, val text: String = draft.shown, val error: String? = null) : DictationState
    data class Saving(val correction: DictationCorrection, val failed: Boolean = false) : DictationState
    data class Failed(val message: String) : DictationState
}

internal class TerminalDictation(
    private val app: TerminalApp,
    private val scope: CoroutineScope,
) {
    private val model = app.phononModel
    var state by mutableStateOf<DictationState>(DictationState.Idle)
        private set
    private var work: Job? = null

    fun stop() {
        val recording = state as? DictationState.Recording ?: return
        markDictation("tap_stop")
        recording.stop.complete(Unit)
        state = DictationState.Transcribing
    }


    fun dictate(requestPermission: () -> Unit) {
        if (state != DictationState.Idle) return
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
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
                val (recording, preview) = captureWithPreviews(stop)
                val canReuse = preview != null && preview.first == recording.finalSpan && preview.second.isNotBlank()
                val heard = when {
                    canReuse -> {
                        markDictation("final_mode kind=reused")
                        checkNotNull(preview).second
                    }
                    recording.pcm.any { it != 0.toShort() } -> {
                        markDictation("final_mode kind=full")
                        model.transcribe(recording.pcm, recording.sampleRate)
                    }
                    else -> ""
                }
                markDictation("asr_return")
                val text = heard.dictationSingleLine().trim()
                state = if (text.isBlank()) DictationState.Failed("No speech detected.")
                else {
                    markDictation("aliases_begin")
                    val shown = try {
                        applyDictationAliases(text, app.dictationStore.aliases())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        text
                    }
                    markDictation("review_state")
                    DictationState.Review(DictationDraft(heard, shown))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                state = DictationState.Failed(error.message ?: "Could not transcribe the recording.")
            }
        }
    }

    private suspend fun captureWithPreviews(stop: CompletableDeferred<Unit>) = coroutineScope {
        val snapshots = Channel<DictationRecorder.Preview>(Channel.CONFLATED)
        var latest: Pair<DictationAudioSpan, String>? = null
        val decoder = launch {
            for (snapshot in snapshots) {
                if (stop.isCompleted) break
                markDictation("preview_begin from=${snapshot.span.start} to=${snapshot.span.end}")
                val heard = try {
                    model.transcribe(snapshot.pcm, snapshot.sampleRate)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    continue
                }
                markDictation("preview_end")
                latest = snapshot.span to heard
                val recording = state as? DictationState.Recording
                if (recording != null && heard.isNotBlank()) {
                    state = recording.copy(subtitle = heard.dictationSingleLine().trim())
                }
            }
        }
        val recording = try {
            DictationRecorder.record({ stop.isCompleted }, { snapshots.trySend(it) }) {
                markDictation("record_ready")
                state = DictationState.Recording(stop)
                model.preload()
            }
        } finally {
            stop.complete(Unit)
            snapshots.close()
        }
        markDictation("capture_finish")
        state = DictationState.Transcribing
        decoder.join()
        recording to latest
    }

    fun edit(text: String) {
        val review = state as? DictationState.Review ?: return
        state = review.copy(text = text.dictationSingleLine(), error = null)
    }

    fun insert(session: TerminalSession) {
        val review = state as? DictationState.Review ?: return
        val text = review.text
        if (text.isBlank()) return
        try {
            session.paste(text)
        } catch (error: Exception) {
            state = review.copy(error = error.message ?: "Could not insert the transcript.")
            return
        }
        if (text == review.draft.shown) state = DictationState.Idle
        else save(DictationCorrection(review.draft, text))
    }

    fun retrySave() {
        val saving = state as? DictationState.Saving ?: return
        if (saving.failed) save(saving.correction)
    }

    private fun save(correction: DictationCorrection) {
        val saving = DictationState.Saving(correction)
        state = saving
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val saved = withContext(NonCancellable) {
                runCatching { app.dictationStore.saveCorrection(correction) }.isSuccess
            }
            if (state === saving) {
                state = if (saved) DictationState.Idle else saving.copy(failed = true)
            }
        }
    }

    fun cancel() {
        work?.cancel()
        work = null
        state = DictationState.Idle
    }
}

@Composable
internal fun rememberTerminalDictation(session: TerminalSession): TerminalDictation {
    val app = LocalContext.current.applicationContext as TerminalApp
    val scope = rememberCoroutineScope()
    return remember(session) { TerminalDictation(app, scope) }
}

@Composable
internal fun DictationSubtitle(dictation: TerminalDictation, modifier: Modifier = Modifier) {
    val recording = dictation.state as? DictationState.Recording ?: return
    val subtitle = recording.subtitle
    if (subtitle.isBlank()) return
    val drawn = remember(subtitle) { AtomicBoolean() }
    val latest = subtitle.takeLast(110).let { if (subtitle.length > 110) it.substringAfter(' ', it) else it }
    Surface(
        modifier = modifier.drawWithContent {
            drawContent()
            if (drawn.compareAndSet(false, true)) markDictation("caption_draw")
        }.semantics { liveRegion = LiveRegionMode.Polite },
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

@Composable
internal fun DictationButton(session: TerminalSession, dictation: TerminalDictation) {
    val context = LocalContext.current.applicationContext as TerminalApp
    val model = context.phononModel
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
    val recordDrawn = remember(state is DictationState.Recording) { AtomicBoolean() }
    IconButton(
        onClick = {
            if (state is DictationState.Recording) {
                dictation.stop()
            } else if (installation == Installation.Installed) {
                markDictation("tap_mic")
                dictation.dictate { permission.launch(Manifest.permission.RECORD_AUDIO) }
            } else offerSetup = true
        },
        modifier = Modifier.size(48.dp).then(if (recording) Modifier.keepScreenOn() else Modifier)
            .drawWithContent {
                drawContent()
                if (recording && recordDrawn.compareAndSet(false, true)) markDictation("record_draw")
            },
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
                val view = LocalView.current
                val drawn = remember(state.draft.id) { AtomicBoolean() }
                OutlinedTextField(
                    value = state.text,
                    onValueChange = dictation::edit,
                    label = { Text("Transcript") },
                    isError = state.error != null,
                    supportingText = state.error?.let { { Text(it) } },
                    minLines = 2,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth().drawWithContent {
                        drawContent()
                        if (drawn.compareAndSet(false, true)) {
                            markDictation("review_draw")
                            if (Build.VERSION.SDK_INT >= 29 && view.isHardwareAccelerated) {
                                view.viewTreeObserver.registerFrameCommitCallback { markDictation("review_commit") }
                            }
                        }
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = { dictation.insert(session) }, enabled = state.text.isNotBlank()) { Text("Insert") }
            },
            dismissButton = { TextButton(onClick = dictation::cancel) { Text("Discard") } },
        )
        is DictationState.Saving -> if (state.failed) AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Correction not saved") },
            text = { Text("The transcript was inserted. Retry to save the correction.") },
            confirmButton = { TextButton(onClick = dictation::retrySave) { Text("Retry") } },
            dismissButton = { TextButton(onClick = dictation::cancel) { Text("Close") } },
        ) else Unit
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
