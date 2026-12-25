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
    private suspend fun DictationController.awaitReadyReview(): DictationState.Review =
        state.filterIsInstance<DictationState.Review>().first { it.tail == ReviewTail.Ready }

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
        val decoding = dictation.state.value as DictationState.Review
        assertEquals(ReviewTail.Decoding, decoding.tail)
        finishRecording.complete(Unit)

        val review = dictation.awaitReadyReview()
        assertEquals("kubectl get pods", review.text)
        assertEquals("Cube control get pods", review.draft.heard)
    }

    @Test(timeout = 5_000)
    fun stopOpensReviewImmediatelyWithAlreadyDecodedChunks() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val releaseSecondChunk = CompletableDeferred<Unit>()
        var chunkIndex = 0
        val recorder = Recorder { shouldStop, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            finishRecording.await()
            assertTrue(shouldStop())
            emit(PcmChunk(shortArrayOf(2), 16_000))
        }
        val transcriber = Transcriber { _, _ ->
            if (chunkIndex++ == 0) {
                "cube control"
            } else {
                releaseSecondChunk.await()
                "get pods"
            }
        }
        val dictation = DictationController(
            transcriber,
            recorder,
            TestCorrections(listOf(DictationAlias("cube control", "kubectl"))),
            this,
        ) {}

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "kubectl" }
        dictation.stop()

        val immediate = dictation.state.value as DictationState.Review
        assertEquals(ReviewTail.Decoding, immediate.tail)
        assertEquals("kubectl", immediate.text)
        assertEquals("cube control", immediate.draft.heard)

        finishRecording.complete(Unit)
        releaseSecondChunk.complete(Unit)

        val ready = dictation.awaitReadyReview()
        assertEquals("kubectl get pods", ready.text)
        assertEquals("cube control get pods", ready.draft.heard)
        dictation.cancel()
    }

    @Test(timeout = 5_000)
    fun confirmWhileDecodingArmsInsertAndPastesWhenTailFinishes() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val releaseHold = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        val corrections = TestCorrections()
        var chunkIndex = 0
        val recorder = Recorder { _, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            finishRecording.await()
            emit(PcmChunk(shortArrayOf(2), 16_000))
        }
        val transcriber = Transcriber { _, _ ->
            if (chunkIndex++ == 0) "git" else "status"
        }
        val dictation = DictationController(
            transcriber,
            recorder,
            corrections,
            this,
            holdInserted = { releaseHold.await() },
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "git" }
        dictation.stop()
        dictation.confirm()

        val armed = dictation.state.value as DictationState.Review
        assertEquals(ReviewTail.ArmedInsert, armed.tail)
        assertTrue(inserted.isEmpty())

        finishRecording.complete(Unit)
        val done = dictation.state.filterIsInstance<DictationState.Inserted>().first()
        assertEquals("git status", done.text)
        assertEquals(listOf("git status"), inserted)

        releaseHold.complete(Unit)
        dictation.state.first { it == DictationState.Idle }
        assertEquals(DictationAction.Insert, corrections.next().action)
    }

    @Test(timeout = 5_000)
    fun shortUtteranceAllowsArmingInsertWhileEmptyAndPastesWhenChunkArrives() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val releaseHold = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        val recorder = Recorder { _, emit, started ->
            started()
            finishRecording.await()
            emit(PcmChunk(shortArrayOf(1), 16_000))
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "git status" },
            recorder,
            TestCorrections(),
            this,
            holdInserted = { releaseHold.await() },
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first()
        dictation.stop()
        val decoding = dictation.state.value as DictationState.Review
        assertEquals("", decoding.text)
        assertEquals(ReviewTail.Decoding, decoding.tail)

        dictation.confirm()
        assertEquals(ReviewTail.ArmedInsert, (dictation.state.value as DictationState.Review).tail)

        finishRecording.complete(Unit)
        val done = dictation.state.filterIsInstance<DictationState.Inserted>().first()
        assertEquals("git status", done.text)
        assertEquals(listOf("git status"), inserted)

        releaseHold.complete(Unit)
        assertEquals(DictationState.Idle, dictation.state.first { it == DictationState.Idle })
    }

    @Test(timeout = 5_000)
    fun editingWhileDecodingPreservesEditsAndDisarmsArmedInsert() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        var chunkIndex = 0
        val recorder = Recorder { _, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            finishRecording.await()
            emit(PcmChunk(shortArrayOf(2), 16_000))
        }
        val transcriber = Transcriber { _, _ ->
            if (chunkIndex++ == 0) "git" else "cube control"
        }
        val dictation = DictationController(
            transcriber,
            recorder,
            TestCorrections(listOf(DictationAlias("cube control", "kubectl"))),
            this,
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "git" }
        dictation.stop()
        dictation.confirm()
        assertEquals(ReviewTail.ArmedInsert, (dictation.state.value as DictationState.Review).tail)

        dictation.edit("sudo git")
        val disarmed = dictation.state.value as DictationState.Review
        assertEquals(ReviewTail.Decoding, disarmed.tail)
        assertEquals("sudo git", disarmed.text)

        finishRecording.complete(Unit)
        val ready = dictation.awaitReadyReview()
        assertEquals("sudo git kubectl", ready.text)
        assertTrue(inserted.isEmpty())
        dictation.cancel()
    }

    @Test(timeout = 5_000)
    fun armedInsertFailureOnPasteRollsBackToReviewWithErrorAndAllowsRetry() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        var allowPaste = false
        val inserted = mutableListOf<String>()
        val recorder = Recorder { _, emit, started ->
            started()
            finishRecording.await()
            emit(PcmChunk(shortArrayOf(1), 16_000))
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "ls -la" },
            recorder,
            TestCorrections(),
            this,
        ) {
            check(allowPaste) { "Terminal unavailable." }
            inserted += it
        }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first()
        dictation.stop()
        dictation.confirm()
        finishRecording.complete(Unit)

        val failed = dictation.state.filterIsInstance<DictationState.Review>().first { it.error != null }
        assertEquals(ReviewTail.Ready, failed.tail)
        assertEquals("ls -la", failed.text)
        assertEquals("Terminal unavailable.", failed.error?.message)

        allowPaste = true
        dictation.confirm()
        dictation.state.first { it == DictationState.Idle }
        assertEquals(listOf("ls -la"), inserted)
    }

    @Test(timeout = 5_000)
    fun armedInsertNoSpeechTransitionsToFailure() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        val recorder = Recorder { _, emit, started ->
            started()
            finishRecording.await()
            emit(PcmChunk(shortArrayOf(1), 16_000))
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "   " },
            recorder,
            TestCorrections(),
            this,
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first()
        dictation.stop()
        dictation.confirm()
        finishRecording.complete(Unit)

        val failure = dictation.state.filterIsInstance<DictationState.Failure>().first()
        assertEquals(DictationState.Failure.NoSpeech, failure)
        assertTrue(inserted.isEmpty())
    }

    @Test(timeout = 5_000)
    fun userClearingTextDisarmsInsteadOfNoSpeechOrEmptyPaste() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        val recorder = Recorder { _, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            finishRecording.await()
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "ls" },
            recorder,
            TestCorrections(),
            this,
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "ls" }
        dictation.stop()
        dictation.edit("")
        dictation.confirm()
        assertEquals(ReviewTail.ArmedInsert, (dictation.state.value as DictationState.Review).tail)

        finishRecording.complete(Unit)
        val ready = dictation.awaitReadyReview()
        assertEquals("", ready.text)
        assertEquals("ls", ready.draft.heard)
        assertTrue(inserted.isEmpty())
        dictation.cancel()
    }

    @Test(timeout = 5_000)
    fun saveFailureDuringInsertedTransitionsImmediatelyToSavingFailed() = runBlocking {
        val neverCompleteHold = CompletableDeferred<Unit>()
        val allowSaveToFail = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        val corrections = object : Corrections {
            var shouldFail = true
            val saved = mutableListOf<DictationCorrection>()

            override suspend fun aliases(): List<DictationAlias> = emptyList()

            override suspend fun saveCorrection(correction: DictationCorrection) {
                allowSaveToFail.await()
                check(!shouldFail) { "Database unavailable." }
                saved += correction
            }
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "ls" },
            oneChunk,
            corrections,
            this,
            holdInserted = { neverCompleteHold.await() },
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.awaitReadyReview()
        dictation.confirm()
        dictation.state.filterIsInstance<DictationState.Inserted>().first()

        allowSaveToFail.complete(Unit)
        val failed = dictation.state.filterIsInstance<DictationState.Saving>().first { it.failed }
        assertEquals("ls", failed.correction.inserted)

        corrections.shouldFail = false
        dictation.confirm()
        dictation.state.first { it == DictationState.Idle }
        assertEquals(listOf("ls"), inserted)
        assertEquals(1, corrections.saved.size)
    }

    @Test(timeout = 5_000)
    fun cancelOrStartDuringInsertedDoesNotWriteDuplicateDiscard() = runBlocking {
        val holdGate1 = CompletableDeferred<Unit>()
        val holdGate2 = CompletableDeferred<Unit>()
        val saveGate = CompletableDeferred<Unit>()
        var holdIndex = 0
        val corrections = object : Corrections {
            val saved = mutableListOf<DictationCorrection>()
            val allSaved = CompletableDeferred<Unit>()

            override suspend fun aliases(): List<DictationAlias> = emptyList()

            override suspend fun saveCorrection(correction: DictationCorrection) {
                if (saved.isEmpty()) saveGate.await()
                saved += correction
                if (saved.size == 3) allSaved.complete(Unit)
            }
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "ls" },
            oneChunk,
            corrections,
            this,
            holdInserted = {
                if (holdIndex++ == 0) holdGate1.await() else holdGate2.await()
            },
        ) {}

        // Interrupt first Inserted with cancel() before save finishes.
        dictation.start(granted = true)
        dictation.awaitReadyReview()
        dictation.confirm()
        dictation.state.filterIsInstance<DictationState.Inserted>().first()
        dictation.cancel()
        assertEquals(DictationState.Idle, dictation.state.value)
        saveGate.complete(Unit)

        // Start a second take, confirm, and interrupt its Inserted with a third start().
        dictation.start(granted = true)
        dictation.awaitReadyReview()
        dictation.confirm()
        dictation.state.filterIsInstance<DictationState.Inserted>().first()
        dictation.start(granted = true)
        dictation.awaitReadyReview()
        dictation.cancel()

        corrections.allSaved.await()
        assertEquals(
            listOf(DictationAction.Insert, DictationAction.Insert, DictationAction.Discard),
            corrections.saved.map { it.action },
        )
        assertEquals(3, corrections.saved.map { it.draft.id }.distinct().size)
    }

    @Test(timeout = 5_000)
    fun leaveForegroundDisarmsArmedInsertAndDismissesInserted() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val holdGate = CompletableDeferred<Unit>()
        val recorder = Recorder { _, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            finishRecording.await()
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "pwd" },
            recorder,
            TestCorrections(),
            this,
            holdInserted = { holdGate.await() },
        ) {}

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "pwd" }
        dictation.stop()
        dictation.confirm()
        assertEquals(ReviewTail.ArmedInsert, (dictation.state.value as DictationState.Review).tail)

        dictation.leaveForeground()
        assertEquals(ReviewTail.Decoding, (dictation.state.value as DictationState.Review).tail)

        finishRecording.complete(Unit)
        dictation.awaitReadyReview()
        dictation.confirm()
        dictation.state.filterIsInstance<DictationState.Inserted>().first()

        dictation.leaveForeground()
        assertEquals(DictationState.Idle, dictation.state.value)
    }

    @Test(timeout = 5_000)
    fun doubleConfirmNeverPastesTwice() = runBlocking {
        val holdGate = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        lateinit var dictation: DictationController
        dictation = DictationController(
            Transcriber { _, _ -> "echo hi" },
            oneChunk,
            TestCorrections(),
            this,
            holdInserted = { holdGate.await() },
        ) { text ->
            inserted += text
            dictation.confirm()
        }

        dictation.start(granted = true)
        dictation.awaitReadyReview()
        dictation.confirm()
        dictation.confirm()
        dictation.state.filterIsInstance<DictationState.Inserted>().first()
        holdGate.complete(Unit)
        dictation.state.first { it == DictationState.Idle }
        assertEquals(listOf("echo hi"), inserted)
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
        assertEquals("ls", dictation.awaitReadyReview().text)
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
        val decoding = dictation.state.value as DictationState.Review
        assertEquals(ReviewTail.Decoding, decoding.tail)
        finish.complete(Unit)
        assertEquals("tail", dictation.awaitReadyReview().text)
        dictation.cancel()
    }

    @Test(timeout = 5_000)
    fun leavingForegroundKeepsTheDraftButCancelsStartup() = runBlocking {
        val dictation = DictationController(Transcriber { _, _ -> "ls" }, oneChunk, TestCorrections(), this) {}
        dictation.start(true)
        dictation.leaveForeground()
        assertEquals(DictationState.Idle, dictation.state.value)
        dictation.start(true)
        dictation.awaitReadyReview()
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
        dictation.awaitReadyReview()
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
        dictation.awaitReadyReview()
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
        dictation.awaitReadyReview()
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
        dictation.awaitReadyReview()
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
        dictation.awaitReadyReview()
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
        dictation.awaitReadyReview()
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

        val first = dictation.awaitReadyReview()
        assertEquals("phonon text", first.draft.heard)

        // The next take picks up the engine that is selected now.
        dictation.cancel()
        dictation.start(granted = true)
        val second = dictation.awaitReadyReview()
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
        dictation.awaitReadyReview()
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
