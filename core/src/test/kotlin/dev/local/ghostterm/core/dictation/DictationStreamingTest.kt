package dev.local.ghostterm.core.dictation

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DictationStreamingTest {
    @Test(timeout = 5_000)
    fun streamReplacesPreviewsAndInsertsOnlyTheFinalTranscript() = runBlocking {
        val archive = TestArchive()
        val store = TestCorrections(listOf(DictationAlias("cube control", "kubectl")))
        val engine = StreamingEngine { "cube control get pods" }
        val end = CompletableDeferred<Unit>()
        val recorder = object : Recorder {
            override suspend fun record(shouldStop: () -> Boolean, onChunk: (PcmChunk) -> Unit, onStarted: () -> Unit) =
                error("Expected contiguous frames")

            override suspend fun recordFrames(shouldStop: () -> Boolean, onFrame: (PcmChunk) -> Unit, onStarted: () -> Unit) {
                onStarted()
                onFrame(PcmChunk(shortArrayOf(1), 48_000))
                onFrame(PcmChunk(shortArrayOf(2), 48_000))
                end.await()
                assertTrue(shouldStop())
                onFrame(PcmChunk(shortArrayOf(0), 48_000))
            }

            override fun audio(recordingId: String, sampleRate: Int) = archive.open(recordingId, sampleRate)
        }
        val pasted = mutableListOf<String>()
        val dictation = DictationController(engine, recorder, store, this) { pasted += it }
        dictation.start(granted = true)
        dictation.state.filterIsInstance<DictationState.Recording>().first { it.transcript == "second preview" }
        dictation.confirm()
        end.complete(Unit)

        val saved = store.next()
        assertEquals(listOf("kubectl get pods"), pasted)
        assertEquals("cube control get pods", saved.draft.heard)
        assertEquals(listOf(1, 2, 0), engine.received)
        assertEquals(3, archive.samples)
        assertEquals(48_000, saved.audio?.sampleRate)
        assertEquals(listOf("close", "release"), engine.cleanup)
    }

    @Test(timeout = 5_000)
    fun editedReviewSurvivesARevisedFinalTranscript() = runBlocking {
        val result = CompletableDeferred<String>()
        val engine = StreamingEngine { result.await() }
        val dictation = DictationController(engine, oneChunk, TestCorrections(), this) { fail() }
        dictation.start(granted = true)
        engine.finishing.await()
        dictation.confirm()
        dictation.edit("my edits")
        result.complete("corrected speech")
        val review = dictation.awaitReadyReview()
        assertEquals("my edits", review.text)
        assertEquals("corrected speech", review.draft.heard)
    }

    @Test(timeout = 5_000)
    fun backgroundDuringFinalPassDisarmsInsertAndKeepsTheFinalReview() = runBlocking {
        val result = CompletableDeferred<String>()
        val engine = StreamingEngine { result.await() }
        val dictation = DictationController(engine, oneChunk, TestCorrections(), this) { fail() }
        dictation.start(granted = true)
        engine.finishing.await()
        dictation.confirm()
        dictation.leaveForeground()
        result.complete("final speech")
        assertEquals("final speech", dictation.awaitReadyReview().text)
        assertEquals(listOf("close", "release"), engine.cleanup)
    }

    @Test(timeout = 5_000)
    fun silentFinalRetractsThePreviewInsteadOfPastingIt() = runBlocking {
        val result = CompletableDeferred<String>()
        val engine = StreamingEngine { result.await() }
        val dictation = DictationController(engine, oneChunk, TestCorrections(), this) { fail() }
        dictation.start(granted = true)
        engine.finishing.await()
        dictation.confirm()
        result.complete("")
        dictation.state.filterIsInstance<DictationState.Failure.NoSpeech>().first()
        assertEquals(listOf("close", "release"), engine.cleanup)
    }

    @Test(timeout = 5_000)
    fun lateStreamFinalCannotOverwriteRestartAndHoldsEngineThroughClose() = runBlocking {
        val result = CompletableDeferred<String>()
        val engine = StreamingEngine { withContext(NonCancellable) { result.await() } }
        var active: Transcriber = engine
        val store = TestCorrections()
        val dictation = DictationController(
            transcriberForTake = { active },
            recorder = oneChunk,
            corrections = store,
            scope = this,
        ) { fail() }
        dictation.start(granted = true)
        engine.finishing.await()
        dictation.confirm()
        dictation.cancel()
        active = Transcriber { _, _ -> "new engine" }
        dictation.start(granted = true)
        val review = dictation.awaitReadyReview()
        assertEquals("new engine", review.text)
        assertTrue(engine.cleanup.isEmpty())
        result.complete("obsolete")
        assertEquals(DictationAction.Discard, store.next().action)
        assertEquals(review, dictation.state.value)
        assertEquals(listOf("close", "release"), engine.cleanup)
    }

    @Test(timeout = 5_000)
    fun finalPassFailureClosesTheStreamAndNeverPastesThePreview() = runBlocking {
        val result = CompletableDeferred<String>()
        val engine = StreamingEngine { result.await() }
        val dictation = DictationController(engine, oneChunk, TestCorrections(), this) { fail() }
        dictation.start(granted = true)
        engine.finishing.await()
        dictation.confirm()
        result.completeExceptionally(IOException("decode failed"))
        val failure = dictation.state.filterIsInstance<DictationState.Failure.Transcription>().first()
        assertEquals("decode failed", failure.message)
        assertEquals(listOf("close", "release"), engine.cleanup)
    }

    private class StreamingEngine(private val finalPass: suspend () -> String) : Transcriber {
        val received = mutableListOf<Int>()
        val cleanup = mutableListOf<String>()
        val finishing = CompletableDeferred<Unit>()

        override suspend fun transcribe(pcm: ShortArray, sampleRate: Int): String = error("Expected stream")
        override fun openStream() = object : TranscriptionStream {
            override suspend fun push(pcm: ShortArray, sampleRate: Int): String? {
                val value = pcm.single().toInt()
                received += value
                return when (value) {
                    0 -> null
                    1 -> "first preview"
                    else -> "second preview"
                }
            }

            override suspend fun finish(): String {
                finishing.complete(Unit)
                return finalPass()
            }

            override suspend fun close() {
                cleanup += "close"
            }
        }

        override fun release() {
            cleanup += "release"
        }
    }
}
