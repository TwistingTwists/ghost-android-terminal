package dev.local.ghostterm.core.dictation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationControllerTest {
    @Test(timeout = 5_000)
    fun includesTheFinalChunkAfterStop() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val recorder = Recorder { shouldStop, emit, started ->
            started()
            finishRecording.await()
            assertTrue(shouldStop())
            emit(PcmChunk(shortArrayOf(1), 16_000))
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "Cube control get pods" },
            recorder,
            TestCorrections(listOf(DictationAlias("cube control", "kubectl"))),
            this,
        ) {}

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first()
        dictation.stop()
        assertEquals(DictationState.Transcribing, dictation.state.value)
        finishRecording.complete(Unit)

        val review = dictation.state.filterIsInstance<DictationState.Review>().first()
        assertEquals("kubectl get pods", review.text)
        assertEquals("Cube control get pods", review.draft.heard)
    }

    @Test(timeout = 5_000)
    fun blankSpeechShowsAFailure() = runBlocking {
        val dictation = DictationController(Transcriber { _, _ -> " \n " }, oneChunk, TestCorrections(), this) {}
        dictation.start(granted = true)

        val failed = dictation.state.filterIsInstance<DictationState.Failure>().first()
        assertEquals(DictationState.Failure.NoSpeech, failed)
    }

    @Test(timeout = 5_000)
    fun failedInsertKeepsTheEditedDraftAndCanRetry() = runBlocking {
        val corrections = TestCorrections()
        val inserted = mutableListOf<String>()
        var terminalOpen = false
        val dictation = DictationController(Transcriber { _, _ -> "ls" }, oneChunk, corrections, this) {
            check(terminalOpen) { "Terminal unavailable." }
            inserted += it
        }
        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Review>().first()
        dictation.edit("ls -l")
        dictation.confirm()

        val review = dictation.state.value as DictationState.Review
        assertEquals("ls -l", review.text)
        assertEquals("Terminal unavailable.", review.error?.message)
        assertTrue(corrections.saved.isEmpty())

        terminalOpen = true
        dictation.confirm()
        dictation.state.first { it == DictationState.Idle }
        assertEquals(listOf("ls -l"), inserted)
        assertEquals("ls -l", corrections.saved.single().inserted)
    }

    @Test(timeout = 5_000)
    fun retryingCorrectionSaveDoesNotPasteTheCommandTwice() = runBlocking {
        val corrections = TestCorrections().apply { failSave = true }
        val inserted = mutableListOf<String>()
        val dictation = DictationController(Transcriber { _, _ -> "ls" }, oneChunk, corrections, this) {
            inserted += it
        }
        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Review>().first()
        dictation.edit("ls -l")
        dictation.confirm()
        dictation.state.filterIsInstance<DictationState.Saving>().first { it.failed }

        corrections.failSave = false
        dictation.confirm()
        dictation.state.first { it == DictationState.Idle }
        assertEquals(listOf("ls -l"), inserted)
        assertEquals("ls -l", corrections.saved.single().inserted)
    }

    @Test(timeout = 5_000)
    fun recordsEveryUneditedInsert() = runBlocking {
        val corrections = TestCorrections()
        val inserted = mutableListOf<String>()
        val dictation = DictationController(Transcriber { _, _ -> "ls -l" }, oneChunk, corrections, this) {
            inserted += it
        }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Review>().first()
        dictation.confirm()
        dictation.state.first { it == DictationState.Idle }

        assertEquals(listOf("ls -l"), inserted)
        assertEquals(DictationAction.Insert, corrections.saved.single().action)
        assertEquals("ls -l", corrections.saved.single().inserted)
    }

    @Test(timeout = 5_000)
    fun keepsTheAudioAndTheHeardTextOfADiscardedTake() = runBlocking {
        val corrections = TestCorrections()
        val archive = TestArchive()
        val dictation = DictationController(
            Transcriber { _, _ -> "ls" },
            TestRecorder(archive, PcmChunk(shortArrayOf(1, 2, 3), 16_000)),
            corrections,
            this,
        ) {}

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Review>().first()
        dictation.cancel()

        val record = corrections.next()
        assertEquals(DictationAction.Discard, record.action)
        assertEquals("ls", record.draft.heard)
        assertEquals(3, archive.samples)
        assertEquals("ls", record.draft.shown)
        assertEquals(16_000, record.audio?.sampleRate)
    }

    private val oneChunk = Recorder { _, emit, started ->
        started()
        emit(PcmChunk(shortArrayOf(1), 16_000))
    }

    private class TestRecorder(private val archive: AudioArchive?, private val chunk: PcmChunk) : Recorder {
        override suspend fun record(shouldStop: () -> Boolean, onChunk: (PcmChunk) -> Unit, onStarted: () -> Unit) {
            onStarted()
            onChunk(chunk)
        }

        override fun audio(recordingId: String, sampleRate: Int): AudioSink =
            archive?.open(recordingId, sampleRate) ?: AudioSink.Discard
    }

    private class TestArchive : AudioArchive {
        var samples = 0
        var capture: AudioCapture? = null

        override fun open(recordingId: String, sampleRate: Int): AudioSink = object : AudioSink {
            override fun write(pcm: ShortArray) {
                samples += pcm.size
            }

            override fun close(): AudioCapture {
                val kept = AudioCapture("$recordingId.pcm", sampleRate, samples * 1_000L / sampleRate)
                capture = kept
                return kept
            }
        }
    }

    private class TestCorrections(private val aliases: List<DictationAlias> = emptyList()) : Corrections {
        var failSave = false
        val saved = mutableListOf<DictationCorrection>()
        private val pending = Channel<DictationCorrection>(Channel.UNLIMITED)

        suspend fun next(): DictationCorrection = withTimeout(2_000) { pending.receive() }

        override suspend fun aliases() = aliases

        override suspend fun saveCorrection(correction: DictationCorrection) {
            check(!failSave) { "Database unavailable." }
            saved += correction
            pending.trySend(correction)
        }
    }
}
