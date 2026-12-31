package dev.local.ghostterm.runtime.dictation

import dev.local.ghostterm.runtime.MiskalModel
import dev.local.ghostterm.runtime.ModelInstallation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiskalModelTest {
    private class FakeSession : MiskalModel.Session {
        var closes = 0
        var calls = 0
        override fun transcribe(pcm: ShortArray, sampleRate: Int): String {
            check(closes == 0)
            calls++
            return "list files"
        }
        override fun close() { closes++ }
    }

    @Test fun failedWarmupRetriesAndHiddenModelClosesAfterLastTake() = runBlocking {
        val job = Job()
        val scope = CoroutineScope(job + Dispatchers.Unconfined)
        val session = FakeSession()
        var attempts = 0
        val model = MiskalModel(scope, Dispatchers.Unconfined) {
            if (++attempts <= 2) error("cannot open")
            session
        }
        val unavailable = object : dev.local.ghostterm.runtime.DictationModel by model {
            override val installation = kotlinx.coroutines.flow.MutableStateFlow<ModelInstallation>(ModelInstallation.Absent)
            override fun setVisible(visible: Boolean) = Unit
        }
        val info = DictationEngineCatalog.miskal
        val engines = DictationEngines(
            listOf(
                DictationEngine(DictationEngineCatalog.phonon, unavailable),
                DictationEngine(info, model),
            ),
            scope,
        )
        try {
            assertEquals(engines.phonon, engines.active.value)
            assertEquals(ModelInstallation.Installed, model.installation.value)
            assertTrue(engines.select("miskal-en-lm"))
            val first = engines.transcriber()
            first.preload()
            assertEquals(1, attempts)
            try {
                first.transcribe(shortArrayOf(1), 16_000)
                throw AssertionError("Load failure must reach the controller.")
            } catch (failure: IllegalStateException) {
                assertEquals("cannot open", failure.message)
            }
            first.release()
            val second = engines.transcriber()
            val third = engines.transcriber()
            assertTrue(engines.useDefault())
            second.release()
            assertEquals("list files", third.transcribe(shortArrayOf(1), 16_000))
            assertEquals(3, attempts)
            assertEquals(0, session.closes)
            third.release()
            third.release()
            assertEquals(1, session.closes)
        } finally {
            job.cancel()
        }
    }

    @Test fun reselectWhileOpeningKeepsTheSessionUntilTheNextHide() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val session = FakeSession()
        var opens = 0
        val model = MiskalModel(this, Dispatchers.Unconfined) {
            opens++
            ready.await()
            session
        }
        model.setVisible(true)
        model.preload()
        model.setVisible(false)
        model.setVisible(true)
        ready.complete(Unit)
        assertEquals("list files", model.transcribe(shortArrayOf(1), 16_000))
        assertEquals(1, opens)
        assertEquals(0, session.closes)
        model.setVisible(false)
        assertEquals(1, session.closes)
    }

    @Test fun cancelledOpenReleasesTheLockForAnotherTake() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val session = FakeSession()
        var opens = 0
        val model = MiskalModel(this, Dispatchers.Unconfined) {
            opens++
            ready.await()
            session
        }
        model.setVisible(true)
        val first = async(Dispatchers.Unconfined) { model.transcribe(shortArrayOf(1), 16_000) }
        assertFalse(first.isCompleted)
        first.cancelAndJoin()
        assertEquals(0, session.calls)
        ready.complete(Unit)
        assertEquals("list files", model.transcribe(shortArrayOf(1), 16_000))
        assertEquals(2, opens)
        model.setVisible(false)
        assertEquals(1, session.closes)
    }
}
