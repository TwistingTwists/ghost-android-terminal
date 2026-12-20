package dev.local.ghostterm.core.dictation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun failedModelLoadCanBeDismissedAndRetried() = runBlocking {
        var current = Transcriber { _, _ -> error("Could not load Phonon 2.5.") }
        val dictation = DictationController({ current }, oneChunk, TestCorrections(), this) {}

        dictation.start(granted = true)
        val failure = dictation.state.filterIsInstance<DictationState.Failure.Transcription>().first()
        assertEquals("Could not load Phonon 2.5.", failure.message)
        dictation.cancel()
        assertEquals(DictationState.Idle, dictation.state.value)

        current = Transcriber { _, _ -> "ls" }
        dictation.start(granted = true)
        assertEquals("ls", dictation.state.filterIsInstance<DictationState.Review>().first().text)
    }

    @Test(timeout = 5_000)
    fun backgroundingStopsCaptureAndRetainsTheLastChunkForReview() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val recorder = Recorder { stopped, emit, started ->
            started()
            finish.await()
            assertTrue(stopped())
            emit(PcmChunk(shortArrayOf(1), 16_000))
        }
        val dictation = DictationController(Transcriber { _, _ -> "tail" }, recorder, TestCorrections(), this) {
            error("Do not paste without approval")
        }
        dictation.start(true)
        dictation.state.filterIsInstance<DictationState.Recording>().first()
        dictation.leaveForeground()
        dictation.leaveForeground()
        assertEquals(DictationState.Transcribing, dictation.state.value)
        finish.complete(Unit)
        assertEquals("tail", dictation.state.filterIsInstance<DictationState.Review>().first().text)
        dictation.cancel()
    }

    @Test(timeout = 5_000)
    fun leavingForegroundKeepsTheDraftButCancelsStartup() = runBlocking {
        val dictation = DictationController(Transcriber { _, _ -> "ls" }, oneChunk, TestCorrections(), this) {}
        dictation.start(true)
        dictation.leaveForeground()
        assertEquals(DictationState.Idle, dictation.state.value)
        dictation.start(true)
        dictation.state.filterIsInstance<DictationState.Review>().first()
        dictation.edit("ls -la")
        dictation.leaveForeground()
        assertEquals("ls -la", (dictation.state.value as DictationState.Review).text)
        dictation.cancel()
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

    @Test(timeout = 5_000)
    fun aFailedWriteDoesNotRestartTheArchiveMidTake() = runBlocking {
        val corrections = TestCorrections()
        val archive = FailingWriteArchive()
        val inserted = mutableListOf<String>()
        val dictation = DictationController(
            Transcriber { _, _ -> "ls" },
            TestRecorder(
                archive,
                PcmChunk(shortArrayOf(1), 16_000),
                PcmChunk(shortArrayOf(2), 16_000),
                PcmChunk(shortArrayOf(3), 16_000),
            ),
            corrections,
            this,
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Review>().first()
        dictation.confirm()

        val record = corrections.next()
        assertEquals("ls ls ls", record.draft.heard)
        assertEquals(listOf("ls ls ls"), inserted)
        assertEquals("ls ls ls", record.inserted)
        assertEquals(1, archive.opens)
        assertEquals(2, archive.writes)
        assertNull(record.audio)
    }

    @Test(timeout = 5_000)
    fun aFailedOpenDoesNotArchiveOnlyTheLaterChunks() = runBlocking {
        val corrections = TestCorrections()
        val archive = FailingOpenArchive()
        val dictation = DictationController(
            Transcriber { _, _ -> "ls" },
            TestRecorder(archive, PcmChunk(shortArrayOf(1), 16_000), PcmChunk(shortArrayOf(2), 16_000)),
            corrections,
            this,
        ) {}

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Review>().first()
        dictation.cancel()

        val record = corrections.next()
        assertEquals("ls ls", record.draft.heard)
        assertEquals(1, archive.opens)
        assertNull(record.audio)
    }

    @Test(timeout = 5_000)
    fun aTakeKeepsTheEngineItStartedWith() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        var current = Transcriber { _, _ -> "phonon text" }
        val recorder = Recorder { _, emit, started ->
            started()
            finishRecording.await()
            emit(PcmChunk(shortArrayOf(1), 16_000))
        }
        val dictation = DictationController({ current }, recorder, TestCorrections(), this) {}

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first()
        // Switching engines while the microphone is open must not change this take.
        current = Transcriber { _, _ -> "whistle text" }
        dictation.stop()
        finishRecording.complete(Unit)

        val first = dictation.state.filterIsInstance<DictationState.Review>().first()
        assertEquals("phonon text", first.draft.heard)

        // The next take picks up the engine that is selected now.
        dictation.cancel()
        dictation.start(granted = true)
        val second = dictation.state.filterIsInstance<DictationState.Review>().first()
        assertEquals("whistle text", second.draft.heard)
    }

    @Test(timeout = 5_000)
    fun releasesTheLatchedEngineOnceWhenTheTakeEnds() = runBlocking {
        var releases = 0
        val transcriber = object : Transcriber {
            override suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String = "ls"
            override fun release() {
                releases++
            }
        }
        val dictation = DictationController(transcriber, oneChunk, TestCorrections(), this) {}

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Review>().first()
        assertEquals(1, releases)

        dictation.cancel()
        assertEquals(1, releases)
    }

    private class FailingWriteArchive : AudioArchive {
        var opens = 0
        var writes = 0

        override fun open(recordingId: String, sampleRate: Int): AudioSink {
            opens++
            return object : AudioSink {
                override fun write(pcm: ShortArray) {
                    writes++
                    if (writes == 2) throw IOException("The archive is full.")
                }

                override fun close(): AudioCapture =
                    AudioCapture("$recordingId.pcm", sampleRate, writes * 1_000L / sampleRate)
            }
        }
    }

    private class FailingOpenArchive : AudioArchive {
        var opens = 0

        override fun open(recordingId: String, sampleRate: Int): AudioSink {
            opens++
            if (opens == 1) throw IOException("The archive could not be opened.")
            return object : AudioSink {
                override fun write(pcm: ShortArray) = Unit

                override fun close(): AudioCapture = AudioCapture("$recordingId.pcm", sampleRate, 1)
            }
        }
    }

    private val oneChunk = Recorder { _, emit, started ->
        started()
        emit(PcmChunk(shortArrayOf(1), 16_000))
    }

    private class TestRecorder(private val archive: AudioArchive?, private vararg val chunks: PcmChunk) : Recorder {
        override suspend fun record(shouldStop: () -> Boolean, onChunk: (PcmChunk) -> Unit, onStarted: () -> Unit) {
            onStarted()
            for (chunk in chunks) onChunk(chunk)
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
