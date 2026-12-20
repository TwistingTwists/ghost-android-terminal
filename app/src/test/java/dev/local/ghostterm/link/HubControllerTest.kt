package dev.local.ghostterm.link

import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import java.io.IOException
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class HubControllerTest {
    private val host = Host("host", "Mac", "ticket")
    private val shell = Attach(host, Remote("id", "Shell", host.id), false, null)
    private val ready = HubState(listOf(host), listOf(shell.remote), hostsLoaded = true, loading = false)

    private fun CoroutineScope.dispatcher() = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher

    @Test fun overlappingRefreshDropsStaleResumeAndCoalescesReads() = runBlocking {
        val selected = mutableListOf<Attach>()
        val restores = mutableListOf<Boolean>()
        val hub = HubController(this, dispatcher(), Feedback(parentScope = this), {
            restores += it
            HubSnapshot(ready, if (restores.size == 1) shell.copy(create = true) else shell)
        }, selected::add)
        repeat(3) { hub.refresh() }
        yield()
        assertTrue(selected.isEmpty())
        yield()
        assertEquals(listOf(shell), selected)
        hub.refresh()
        yield()
        assertEquals(listOf(true, true, false), restores)
        assertEquals(listOf(shell), selected)
        hub.close()
    }

    @Test fun failedMutationRefreshesWithoutAttachingAndCancellationIsSilent() = runBlocking {
        val feedback = Feedback(parentScope = this)
        var loads = 0
        val hub = HubController(this, dispatcher(), feedback, {
            loads++
            HubSnapshot(ready)
        }) { fail("No shell should be opened") }
        hub.refresh()
        yield()
        hub.change(shell) { throw IOException("Storage full") }
        yield()
        yield()
        assertEquals(2, loads)
        assertEquals("Storage full", feedback.observe().value?.value?.message)
        feedback.clear()
        hub.change(shell) { throw CancellationException() }
        yield()
        yield()
        assertEquals(3, loads)
        assertNull(feedback.observe().value)
        hub.close()
    }

    @Test fun lockDropsLateSelectionAndRejectsDuplicateMutation() = runBlocking {
        val selected = mutableListOf<Attach>()
        val feedback = Feedback(parentScope = this)
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        var writes = 0
        val hub = HubController(this, dispatcher(), feedback, {
            loads++
            HubSnapshot(ready)
        }, selected::add)
        hub.refresh()
        yield()
        hub.change(shell, before = { withContext(NonCancellable) { gate.await() } }) { writes++ }
        yield()
        hub.change(shell) { writes++ }
        assertNotNull(feedback.observe().value)
        hub.close()
        gate.complete(Unit)
        yield()
        hub.refresh()
        assertEquals(1, loads)
        assertEquals(0, writes)
        assertTrue(selected.isEmpty())
    }
}
