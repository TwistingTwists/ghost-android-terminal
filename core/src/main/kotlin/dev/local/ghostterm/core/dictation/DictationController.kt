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

/** Identifies the speech engine latched for a take so UI surfaces stay consistent with it. */
data class DictationEngineTag(
    val id: String,
    val label: String,
    val optional: Boolean = false,
) {
    companion object {
        val Default = DictationEngineTag("", "")
    }
}

fun interface Transcriber {
    val engine: DictationEngineTag get() = DictationEngineTag.Default

    suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String
    /** A new, lazy session for this take, or null for independent speech chunks. */
    fun openStream(): TranscriptionStream? = null
    fun preload() = Unit

    /**
     * Releases the engine hold this transcriber took when the controller latched it for a take.
     * The controller calls this once when the take ends or is cancelled. Models that do not hold a
     * native engine open leave the default no-op.
     */
    fun release() = Unit
}

/**
 * One serial consumer owns a stream and closes it before releasing the engine.
 *
 *     Open --[push, including silence]--> Open --[finish]--> Final
 *       |                                                    |
 *       +--[cancel or failure]--> Closed <------[close]------+
 */
interface TranscriptionStream {
    /** Whole preview so far, or null when the previous preview is still current. */
    suspend fun push(pcm: ShortArray, sampleRate: Int): String?

    /** Whole final transcript. Empty text retracts any speculative speech. */
    suspend fun finish(): String
    suspend fun close()
}

data class PcmChunk(val pcm: ShortArray, val sampleRate: Int)

fun interface Recorder {
    suspend fun record(shouldStop: () -> Boolean, onChunk: (PcmChunk) -> Unit, onStarted: () -> Unit)

    /** Stream short, contiguous frames without cutting on pauses or dropping silence. */
    suspend fun recordFrames(shouldStop: () -> Boolean, onFrame: (PcmChunk) -> Unit, onStarted: () -> Unit) =
        record(shouldStop, onFrame, onStarted)

    /** Opens the archive for one recording. The default keeps no audio. */
    fun audio(recordingId: String, sampleRate: Int): AudioSink = AudioSink.Discard
}

interface Corrections {
    suspend fun aliases(): List<DictationAlias>
    suspend fun saveCorrection(correction: DictationCorrection)
}

enum class ReviewTail { Decoding, ArmedInsert, Ready }

sealed interface DictationState {
    val engine: DictationEngineTag get() = DictationEngineTag.Default

    data object Idle : DictationState
    data object Starting : DictationState
    data class Recording(
        val transcript: String = "",
        override val engine: DictationEngineTag = DictationEngineTag.Default,
    ) : DictationState
    data object PermissionDenied : DictationState
    data class Review(
        val draft: DictationDraft,
        val text: String = draft.shown,
        val tail: ReviewTail = ReviewTail.Ready,
        val error: InsertFailure? = null,
        override val engine: DictationEngineTag = DictationEngineTag.Default,
    ) : DictationState
    data class Inserted(
        val recordingId: String,
        val text: String,
        override val engine: DictationEngineTag = DictationEngineTag.Default,
    ) : DictationState
    data class Saving(val correction: DictationCorrection, val failed: Boolean = false) : DictationState
    sealed interface Failure : DictationState {
        data class NoSpeech(
            override val engine: DictationEngineTag = DictationEngineTag.Default,
        ) : Failure
        data class Transcription(
            val message: String?,
            override val engine: DictationEngineTag = DictationEngineTag.Default,
        ) : Failure
    }
}

data class InsertFailure(val message: String?)

interface Dictation {
    val state: StateFlow<DictationState>
    fun start(granted: Boolean)
    /** Stops capture and opens the take for review. Nothing is inserted until [confirm]. */
    fun stop()
    fun edit(text: String)

