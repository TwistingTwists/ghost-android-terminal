package dev.local.ghostterm.core.dictation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun interface Transcriber {
    suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String
    fun preload() = Unit
}

data class PcmChunk(val pcm: ShortArray, val sampleRate: Int)

fun interface Recorder {
    suspend fun record(shouldStop: () -> Boolean, onChunk: (PcmChunk) -> Unit, onStarted: () -> Unit)
}

interface Corrections {
    suspend fun aliases(): List<DictationAlias>
    suspend fun saveCorrection(correction: DictationCorrection)
}

sealed interface DictationState {
    data object Idle : DictationState
    data object Starting : DictationState
    data class Recording(val subtitle: String = "") : DictationState
    data object Transcribing : DictationState
    data object PermissionDenied : DictationState
    data class Review(
        val draft: DictationDraft,
        val text: String = draft.shown,
        val error: InsertFailure? = null,
    ) : DictationState
    data class Saving(val correction: DictationCorrection, val failed: Boolean = false) : DictationState
    sealed interface Failure : DictationState {
        data object NoSpeech : Failure
        data class Transcription(val message: String?) : Failure
    }
}

data class InsertFailure(val message: String?)

interface Dictation {
    val state: StateFlow<DictationState>
    fun start(granted: Boolean)
    fun stop()
    fun edit(text: String)
    fun confirm()
    fun cancel()
}

/** Call commands and report recording start on the dispatcher of the supplied scope. */
class DictationController(
    private val transcriber: Transcriber,
    private val recorder: Recorder,
    private val corrections: Corrections,
    private val scope: CoroutineScope,
    private val paste: (String) -> Unit,
) : Dictation {
    private val current = MutableStateFlow<DictationState>(DictationState.Idle)
    override val state: StateFlow<DictationState> = current.asStateFlow()

    private var work: Job? = null
    private var stopRecording: CompletableDeferred<Unit>? = null

    override fun start(granted: Boolean) {
        if (current.value != DictationState.Idle) return
        if (!granted) {
            current.value = DictationState.PermissionDenied
            return
        }

        val stop = CompletableDeferred<Unit>()
        stopRecording = stop
        current.value = DictationState.Starting
        work = scope.launch {
            try {
                val heard = transcribeRecording(stop)
                val text = heard.dictationSingleLine().trim()
                val result = if (text.isBlank()) {
                    DictationState.Failure.NoSpeech
                } else {
                    val shown = try {
                        applyDictationAliases(text, corrections.aliases())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        text
                    }
                    DictationState.Review(DictationDraft(heard, shown))
                }
                ensureActive()
                current.value = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                current.value = DictationState.Failure.Transcription(error.message)
            } finally {
                if (stopRecording === stop) stopRecording = null
            }
        }
    }

    override fun stop() {
        if (current.value !is DictationState.Recording) return
        current.value = DictationState.Transcribing
        stopRecording?.complete(Unit)
    }

    override fun edit(text: String) {
        val review = current.value as? DictationState.Review ?: return
        current.value = review.copy(text = text.dictationSingleLine(), error = null)
    }

    override fun confirm() {
        when (val active = current.value) {
            is DictationState.Review -> insert(active)
            is DictationState.Saving -> if (active.failed) save(active.correction)
            else -> Unit
        }
    }

    override fun cancel() {
        work?.cancel()
        work = null
        stopRecording = null
        current.value = DictationState.Idle
    }

    private suspend fun transcribeRecording(stop: CompletableDeferred<Unit>): String = coroutineScope {
        val chunks = Channel<PcmChunk>(Channel.UNLIMITED)
        launch {
            try {
                recorder.record({ stop.isCompleted }, { chunks.trySend(it).getOrThrow() }) {
                    ensureActive()
                    current.value = DictationState.Recording()
                    transcriber.preload()
                }
                ensureActive()
                current.value = DictationState.Transcribing
            } finally {
                stop.complete(Unit)
                chunks.close()
            }
        }
        val transcript = StringBuilder()
        for (chunk in chunks) {
            if (chunk.pcm.all { it == 0.toShort() }) continue
            val heard = transcriber.transcribe(chunk.pcm, chunk.sampleRate).trim()
            if (heard.isBlank()) continue
            if (transcript.isNotEmpty()) transcript.append(' ')
            transcript.append(heard)
            val recording = current.value as? DictationState.Recording
            if (recording != null) {
                ensureActive()
                current.value = recording.copy(subtitle = heard.dictationSingleLine().trim())
            }
        }
        transcript.toString()
    }

    private fun insert(review: DictationState.Review) {
        if (review.text.isBlank()) return
        try {
            paste(review.text)
        } catch (error: Exception) {
            current.value = review.copy(error = InsertFailure(error.message))
            return
        }
        if (review.text == review.draft.shown) current.value = DictationState.Idle
        else save(DictationCorrection(review.draft, review.text))
    }

    private fun save(correction: DictationCorrection) {
        val saving = DictationState.Saving(correction)
        current.value = saving
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val saved = withContext(NonCancellable) {
                runCatching { corrections.saveCorrection(correction) }.isSuccess
            }
            if (current.value === saving) {
                current.value = if (saved) DictationState.Idle else saving.copy(failed = true)
            }
        }
    }
}
