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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

fun interface Transcriber {
    suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String
    fun preload() = Unit

    /**
     * Releases the engine hold this transcriber took when the controller latched it for a take.
     * The controller calls this once when the take ends or is cancelled. Models that do not hold a
     * native engine open leave the default no-op.
     */
    fun release() = Unit
}

data class PcmChunk(val pcm: ShortArray, val sampleRate: Int)

fun interface Recorder {
    suspend fun record(shouldStop: () -> Boolean, onChunk: (PcmChunk) -> Unit, onStarted: () -> Unit)

    /** Opens the archive for one recording. The default keeps no audio. */
    fun audio(recordingId: String, sampleRate: Int): AudioSink = AudioSink.Discard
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

    /** Leaving the foreground stops capture. A completed recording can still be reviewed. */
    fun leaveForeground() {
        when (state.value) {
            DictationState.Starting -> cancel()
            is DictationState.Recording -> stop()
            else -> Unit
        }
    }
}

/**
 * Drives one recording at a time: capture, transcription, review, and the archive record that
 * outlives it. Every take that captured audio is kept, whether it was inserted, edited, or thrown
 * away, so the corpus also contains what the user rejected.
 *
 * ```
 * Idle -> Starting -> Recording --[stop or leave foreground]--> Transcribing -> Review
 *           |                                                      |           |
 *           +--[leave foreground]--> Idle                          +-> Failure +-> Saving
 * ```
 *
 * [transcriberForTake] is called once when a take starts and that transcriber serves the whole
 * take. A user who changes the speech engine while a recording is being transcribed still gets
 * the engine's result for the take they started, and the next take uses the new choice.
 */
class DictationController(
    private val transcriberForTake: () -> Transcriber,
    private val recorder: Recorder,
    private val corrections: Corrections,
    private val scope: CoroutineScope,
    private val paste: (String) -> Unit,
) : Dictation {
    /** The single-engine form, for callers that never change engines. */
    constructor(
        transcriber: Transcriber,
        recorder: Recorder,
        corrections: Corrections,
        scope: CoroutineScope,
        paste: (String) -> Unit,
    ) : this({ transcriber }, recorder, corrections, scope, paste)

    /** Everything one recording owns, held apart from the controller so a cancel cannot race a restart. */
    private class Take(val id: String, val transcriber: Transcriber) {
        val heard = StringBuilder()
        var pasted: String? = null
        var audio: AudioCapture? = null
        var sink: AudioSink? = null
        var saved = false
        private val released = AtomicBoolean()

        /** Releases the latched engine once, whether the take finished or was cancelled. */
        fun release() {
            if (released.compareAndSet(false, true)) transcriber.release()
        }
    }

    private val current = MutableStateFlow<DictationState>(DictationState.Idle)
    override val state: StateFlow<DictationState> = current.asStateFlow()

    private var work: Job? = null
    private var stopRecording: CompletableDeferred<Unit>? = null
    private var take: Take? = null

    override fun start(granted: Boolean) {
        if (current.value != DictationState.Idle) return
        if (!granted) {
            current.value = DictationState.PermissionDenied
            return
        }

        val stop = CompletableDeferred<Unit>()
        // Latch the engine at the tap, before capture starts, so a selection made while the
        // microphone is open cannot split one take across two engines.
        val active = Take(UUID.randomUUID().toString(), transcriberForTake())
        stopRecording = stop
        take = active
        current.value = DictationState.Starting
        work = scope.launch {
            try {
                val heard = transcribeRecording(stop, active)
                val text = heard.dictationSingleLine().trim()
                val result = if (text.isBlank()) {
                    DictationState.Failure.NoSpeech
                } else {
                    val shown = try {
                        normalizeDictation(heard, corrections.aliases())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        text
                    }
                    DictationState.Review(DictationDraft(heard, shown, active.id))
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
        val active = take
        val finished = work
        val review = current.value
        val draft = when (review) {
            is DictationState.Review -> review.draft
            is DictationState.Saving -> review.correction.draft
            else -> null
        }
        take = null
        work = null
        stopRecording = null
        current.value = DictationState.Idle
        finished?.cancel()
        active?.release()
        if (active == null) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                finished?.join()
                if (active.saved) return@withContext
                val correction = when {
                    draft != null -> DictationCorrection(
                        draft,
                        active.pasted,
                        if (active.pasted == null) DictationAction.Discard else DictationAction.Insert,
                        active.audio,
                    )
                    active.heard.isNotBlank() || active.audio != null -> {
                        val heard = active.heard.toString()
                        DictationCorrection(
                            DictationDraft(heard, heard.dictationSingleLine().trim(), active.id),
                            null,
                            DictationAction.Discard,
                            active.audio,
                        )
                    }
                    else -> null
                }
                if (correction != null) runCatching { corrections.saveCorrection(correction) }
            }
        }
    }

    private suspend fun transcribeRecording(stop: CompletableDeferred<Unit>, active: Take): String = coroutineScope {
        val chunks = Channel<PcmChunk>(Channel.UNLIMITED)
        launch {
            try {
                recorder.record({ stop.isCompleted }, { chunks.trySend(it).getOrThrow() }) {
                    ensureActive()
                    current.value = DictationState.Recording()
                    active.transcriber.preload()
                }
                ensureActive()
                current.value = DictationState.Transcribing
            } finally {
                stop.complete(Unit)
                chunks.close()
            }
        }
        try {
            for (chunk in chunks) {
                keepAudio(active, chunk)
                if (chunk.pcm.all { it == 0.toShort() }) continue
                val heard = active.transcriber.transcribe(chunk.pcm, chunk.sampleRate).trim()
                if (heard.isBlank()) continue
                if (active.heard.isNotEmpty()) active.heard.append(' ')
                active.heard.append(heard)
                val recording = current.value as? DictationState.Recording
                if (recording != null) {
                    ensureActive()
                    current.value = recording.copy(subtitle = heard.dictationSingleLine().trim())
                }
            }
        } finally {
            active.sink?.let { audio -> active.audio = runCatching { audio.close() }.getOrNull() }
            active.sink = null
            active.release()
        }
        active.heard.toString()
    }

    /** Archives each emitted chunk and discards the archive if any chunk fails to write. */
    private fun keepAudio(active: Take, chunk: PcmChunk) {
        val audio = active.sink ?: run {
            val opened = runCatching { recorder.audio(active.id, chunk.sampleRate) }.getOrDefault(AudioSink.Discard)
            active.sink = opened
            opened
        }
        try {
            audio.write(chunk.pcm)
        } catch (_: Exception) {
            active.sink = AudioSink.Discard
            runCatching { audio.close() }
        }
    }

    private fun insert(review: DictationState.Review) {
        if (review.text.isBlank()) return
        try {
            paste(review.text)
        } catch (error: Exception) {
            current.value = review.copy(error = InsertFailure(error.message))
            return
        }
        take?.pasted = review.text
        save(DictationCorrection(review.draft, review.text, DictationAction.Insert, take?.audio))
    }

    private fun save(correction: DictationCorrection) {
        val saving = DictationState.Saving(correction)
        current.value = saving
        val active = take
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val saved = withContext(NonCancellable) {
                runCatching { corrections.saveCorrection(correction) }.isSuccess
            }
            if (saved) active?.saved = true
            if (current.value === saving) {
                current.value = if (saved) DictationState.Idle else saving.copy(failed = true)
            }
        }
    }
}
