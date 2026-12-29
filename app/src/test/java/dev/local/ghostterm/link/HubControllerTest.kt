package dev.local.ghostterm.link

import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.config.DevicesConfig
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import java.io.IOException
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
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

    @Test fun deviceNamesProjectOnLoadReprojectInMemoryAndStopAfterClose() = runBlocking {
        val names = MutableStateFlow(DevicesConfig(mapOf(host.id to "Studio Mac")))
        val observedHosts = mutableListOf<List<Host>>()
        val selected = mutableListOf<Attach>()
        var loads = 0
        val hub = HubController(
            scope = this,
            io = dispatcher(),
            feedback = Feedback(parentScope = this),
            load = {
                loads++
                HubSnapshot(ready, shell)
            },
            onHostsLoaded = { observedHosts += it },
            deviceNames = names,
            select = selected::add,
        )
        // Initial collector replay before hostsLoaded must not emit empty host lists.
        yield()
        assertTrue(observedHosts.isEmpty())

        hub.refresh()
        yield()
        assertEquals(1, loads)
        assertEquals("Studio Mac", hub.state.hosts.single().label)
        assertEquals("Mac", hub.state.hosts.single().defaultLabel)
        assertTrue(hub.state.hosts.single().hasLocalName)
        assertEquals("Studio Mac", selected.single().host.label)
        assertEquals(1, observedHosts.size)

        // Updating deviceNames re-projects in memory without decrypting/reloading Vault.
        names.value = DevicesConfig(mapOf(host.id to "Desk Mac"))
        yield()
        assertEquals(1, loads)
        assertEquals("Desk Mac", hub.state.hosts.single().label)
        assertEquals("Mac", hub.state.hosts.single().defaultLabel)
        assertEquals(2, observedHosts.size)
        assertEquals("Desk Mac", observedHosts.last().single().label)

        // Clearing falls back to Vault's defaultLabel.
        names.value = DevicesConfig()
        yield()
        assertEquals(1, loads)
        assertEquals("Mac", hub.state.hosts.single().label)
        assertFalse(hub.state.hosts.single().hasLocalName)
        assertEquals(3, observedHosts.size)

        // Closing cancels the deviceNames collector so late updates do not mutate state or notify.
        hub.close()
        names.value = DevicesConfig(mapOf(host.id to "After Lock"))
        yield()
        assertEquals("Mac", hub.state.hosts.single().label)
        assertEquals(3, observedHosts.size)
    }

    @Test fun failedUnlockDoesNotInvokeOnHostsLoadedOnDeviceNameChange() = runBlocking {
        val names = MutableStateFlow(DevicesConfig())
        val observedHosts = mutableListOf<List<Host>>()
        val hub = HubController(
            scope = this,
            io = dispatcher(),
            feedback = Feedback(parentScope = this),
            load = { HubSnapshot(HubState(hostsLoaded = false, loading = false)) },
            onHostsLoaded = { observedHosts += it },
            deviceNames = names,
            select = {},
        )
        hub.refresh()
        yield()
        names.value = DevicesConfig(mapOf(host.id to "Ignored"))
        yield()
        assertTrue(observedHosts.isEmpty())
        hub.close()
    }

    @Test fun customErrorHandlerReceivesMutationErrorsAndBusyRejections() = runBlocking {
        val feedback = Feedback(parentScope = this)
        val routed = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val hub = HubController(
            scope = this,
            io = dispatcher(),
            feedback = feedback,
            load = { HubSnapshot(ready) },
            onHostsLoaded = null,
            deviceNames = MutableStateFlow(DevicesConfig()),
            select = {},
        )
        hub.refresh()
        yield()

        hub.change(onError = routed::add, before = { withContext(NonCancellable) { gate.await() } }) {
            throw IOException("Config broken")
        }
        yield()
        hub.change(onError = routed::add) {}
        assertEquals(listOf("Wait for the previous change to finish and try again."), routed)
        assertNull(feedback.observe().value)

        gate.complete(Unit)
        yield()
        yield()
        assertEquals(listOf("Wait for the previous change to finish and try again.", "Config broken"), routed)
        assertNull(feedback.observe().value)
        hub.close()
    }
}
