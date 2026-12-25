package dev.local.ghostterm.core.dictation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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

enum class ReviewTail { Decoding, ArmedInsert, Ready }

sealed interface DictationState {
    data object Idle : DictationState
    data object Starting : DictationState
    data class Recording(val transcript: String = "") : DictationState
    data object PermissionDenied : DictationState
    data class Review(
        val draft: DictationDraft,
        val text: String = draft.shown,
        val tail: ReviewTail = ReviewTail.Ready,
        val error: InsertFailure? = null,
    ) : DictationState
    data class Inserted(val recordingId: String, val text: String) : DictationState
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
 * Drives one recording at a time: capture, live transcription, docked review, paste confirmation,
 * and the archive record that outlives it. Every take that captured audio is kept, whether it was
 * inserted, edited, or thrown away, so the corpus also contains what the user rejected.
 *
 * ```
 * Idle / Inserted --[start(granted)]--> Starting --[onStarted]--> Recording(transcript)
 *   |                                     |                         |
 *   +--[start(!granted)]--> PermissionDenied   +--[leaveForeground]--> Idle  +--[stop / EOF / leaveForeground]--> Review(Decoding)
 *                                                                                                          |        ^
 *                                                                                 +--[confirm]--> Review(ArmedInsert)
 *                                                                                 |                 | (edit / leaveForeground disarms)
 *                                                                                 v                 v
 *                                                                           Review(Ready) --[confirm]--> Inserted --[hold + save]--> Idle
 *                                                                                 |                         |
 *                                                                                 +--[no speech / error]--> Failure   +--[save fails]--> Saving(failed)
 *                                                                                                                                             |
 *                                                                                                                           +--[confirm]--> Saving -> Idle
 * Any state --[cancel]--> Idle (discards unpasted takes; never duplicates an already-pasted Insert)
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
    private val holdInserted: suspend () -> Unit = {},
    private val paste: (String) -> Unit,
) : Dictation {
    /** The single-engine form, for callers that never change engines. */
    constructor(
        transcriber: Transcriber,
        recorder: Recorder,
        corrections: Corrections,
        scope: CoroutineScope,
        holdInserted: suspend () -> Unit = {},
        paste: (String) -> Unit,
    ) : this({ transcriber }, recorder, corrections, scope, holdInserted, paste)

    /** Everything one recording owns, held apart from the controller so a cancel cannot race a restart. */
    private class Take(
        val id: String,
        val transcriber: Transcriber,
        val stopRecording: CompletableDeferred<Unit>,
    ) {
        var work: Job? = null
        var saveJob: Job? = null
        var holdJob: Job? = null
        val heard = StringBuilder()
        var aliases: List<DictationAlias> = emptyList()
        var userEdited = false
        var inserting = false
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

    private class CancelPlan(
        val active: Take,
        val state: DictationState,
        val work: Job?,
        val holdJob: Job?,
        val alreadyHandled: Boolean,
    )

    private class PastePlan(
        val active: Take,
        val draft: DictationDraft,
        val text: String,
    )

    private class RetryPlan(
        val active: Take,
        val saving: DictationState.Saving,
    )

    private val lock = Any()
    private val current = MutableStateFlow<DictationState>(DictationState.Idle)
    override val state: StateFlow<DictationState> = current.asStateFlow()

    private var take: Take? = null
    private var startEpoch = 0L

    override fun start(granted: Boolean) {
        var previousHold: Job? = null
        var epoch = 0L
        val proceed = synchronized(lock) {
            val state = current.value
            if (state != DictationState.Idle && state !is DictationState.Inserted) return
            if (state is DictationState.Inserted) {
                previousHold = take?.holdJob
                take = null
            }
            if (!granted) {
                current.value = DictationState.PermissionDenied
                false
            } else {
                epoch = ++startEpoch
                current.value = DictationState.Starting
                true
            }
        }
        previousHold?.cancel()
        if (!proceed) return

        // Latch the engine outside the lock so a selection change mid-take never splits two engines.
        val transcriber = try {
            transcriberForTake()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            synchronized(lock) {
                if (current.value == DictationState.Starting && take == null && startEpoch == epoch) {
                    current.value = DictationState.Failure.Transcription(error.message)
                }
            }
            return
        }

        val active = Take(UUID.randomUUID().toString(), transcriber, CompletableDeferred())
        val job = scope.launch(start = CoroutineStart.LAZY) { runTake(active) }
        active.work = job
        val installed = synchronized(lock) {
            if (current.value == DictationState.Starting && take == null && startEpoch == epoch) {
                take = active
                true
            } else {
                false
            }
        }
        if (installed) {
            job.start()
        } else {
            job.cancel()
            active.release()
        }
    }

    override fun stop() {
        val signal = synchronized(lock) {
            if (current.value !is DictationState.Recording) return
            val active = take ?: return
            enterReviewDecodingLocked(active)
            active.stopRecording
        }
        signal.complete(Unit)
    }

    override fun edit(text: String) {
        synchronized(lock) {
            val review = current.value as? DictationState.Review ?: return
            val active = take ?: return
            if (active.inserting) return
            active.userEdited = true
            val nextTail = if (review.tail == ReviewTail.ArmedInsert) ReviewTail.Decoding else review.tail
            current.value = review.copy(text = text.dictationSingleLine(), tail = nextTail, error = null)
        }
    }

    override fun confirm() {
        var pastePlan: PastePlan? = null
        var retryPlan: RetryPlan? = null
        synchronized(lock) {
            when (val state = current.value) {
                is DictationState.Review -> {
                    val active = take ?: return
                    if (active.inserting || active.pasted != null) return
                    when (state.tail) {
                        ReviewTail.Decoding -> {
                            current.value = state.copy(tail = ReviewTail.ArmedInsert, error = null)
                        }
                        ReviewTail.ArmedInsert -> Unit
                        ReviewTail.Ready -> {
                            if (state.text.isBlank()) return
                            active.inserting = true
                            pastePlan = PastePlan(active, state.draft, state.text)
                        }
                    }
                }
                is DictationState.Saving -> {
                    val active = take ?: return
                    if (!state.failed) return
                    val saving = state.copy(failed = false)
                    current.value = saving
                    retryPlan = RetryPlan(active, saving)
                }
                else -> Unit
            }
        }
        pastePlan?.let { performPaste(it.active, it.draft, it.text) }
        retryPlan?.let { launchRetrySave(it.active, it.saving) }
    }

    override fun leaveForeground() {
        var cancelPlan: CancelPlan? = null
        var stopSignal: CompletableDeferred<Unit>? = null
        var holdToCancel: Job? = null
        synchronized(lock) {
            when (val state = current.value) {
                DictationState.Starting -> cancelPlan = cancelLocked()
                is DictationState.Recording -> {
                    val active = take
                    if (active != null) {
                        enterReviewDecodingLocked(active)
                        stopSignal = active.stopRecording
                    }
                }
                is DictationState.Review -> {
                    if (state.tail == ReviewTail.ArmedInsert) {
                        current.value = state.copy(tail = ReviewTail.Decoding)
                    }
                }
                is DictationState.Inserted -> {
                    holdToCancel = take?.holdJob
                    take = null
                    current.value = DictationState.Idle
                }
                else -> Unit
            }
        }
        executeCancel(cancelPlan)
        stopSignal?.complete(Unit)
        holdToCancel?.cancel()
    }

    override fun cancel() {
        val plan = synchronized(lock) { cancelLocked() }
        executeCancel(plan)
    }

    private fun cancelLocked(): CancelPlan? {
        val active = take
        val state = current.value
        take = null
        current.value = DictationState.Idle
        if (active == null) return null
        val alreadyHandled = active.pasted != null || active.saveJob != null
        return CancelPlan(active, state, active.work, active.holdJob, alreadyHandled)
    }

    private fun executeCancel(plan: CancelPlan?) {
        if (plan == null) return
        plan.holdJob?.cancel()
        plan.work?.cancel()
        plan.active.release()
        if (plan.alreadyHandled) return
        val draft = when (val state = plan.state) {
            is DictationState.Review -> state.draft
            is DictationState.Saving -> state.correction.draft
            else -> null
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                plan.work?.join()
                val correction = synchronized(lock) {
                    if (plan.active.saved || plan.active.pasted != null || plan.active.saveJob != null) {
                        null
                    } else {
                        discardCorrectionLocked(plan.active, draft)
                    }
                }
                if (correction != null) saveCorrectionSafely(correction)
            }
        }
    }

    private fun discardCorrectionLocked(active: Take, draft: DictationDraft?): DictationCorrection? {
        val heard = active.heard.toString()
        val finalDraft = when {
            draft != null && draft.heard.isNotBlank() && draft.heard.length >= heard.length -> draft
            heard.isNotBlank() || active.audio != null -> DictationDraft(
                heard,
                normalizeDictation(heard, active.aliases),
                active.id,
            )
            draft != null && active.audio != null -> draft
            else -> null
        } ?: return null
        return DictationCorrection(finalDraft, null, DictationAction.Discard, active.audio)
    }

    private suspend fun runTake(active: Take) {
        try {
            coroutineScope {
                val aliasesJob = async { fetchAndApplyAliases(active) }
                transcribeRecording(active)
                aliasesJob.await()
            }
            finishTake(active)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            synchronized(lock) {
                if (take === active) {
                    current.value = DictationState.Failure.Transcription(error.message)
                }
            }
        }
    }

    private suspend fun fetchAndApplyAliases(active: Take) {
        val loaded = try {
            corrections.aliases()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            if (take !== active) return
            active.aliases = loaded
            if (active.heard.isEmpty()) return
            val rawHeard = active.heard.toString()
            val shown = normalizeDictation(rawHeard, loaded)
            when (val state = current.value) {
                is DictationState.Recording -> current.value = state.copy(transcript = shown)
                is DictationState.Review -> {
                    val draft = DictationDraft(rawHeard, shown, active.id)
                    val nextText = if (active.userEdited) state.text else shown
                    current.value = state.copy(draft = draft, text = nextText)
                }
                else -> Unit
            }
        }
    }

    private suspend fun transcribeRecording(active: Take) = coroutineScope {
        val chunks = Channel<PcmChunk>(Channel.UNLIMITED)
        launch {
            try {
                recorder.record({ active.stopRecording.isCompleted }, { chunks.trySend(it).getOrThrow() }) {
                    val started = synchronized(lock) {
                        if (take === active && current.value == DictationState.Starting) {
                            current.value = DictationState.Recording()
                            true
                        } else {
                            false
                        }
                    }
                    if (started) active.transcriber.preload()
                }
                ensureActive()
                synchronized(lock) {
                    if (take === active && current.value is DictationState.Recording) {
                        enterReviewDecodingLocked(active)
                    }
                }
            } finally {
                active.stopRecording.complete(Unit)
                chunks.close()
            }
        }
        try {
            for (chunk in chunks) {
                keepAudio(active, chunk)
                if (chunk.pcm.all { it == 0.toShort() }) continue
                val heard = active.transcriber.transcribe(chunk.pcm, chunk.sampleRate).trim()
                if (heard.isBlank()) continue
                appendChunk(active, heard)
            }
        } finally {
            val sink = active.sink
            active.sink = null
            val capture = if (sink != null) closeSinkSafely(sink) else null
            synchronized(lock) { active.audio = capture }
            active.release()
        }
    }

    private fun appendChunk(active: Take, chunkHeard: String) {
        synchronized(lock) {
            if (take !== active) return
            if (active.heard.isNotEmpty()) active.heard.append(' ')
            active.heard.append(chunkHeard)
            val rawHeard = active.heard.toString()
            val shown = normalizeDictation(rawHeard, active.aliases)
            when (val state = current.value) {
                is DictationState.Recording -> current.value = state.copy(transcript = shown)
                is DictationState.Review -> {
                    val draft = DictationDraft(rawHeard, shown, active.id)
                    val nextText = if (!active.userEdited) {
                        shown
                    } else {
                        appendEditedPiece(state.text, normalizeDictation(chunkHeard, active.aliases))
                    }
                    current.value = state.copy(draft = draft, text = nextText)
                }
                else -> Unit
            }
        }
    }

    private fun finishTake(active: Take) {
        val pastePlan = synchronized(lock) {
            if (take !== active) return
            val rawHeard = active.heard.toString()
            val shown = normalizeDictation(rawHeard, active.aliases)
            val state = current.value
            val finalText = if (active.userEdited && state is DictationState.Review) state.text else shown
            if (rawHeard.isBlank() && finalText.isBlank()) {
                current.value = DictationState.Failure.NoSpeech
                return
            }
            val finalDraft = DictationDraft(rawHeard, shown, active.id)
            if (state is DictationState.Review && state.tail == ReviewTail.ArmedInsert && finalText.isNotBlank()) {
                if (active.inserting || active.pasted != null) return
                active.inserting = true
                PastePlan(active, finalDraft, finalText)
            } else {
                current.value = DictationState.Review(finalDraft, text = finalText, tail = ReviewTail.Ready)
                null
            }
        }
        pastePlan?.let { performPaste(it.active, it.draft, it.text) }
    }

    private fun enterReviewDecodingLocked(active: Take) {
        val rawHeard = active.heard.toString()
        val shown = normalizeDictation(rawHeard, active.aliases)
        current.value = DictationState.Review(
            draft = DictationDraft(rawHeard, shown, active.id),
            text = shown,
            tail = ReviewTail.Decoding,
        )
    }

    /** Archives each emitted chunk and discards the archive if any chunk fails to write. */
    private fun keepAudio(active: Take, chunk: PcmChunk) {
        val audio = active.sink ?: run {
            val opened = try {
                recorder.audio(active.id, chunk.sampleRate)
            } catch (_: Exception) {
                AudioSink.Discard
            }
            active.sink = opened
            opened
        }
        try {
            audio.write(chunk.pcm)
        } catch (_: Exception) {
            active.sink = AudioSink.Discard
            closeSinkSafely(audio)
        }
    }

    private fun closeSinkSafely(sink: AudioSink): AudioCapture? = try {
        sink.close()
    } catch (_: Exception) {
        null
    }

    private fun performPaste(active: Take, draft: DictationDraft, text: String) {
        try {
            paste(text)
        } catch (cancelled: CancellationException) {
            synchronized(lock) { active.inserting = false }
            throw cancelled
        } catch (error: Exception) {
            synchronized(lock) {
                active.inserting = false
                if (take === active) {
                    current.value = DictationState.Review(draft, text, ReviewTail.Ready, InsertFailure(error.message))
                }
            }
            return
        }

        val inserted = DictationState.Inserted(draft.id, text)
        val correction = synchronized(lock) {
            active.inserting = false
            active.pasted = text
            if (take === active) current.value = inserted
            DictationCorrection(draft, text, DictationAction.Insert, active.audio)
        }

        val saveJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val ok = withContext(NonCancellable) { saveCorrectionSafely(correction) }
            val holdToCancel = synchronized(lock) {
                if (ok) {
                    active.saved = true
                    null
                } else if (take === active && current.value === inserted) {
                    current.value = DictationState.Saving(correction, failed = true)
                    active.holdJob
                } else {
                    null
                }
            }
            holdToCancel?.cancel()
        }

        val shouldHold = synchronized(lock) {
            active.saveJob = saveJob
            take === active && current.value === inserted
        }
        if (shouldHold) launchHold(active, inserted, correction, saveJob)
    }

    private fun launchHold(
        active: Take,
        inserted: DictationState.Inserted,
        correction: DictationCorrection,
        saveJob: Job,
    ) {
        val holdJob = scope.launch(start = CoroutineStart.LAZY) {
            holdInserted()
            saveJob.join()
            synchronized(lock) {
                if (take === active && current.value === inserted) {
                    current.value = if (active.saved) {
                        DictationState.Idle
                    } else {
                        DictationState.Saving(correction, failed = true)
                    }
                }
            }
        }
        val startHold = synchronized(lock) {
            if (take === active && current.value === inserted) {
                active.holdJob = holdJob
                true
            } else {
                false
            }
        }
        if (startHold) holdJob.start() else holdJob.cancel()
    }

    private fun launchRetrySave(active: Take, saving: DictationState.Saving) {
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val ok = withContext(NonCancellable) { saveCorrectionSafely(saving.correction) }
            synchronized(lock) {
                if (ok) active.saved = true
                if (take === active && current.value === saving) {
                    current.value = if (ok) DictationState.Idle else saving.copy(failed = true)
                }
            }
        }
        synchronized(lock) {
            if (take === active) active.saveJob = job
        }
    }

    private suspend fun saveCorrectionSafely(correction: DictationCorrection): Boolean = try {
        corrections.saveCorrection(correction)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}

private fun appendEditedPiece(existing: String, piece: String): String = when {
    piece.isBlank() -> existing
    existing.isBlank() -> piece
    existing.last().isWhitespace() -> existing + piece
    else -> "$existing $piece"
}
