package dev.local.ghostterm.core.dictation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `confirm()` while recording: the mic key's second tap stops capture and inserts the take with no
 * review step, and every way out of that armed tail keeps the paste-once and keep-the-take rules.
 */
class DictationDirectInsertTest {
    private suspend fun DictationController.awaitReadyReview(): DictationState.Review =
        state.filterIsInstance<DictationState.Review>().first { it.tail == ReviewTail.Ready }

    @Test(timeout = 5_000)
    fun confirmWhileRecordingStopsCaptureAndInsertsWithoutReview() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val releaseHold = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        val corrections = TestCorrections(listOf(DictationAlias("cube control", "kubectl")))
        var chunkIndex = 0
        val recorder = Recorder { shouldStop, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            finishRecording.await()
            assertTrue(shouldStop())
            emit(PcmChunk(shortArrayOf(2), 16_000))
        }
        val dictation = DictationController(
            Transcriber { _, _ -> if (chunkIndex++ == 0) "cube control" else "get pods" },
            recorder,
            corrections,
            this,
            holdInserted = { releaseHold.await() },
        ) { inserted += it }
        // An unconfined collector runs inside every state write, so no intermediate state is conflated away.
        val seen = mutableListOf<DictationState>()
        val watcher = launch(Dispatchers.Unconfined) { dictation.state.collect { seen += it } }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "kubectl" }
        dictation.confirm()

        val armed = dictation.state.value as DictationState.Review
        assertEquals(ReviewTail.ArmedInsert, armed.tail)
        assertEquals("kubectl", armed.text)
        assertTrue(inserted.isEmpty())

        finishRecording.complete(Unit)
        val done = dictation.state.filterIsInstance<DictationState.Inserted>().first()
        assertEquals("kubectl get pods", done.text)
        assertEquals(listOf("kubectl get pods"), inserted)
        val reviews = seen.filterIsInstance<DictationState.Review>()
        assertTrue(reviews.isNotEmpty())
        assertTrue(reviews.all { it.tail == ReviewTail.ArmedInsert })

        releaseHold.complete(Unit)
        dictation.state.first { it == DictationState.Idle }
        val saved = corrections.next()
        assertEquals(DictationAction.Insert, saved.action)
        assertEquals("cube control get pods", saved.draft.heard)
        assertEquals(listOf("kubectl get pods"), inserted)
        watcher.cancel()
    }

    @Test(timeout = 5_000)
    fun recorderEndingAfterConfirmKeepsTheInsertArmed() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val tailStarted = CompletableDeferred<Unit>()
        val releaseTail = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        var chunkIndex = 0
        val recorder = Recorder { _, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            finishRecording.await()
            emit(PcmChunk(shortArrayOf(2), 16_000))
        }
        val transcriber = Transcriber { _, _ ->
            if (chunkIndex++ == 0) {
                "git"
            } else {
                tailStarted.complete(Unit)
                releaseTail.await()
                "status"
            }
        }
        val dictation = DictationController(transcriber, recorder, TestCorrections(), this) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "git" }
        dictation.confirm()
        finishRecording.complete(Unit)

        // The last chunk reaches the transcriber only after the recorder has returned and run its end-of-file step.
        tailStarted.await()
        assertEquals(ReviewTail.ArmedInsert, (dictation.state.value as DictationState.Review).tail)
        assertTrue(inserted.isEmpty())

        releaseTail.complete(Unit)
        dictation.state.first { it == DictationState.Idle }
        assertEquals(listOf("git status"), inserted)
    }

    @Test(timeout = 5_000)
    fun recorderEndingFirstOpensAnUnarmedReviewThatConfirmStillArms() = runBlocking {
        val endRecording = CompletableDeferred<Unit>()
        val releaseTail = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        var chunkIndex = 0
        val recorder = Recorder { _, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            endRecording.await()
            emit(PcmChunk(shortArrayOf(2), 16_000))
        }
        val transcriber = Transcriber { _, _ ->
            if (chunkIndex++ == 0) {
                "git"
            } else {
                releaseTail.await()
                "status"
            }
        }
        val dictation = DictationController(transcriber, recorder, TestCorrections(), this) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "git" }
        endRecording.complete(Unit)

        val unarmed = dictation.state.filterIsInstance<DictationState.Review>().first()
        assertEquals(ReviewTail.Decoding, unarmed.tail)
        assertTrue(inserted.isEmpty())

        dictation.confirm()
        assertEquals(ReviewTail.ArmedInsert, (dictation.state.value as DictationState.Review).tail)
        releaseTail.complete(Unit)
        dictation.state.first { it == DictationState.Idle }
        assertEquals(listOf("git status"), inserted)
    }

    @Test(timeout = 5_000)
    fun leavingForegroundAfterConfirmWhileRecordingKeepsTheTakeForReview() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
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
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "pwd" }
        dictation.confirm()
        assertEquals(ReviewTail.ArmedInsert, (dictation.state.value as DictationState.Review).tail)

        dictation.leaveForeground()
        assertEquals(ReviewTail.Decoding, (dictation.state.value as DictationState.Review).tail)

        finishRecording.complete(Unit)
        val ready = dictation.awaitReadyReview()
        assertEquals("pwd", ready.text)
        assertTrue(inserted.isEmpty())
        dictation.cancel()
    }

    @Test(timeout = 5_000)
    fun cancelAfterConfirmWhileRecordingPastesNothingAndKeepsOneDiscard() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        val corrections = TestCorrections()
        val recorder = Recorder { _, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            finishRecording.await()
            emit(PcmChunk(shortArrayOf(2), 16_000))
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "rm" },
            recorder,
            corrections,
            this,
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "rm" }
        dictation.confirm()
        dictation.cancel()
        assertEquals(DictationState.Idle, dictation.state.value)

        val discarded = corrections.next()
        assertEquals(DictationAction.Discard, discarded.action)
        assertEquals("rm", discarded.draft.heard)

        finishRecording.complete(Unit)
        yield()
        yield()
        assertEquals(DictationState.Idle, dictation.state.value)
        assertTrue(inserted.isEmpty())
        assertEquals(1, corrections.saved.size)
    }

    @Test(timeout = 5_000)
    fun confirmWhileRecordingWithNoSpeechFailsWithoutPasting() = runBlocking {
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
        dictation.confirm()
        finishRecording.complete(Unit)

        val failure = dictation.state.filterIsInstance<DictationState.Failure>().first()
        assertEquals(DictationState.Failure.NoSpeech(), failure)
        assertTrue(inserted.isEmpty())
        dictation.cancel()
    }

    @Test(timeout = 5_000)
    fun pasteFailureAfterConfirmWhileRecordingOpensReviewAndRetries() = runBlocking {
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
        dictation.confirm()
        finishRecording.complete(Unit)

        val failed = dictation.state.filterIsInstance<DictationState.Review>().first { it.error != null }
        assertEquals(ReviewTail.Ready, failed.tail)
        assertEquals("ls -la", failed.text)
        assertEquals("Terminal unavailable.", failed.error?.message)
        assertTrue(inserted.isEmpty())

        allowPaste = true
        dictation.confirm()
        dictation.state.first { it == DictationState.Idle }
        assertEquals(listOf("ls -la"), inserted)
    }

    @Test(timeout = 5_000)
    fun repeatedConfirmWhileRecordingPastesOnce() = runBlocking {
        val finishRecording = CompletableDeferred<Unit>()
        val holdGate = CompletableDeferred<Unit>()
        val inserted = mutableListOf<String>()
        val recorder = Recorder { _, emit, started ->
            started()
            emit(PcmChunk(shortArrayOf(1), 16_000))
            finishRecording.await()
        }
        val dictation = DictationController(
            Transcriber { _, _ -> "echo hi" },
            recorder,
            TestCorrections(),
            this,
            holdInserted = { holdGate.await() },
        ) { inserted += it }

        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "echo hi" }
        dictation.confirm()
        dictation.confirm()
        assertEquals(ReviewTail.ArmedInsert, (dictation.state.value as DictationState.Review).tail)

        finishRecording.complete(Unit)
        dictation.state.filterIsInstance<DictationState.Inserted>().first()
        dictation.confirm()
        holdGate.complete(Unit)
        dictation.state.first { it == DictationState.Idle }
        assertEquals(listOf("echo hi"), inserted)
    }
}