    /**
     * Accepts the current take. While recording it stops capture and inserts the transcript as
     * soon as the last audio is decoded, in one step and with no review. In review it inserts the
     * draft, or arms the insert when the tail is still decoding. After a failed save it retries the
     * save. It does nothing in any other state.
     */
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

internal enum class DraftEditMode { Synced, Edited }

internal enum class DecodingTail { Decoding, ArmedInsert }

private class TakeHandle(
    val id: String,
    val engine: DictationEngineTag,
    private val transcriber: Transcriber,
) {
    private val released = AtomicBoolean()

    fun preload() = transcriber.preload()
    fun openStream() = transcriber.openStream()

    suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String =
        transcriber.transcribe(pcm, sampleRate)

    /** Releases the latched engine once, whether the take finished or was cancelled. */
    fun release() {
        if (released.compareAndSet(false, true)) transcriber.release()
    }
}

private class RunningTake(
    val handle: TakeHandle,
    val work: Job,
    val stopRecording: CompletableDeferred<Unit>,
    val archive: TakeArchive,
) {
    val heard = StringBuilder()
    var aliases: List<DictationAlias> = emptyList()
}

/**
 * Explicit internal controller phases. Every transition checks the exact phase (by type or
 * object identity for in-flight phases) under `lock` so late callbacks cannot clobber a newer take.
 *
 * ```text
 * Idle / Inserted --[start(!granted)]--> PermissionDenied
 *       |
 *       +--[start(granted)]--> Latching --[transcriber ready]--> Starting(take)
 *                                 |                                  |
 *                                 +--[latch fails]--> Failed(null)   +--[onStarted]--> Recording(take)
 *                                                                                          |
 *                                                    [stop / EOF / leaveForeground] <------+
 *                                                                   |                      |
 *                                                                   | (Decoding)           | [confirm]
 *                                                                   v                      v (ArmedInsert)
 *                                        ReviewDecoding(take, Synced|Edited, Decoding|ArmedInsert)
 *                                                   |                           |
 *                                [tail done, armed] |                           | [tail done]
 *                                                   v                           v
 *                     ReviewReady(engine, draft, text, audio, error?) <--[paste fails / cancelled]
 *                         |                         ^
 *                         +--[confirm]--> Pasting --+
 *                                            |
 *                                    [paste ok]
 *                                            v
 *                                   Inserted(holdJob) --[hold + save ok]--> Idle
 *                                            |
 *                                    [save fails]
 *                                            v
 *                                   SaveFailed(correction) --[confirm]--> RetryingSave(correction)
 *                                            ^                                 |         |
 *                                            +----------[retry fails]----------+         +--> Idle
 *
 * Starting / Recording / ReviewDecoding --[no speech / error]--> Failed(discard?)
 * Any phase --[cancel]--> Idle (discards unpasted takes; Pasting settles Insert/Discard on return)
 * ```
 */
private sealed interface ControllerPhase {
    data object Idle : ControllerPhase
    data object PermissionDenied : ControllerPhase
    class Latching : ControllerPhase
    class Starting(val take: RunningTake) : ControllerPhase
    class Recording(val take: RunningTake) : ControllerPhase
    data class ReviewDecoding(
        val take: RunningTake,
        val editMode: DraftEditMode,
        val draft: DictationDraft,
        val text: String,
        val tail: DecodingTail,
    ) : ControllerPhase
    class ReviewReady(
        val engine: DictationEngineTag,
        val draft: DictationDraft,
        val text: String,
        val audio: AudioCapture?,
        val error: InsertFailure? = null,
    ) : ControllerPhase
    class Pasting(
        val engine: DictationEngineTag,
        val draft: DictationDraft,
        val text: String,
        val audio: AudioCapture?,
    ) : ControllerPhase
    class Inserted(val holdJob: Job) : ControllerPhase
    class SaveFailed(val correction: DictationCorrection) : ControllerPhase
    class RetryingSave(val correction: DictationCorrection) : ControllerPhase
    class Failed(val discard: DictationCorrection?) : ControllerPhase
}

private val ControllerPhase.runningTake: RunningTake?
    get() = when (this) {
        is ControllerPhase.Starting -> take
        is ControllerPhase.Recording -> take
        is ControllerPhase.ReviewDecoding -> take
        else -> null
    }

private sealed interface CancelCleanup {
    data object None : CancelCleanup
    class AbortTake(val take: RunningTake, val draft: DictationDraft?) : CancelCleanup
    class Persist(val correction: DictationCorrection) : CancelCleanup
    class CancelHold(val holdJob: Job) : CancelCleanup
}

private sealed interface ConfirmAction {
    data object None : ConfirmAction
    class StopCapture(val signal: CompletableDeferred<Unit>) : ConfirmAction
    class Paste(val pasting: ControllerPhase.Pasting) : ConfirmAction
    class Retry(val retrying: ControllerPhase.RetryingSave) : ConfirmAction
}

/**
 * Drives one recording at a time: capture, live transcription, docked review, paste confirmation,
 * and the archive record that outlives it. Every take that captured audio is kept, whether it was
 * inserted, edited, or thrown away, so the corpus also contains what the user rejected.
 *
 * ```text
 * Idle / Inserted --[start(granted)]--> Starting --[onStarted]--> Recording(transcript, engine)
 *   |                                     |                         |
 *   +--[start(!granted)]--> PermissionDenied   +--[leaveForeground]--> Idle  +--[stop / EOF / leaveForeground]--> Review(Decoding)
 *                                                                              |                           |        ^
 *                                                                              +--[confirm]----------------|--+     |
 *                                                                                                          |  v     |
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
 * the engine's result and [DictationEngineTag] for the take they started, and the next take uses
 * the new choice.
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

    private val lock = Any()
    private val current = MutableStateFlow<DictationState>(DictationState.Idle)
    override val state: StateFlow<DictationState> = current.asStateFlow()
    private var phase: ControllerPhase = ControllerPhase.Idle

    override fun start(granted: Boolean) {
        var previousHold: Job? = null
        var latching: ControllerPhase.Latching? = null
        synchronized(lock) {
            when (val currentPhase = phase) {
                ControllerPhase.Idle -> Unit
                is ControllerPhase.Inserted -> previousHold = currentPhase.holdJob
                else -> return
            }
            if (!granted) {
                phase = ControllerPhase.PermissionDenied
                current.value = DictationState.PermissionDenied
            } else {
                val next = ControllerPhase.Latching()
                phase = next
                current.value = DictationState.Starting
                latching = next
            }
        }
        previousHold?.cancel()
        val attempt = latching ?: return
        val transcriber = latchTranscriber(attempt) ?: return
        installTake(attempt, transcriber)
    }

    private fun latchTranscriber(attempt: ControllerPhase.Latching): Transcriber? = try {
        transcriberForTake()
    } catch (cancelled: CancellationException) {
        synchronized(lock) {
            if (phase === attempt) {
                phase = ControllerPhase.Idle
                current.value = DictationState.Idle
            }
        }
        throw cancelled
    } catch (error: Exception) {
        synchronized(lock) {
            if (phase === attempt) {
                phase = ControllerPhase.Failed(discard = null)
                current.value = DictationState.Failure.Transcription(error.message)
            }
        }
        null
    }

    private fun installTake(attempt: ControllerPhase.Latching, transcriber: Transcriber) {
        val handle = TakeHandle(UUID.randomUUID().toString(), transcriber.engine, transcriber)
        val stop = CompletableDeferred<Unit>()
        val archive = TakeArchive { rate -> recorder.audio(handle.id, rate) }
        lateinit var take: RunningTake
        val job = scope.launch(start = CoroutineStart.LAZY) { runTake(take) }
        // A cancelled lazy job may never enter runTake. A running job must close its stream first.
        job.invokeOnCompletion { handle.release() }
        take = RunningTake(handle, job, stop, archive)
        val installed = synchronized(lock) {
            if (phase === attempt) {
                phase = ControllerPhase.Starting(take)
                true
            } else {
                false
            }
        }
        if (installed) {
            job.start()
        } else {
            job.cancel()
        }
    }

    override fun stop() {
        val signal = synchronized(lock) {
            val recording = phase as? ControllerPhase.Recording ?: return
            enterReviewDecodingLocked(recording.take)
            recording.take.stopRecording
        }
        signal.complete(Unit)
    }

    override fun edit(text: String) {
        val clean = text.dictationSingleLine()
        synchronized(lock) {
            when (val currentPhase = phase) {
                is ControllerPhase.ReviewDecoding -> {
                    phase = currentPhase.copy(
                        editMode = DraftEditMode.Edited,
                        text = clean,
                        tail = DecodingTail.Decoding,
                    )
                    current.value = reviewState(
                        currentPhase.take.handle.engine,
                        currentPhase.draft,
                        clean,
                        ReviewTail.Decoding,
                    )
                }
                is ControllerPhase.ReviewReady -> {
                    phase = ControllerPhase.ReviewReady(
                        engine = currentPhase.engine,
                        draft = currentPhase.draft,
                        text = clean,
                        audio = currentPhase.audio,
                        error = null,
                    )
                    current.value = reviewState(
                        currentPhase.engine,
                        currentPhase.draft,
                        clean,
                        ReviewTail.Ready,
                    )
                }
                else -> Unit
            }
        }
    }

    override fun confirm() {
        when (val action = synchronized(lock) { confirmActionLocked() }) {
            ConfirmAction.None -> Unit
            is ConfirmAction.StopCapture -> action.signal.complete(Unit)
            is ConfirmAction.Paste -> performPaste(action.pasting)
            is ConfirmAction.Retry -> launchRetrySave(action.retrying)
        }
    }

    private fun confirmActionLocked(): ConfirmAction = when (val currentPhase = phase) {
        is ControllerPhase.Recording -> {
            enterReviewDecodingLocked(currentPhase.take, DecodingTail.ArmedInsert)
            ConfirmAction.StopCapture(currentPhase.take.stopRecording)
        }
        is ControllerPhase.ReviewDecoding -> {
            if (currentPhase.tail == DecodingTail.Decoding) {
                phase = currentPhase.copy(tail = DecodingTail.ArmedInsert)
                current.value = reviewState(
                    currentPhase.take.handle.engine,
                    currentPhase.draft,
                    currentPhase.text,
                    ReviewTail.ArmedInsert,
                )
            }
            ConfirmAction.None
        }
        is ControllerPhase.ReviewReady -> {
            if (currentPhase.text.isBlank()) {
                ConfirmAction.None
            } else {
                val pasting = ControllerPhase.Pasting(
                    currentPhase.engine,
                    currentPhase.draft,
                    currentPhase.text,
                    currentPhase.audio,
                )
                phase = pasting
                ConfirmAction.Paste(pasting)
            }
        }
        is ControllerPhase.SaveFailed -> {
            val retrying = ControllerPhase.RetryingSave(currentPhase.correction)
            phase = retrying
            current.value = DictationState.Saving(currentPhase.correction, failed = false)
            ConfirmAction.Retry(retrying)
        }
        else -> ConfirmAction.None
    }

    override fun leaveForeground() {
        var cleanup: CancelCleanup = CancelCleanup.None
        var stopSignal: CompletableDeferred<Unit>? = null
        synchronized(lock) {
            when (val currentPhase = phase) {
                is ControllerPhase.Latching, is ControllerPhase.Starting -> cleanup = cancelLocked()
                is ControllerPhase.Recording -> {
                    enterReviewDecodingLocked(currentPhase.take)
                    stopSignal = currentPhase.take.stopRecording
                }
                is ControllerPhase.ReviewDecoding -> {
                    if (currentPhase.tail == DecodingTail.ArmedInsert) {
                        phase = currentPhase.copy(tail = DecodingTail.Decoding)
                        current.value = reviewState(
                            currentPhase.take.handle.engine,
                            currentPhase.draft,
                            currentPhase.text,
                            ReviewTail.Decoding,
                        )
                    }
                }
                is ControllerPhase.Inserted -> {
                    cleanup = CancelCleanup.CancelHold(currentPhase.holdJob)
                    phase = ControllerPhase.Idle
                    current.value = DictationState.Idle
                }
                else -> Unit
            }
        }
        executeCancel(cleanup)
        stopSignal?.complete(Unit)
    }

    override fun cancel() {
        val cleanup = synchronized(lock) { cancelLocked() }
        executeCancel(cleanup)
    }

    private fun cancelLocked(): CancelCleanup {
        val previous = phase
        phase = ControllerPhase.Idle
        current.value = DictationState.Idle
        return when (previous) {
            ControllerPhase.Idle,
            ControllerPhase.PermissionDenied,
            is ControllerPhase.Latching,
            is ControllerPhase.Pasting,
            is ControllerPhase.RetryingSave,
            -> CancelCleanup.None
            is ControllerPhase.Starting -> CancelCleanup.AbortTake(previous.take, draft = null)
            is ControllerPhase.Recording -> CancelCleanup.AbortTake(previous.take, draft = null)
            is ControllerPhase.ReviewDecoding -> CancelCleanup.AbortTake(previous.take, draft = previous.draft)
            is ControllerPhase.ReviewReady -> CancelCleanup.Persist(
                DictationCorrection(previous.draft, null, DictationAction.Discard, previous.audio),
            )
            is ControllerPhase.Failed -> previous.discard?.let(CancelCleanup::Persist) ?: CancelCleanup.None
            is ControllerPhase.Inserted -> CancelCleanup.CancelHold(previous.holdJob)
            is ControllerPhase.SaveFailed -> CancelCleanup.Persist(previous.correction)
        }
    }

    private fun executeCancel(cleanup: CancelCleanup) {
        when (cleanup) {
            CancelCleanup.None -> Unit
            is CancelCleanup.CancelHold -> cleanup.holdJob.cancel()
            is CancelCleanup.Persist -> persistInBackground(cleanup.correction)
            is CancelCleanup.AbortTake -> abortTakeInBackground(cleanup.take, cleanup.draft)
        }
    }

    private fun abortTakeInBackground(take: RunningTake, draft: DictationDraft?) {
        take.work.cancel()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                take.work.join()
                val correction = synchronized(lock) { buildDiscardLocked(take, draft) }
                if (correction != null) saveCorrectionSafely(correction)
            }
        }
    }

    private fun persistInBackground(correction: DictationCorrection) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { saveCorrectionSafely(correction) }
        }
    }

    private fun buildDiscardLocked(take: RunningTake, draft: DictationDraft?): DictationCorrection? {
        val heard = take.heard.toString()
        val audio = take.archive.capture
        val finalDraft = when {
            draft != null && draft.heard.isNotBlank() && draft.heard.length >= heard.length -> draft
            heard.isNotBlank() || audio != null -> DictationDraft(
                heard,
                normalizeDictation(heard, take.aliases),
                take.handle.id,
            )
            else -> null
        } ?: return null
        return DictationCorrection(finalDraft, null, DictationAction.Discard, audio)
    }

    private suspend fun runTake(take: RunningTake) {
        try {
            coroutineScope {
                val aliasesJob = async { fetchAndApplyAliases(take) }
                transcribeRecording(take)
                aliasesJob.await()
            }
            finishTake(take)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            synchronized(lock) {
                if (phase.runningTake === take) {
                    val draft = (phase as? ControllerPhase.ReviewDecoding)?.draft
                    phase = ControllerPhase.Failed(buildDiscardLocked(take, draft))
                    current.value = DictationState.Failure.Transcription(error.message, take.handle.engine)
                }
            }
        }
    }

    private suspend fun fetchAndApplyAliases(take: RunningTake) {
        val loaded = try {
            corrections.aliases()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            if (phase.runningTake !== take) return
            take.aliases = loaded
            if (take.heard.isEmpty()) return
            val rawHeard = take.heard.toString()
            val shown = normalizeDictation(rawHeard, loaded)
            updateTranscriptLocked(take, rawHeard, shown, chunkHeard = null)
        }
    }

    private suspend fun transcribeRecording(take: RunningTake) = coroutineScope {
        val chunks = Channel<PcmChunk>(Channel.UNLIMITED)
        val stream = take.handle.openStream()
        try {
            launch { recordIntoChannel(take, chunks, stream != null) }
            for (chunk in chunks) {
                take.archive.write(chunk.pcm, chunk.sampleRate)
                if (stream != null) {
                    stream.push(chunk.pcm, chunk.sampleRate)?.let { replaceTranscript(take, it) }
                } else if (chunk.pcm.any { it != 0.toShort() }) {
                    val heard = take.handle.transcribe(chunk.pcm, chunk.sampleRate).trim()
                    if (heard.isNotBlank()) appendChunk(take, heard)
                }
            }
            currentCoroutineContext().ensureActive()
            if (stream != null) replaceTranscript(take, stream.finish())
        } finally {
            try {
                if (stream != null) withContext(NonCancellable) { stream.close() }
            } finally {
                take.archive.close()
                take.handle.release()
            }
        }
    }

    private suspend fun recordIntoChannel(take: RunningTake, chunks: Channel<PcmChunk>, streaming: Boolean) {
        try {
            val stop = { take.stopRecording.isCompleted }
            val emit = { chunk: PcmChunk -> chunks.trySend(chunk).getOrThrow() }
            val started = { onRecorderStarted(take) }
            if (streaming) recorder.recordFrames(stop, emit, started) else recorder.record(stop, emit, started)
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                val recording = phase as? ControllerPhase.Recording
                if (recording != null && recording.take === take) {
                    enterReviewDecodingLocked(take)
                }
            }
        } finally {
            take.stopRecording.complete(Unit)
            chunks.close()
        }
    }

    private fun onRecorderStarted(take: RunningTake) {
        val started = synchronized(lock) {
            val starting = phase as? ControllerPhase.Starting
            if (starting != null && starting.take === take) {
                phase = ControllerPhase.Recording(take)
                current.value = DictationState.Recording(engine = take.handle.engine)
                true
            } else {
                false
            }
        }
        if (started) take.handle.preload()
    }

    private fun appendChunk(take: RunningTake, chunkHeard: String) {
        synchronized(lock) {
            if (phase.runningTake !== take) return
            if (take.heard.isNotEmpty()) take.heard.append(' ')
            take.heard.append(chunkHeard)
            val rawHeard = take.heard.toString()
            val shown = normalizeDictation(rawHeard, take.aliases)
            updateTranscriptLocked(take, rawHeard, shown, chunkHeard)
        }
    }

    private fun replaceTranscript(take: RunningTake, snapshot: String) {
        val heard = snapshot.trim()
        synchronized(lock) {
            if (phase.runningTake !== take) return
            take.heard.clear().append(heard)
            updateTranscriptLocked(take, heard, normalizeDictation(heard, take.aliases), chunkHeard = null)
        }
    }

    private fun updateTranscriptLocked(
        take: RunningTake,
        rawHeard: String,
        shown: String,
        chunkHeard: String?,
    ) {
        when (val currentPhase = phase) {
            is ControllerPhase.Recording -> {
                current.value = DictationState.Recording(shown, take.handle.engine)
            }
            is ControllerPhase.ReviewDecoding -> {
                val draft = DictationDraft(rawHeard, shown, take.handle.id)
                val nextText = when {
                    currentPhase.editMode == DraftEditMode.Synced -> shown
                    chunkHeard == null -> currentPhase.text
                    else -> appendEditedPiece(currentPhase.text, normalizeDictation(chunkHeard, take.aliases))
                }
                phase = currentPhase.copy(draft = draft, text = nextText)
                current.value = reviewState(take.handle.engine, draft, nextText, currentPhase.tail.toReviewTail())
            }
            else -> Unit
        }
    }

    private fun finishTake(take: RunningTake) {
        val pasting = synchronized(lock) {
            val currentPhase = phase
            if (currentPhase.runningTake !== take) return
            val rawHeard = take.heard.toString()
            val shown = normalizeDictation(rawHeard, take.aliases)
            val review = currentPhase as? ControllerPhase.ReviewDecoding
            val finalText = if (review != null && review.editMode == DraftEditMode.Edited) review.text else shown
            val audio = take.archive.capture
            if (rawHeard.isBlank() && finalText.isBlank()) {
                phase = ControllerPhase.Failed(buildDiscardLocked(take, review?.draft))
                current.value = DictationState.Failure.NoSpeech(take.handle.engine)
                return
            }
            val finalDraft = DictationDraft(rawHeard, shown, take.handle.id)
            if (review != null && review.tail == DecodingTail.ArmedInsert && finalText.isNotBlank()) {
                val next = ControllerPhase.Pasting(take.handle.engine, finalDraft, finalText, audio)
                phase = next
                next
            } else {
                phase = ControllerPhase.ReviewReady(take.handle.engine, finalDraft, finalText, audio)
                current.value = reviewState(take.handle.engine, finalDraft, finalText, ReviewTail.Ready)
                null
            }
        }
        pasting?.let(::performPaste)
    }

    private fun enterReviewDecodingLocked(take: RunningTake, tail: DecodingTail = DecodingTail.Decoding) {
        val rawHeard = take.heard.toString()
        val shown = normalizeDictation(rawHeard, take.aliases)
        val draft = DictationDraft(rawHeard, shown, take.handle.id)
        phase = ControllerPhase.ReviewDecoding(
            take = take,
            editMode = DraftEditMode.Synced,
            draft = draft,
            text = shown,
            tail = tail,
        )
        current.value = reviewState(take.handle.engine, draft, shown, tail.toReviewTail())
    }

    private fun performPaste(pasting: ControllerPhase.Pasting) {
        try {
            paste(pasting.text)
        } catch (cancelled: CancellationException) {
            rollbackPasteOnCancel(pasting)
            throw cancelled
        } catch (error: Exception) {
            handlePasteFailure(pasting, error)
            return
        }
        completePaste(pasting)
    }

    private fun rollbackPasteOnCancel(pasting: ControllerPhase.Pasting) {
        synchronized(lock) {
            if (phase === pasting) {
                phase = ControllerPhase.ReviewReady(pasting.engine, pasting.draft, pasting.text, pasting.audio)
                current.value = reviewState(pasting.engine, pasting.draft, pasting.text, ReviewTail.Ready)
            }
        }
    }

    private fun handlePasteFailure(pasting: ControllerPhase.Pasting, error: Exception) {
        val cancelledDuringPaste = synchronized(lock) {
            if (phase === pasting) {
                val failure = InsertFailure(error.message)
                phase = ControllerPhase.ReviewReady(pasting.engine, pasting.draft, pasting.text, pasting.audio, failure)
                current.value = reviewState(pasting.engine, pasting.draft, pasting.text, ReviewTail.Ready, failure)
                false
            } else {
                true
            }
        }
        if (cancelledDuringPaste) {
            persistInBackground(DictationCorrection(pasting.draft, null, DictationAction.Discard, pasting.audio))
        }
    }

    private fun completePaste(pasting: ControllerPhase.Pasting) {
        val correction = DictationCorrection(pasting.draft, pasting.text, DictationAction.Insert, pasting.audio)
        val saveOutcome = CompletableDeferred<Boolean>()
        lateinit var insertedPhase: ControllerPhase.Inserted
        val holdJob = scope.launch(start = CoroutineStart.LAZY) {
            holdInserted()
            val ok = saveOutcome.await()
            finishInsertedHold(insertedPhase, correction, ok)
        }
        insertedPhase = ControllerPhase.Inserted(holdJob)
        val installed = synchronized(lock) {
            if (phase === pasting) {
                phase = insertedPhase
                current.value = DictationState.Inserted(pasting.draft.id, pasting.text, pasting.engine)
                true
            } else {
                false
            }
        }
        launchInsertedSave(insertedPhase, correction, holdJob, saveOutcome)
        if (installed) holdJob.start() else holdJob.cancel()
    }

    private fun launchInsertedSave(
        insertedPhase: ControllerPhase.Inserted,
        correction: DictationCorrection,
        holdJob: Job,
        saveOutcome: CompletableDeferred<Boolean>,
    ) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val ok = withContext(NonCancellable) { saveCorrectionSafely(correction) }
            saveOutcome.complete(ok)
            if (!ok) {
                val holdToCancel = synchronized(lock) {
                    if (phase === insertedPhase) {
                        phase = ControllerPhase.SaveFailed(correction)
                        current.value = DictationState.Saving(correction, failed = true)
                        holdJob
                    } else {
                        null
                    }
                }
                holdToCancel?.cancel()
            }
        }
    }

    private fun finishInsertedHold(
        insertedPhase: ControllerPhase.Inserted,
        correction: DictationCorrection,
        ok: Boolean,
    ) {
        synchronized(lock) {
            if (phase !== insertedPhase) return
            if (ok) {
                phase = ControllerPhase.Idle
                current.value = DictationState.Idle
            } else {
                phase = ControllerPhase.SaveFailed(correction)
                current.value = DictationState.Saving(correction, failed = true)
            }
        }
    }

    private fun launchRetrySave(retrying: ControllerPhase.RetryingSave) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val ok = withContext(NonCancellable) { saveCorrectionSafely(retrying.correction) }
            synchronized(lock) {
                if (phase !== retrying) return@synchronized
                if (ok) {
                    phase = ControllerPhase.Idle
                    current.value = DictationState.Idle
                } else {
                    phase = ControllerPhase.SaveFailed(retrying.correction)
                    current.value = DictationState.Saving(retrying.correction, failed = true)
                }
            }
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

private fun DecodingTail.toReviewTail(): ReviewTail = when (this) {
    DecodingTail.Decoding -> ReviewTail.Decoding
    DecodingTail.ArmedInsert -> ReviewTail.ArmedInsert
}

private fun reviewState(
    engine: DictationEngineTag,
    draft: DictationDraft,
    text: String,
    tail: ReviewTail,
    error: InsertFailure? = null,
): DictationState.Review = DictationState.Review(draft, text, tail, error, engine)

private fun appendEditedPiece(existing: String, piece: String): String = when {
    piece.isBlank() -> existing
    existing.isBlank() -> piece
    existing.last().isWhitespace() -> existing + piece
    else -> "$existing $piece"
}
