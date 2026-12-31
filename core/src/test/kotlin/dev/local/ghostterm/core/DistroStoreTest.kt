package dev.local.ghostterm.core

import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DistroStoreTest {
    @get:Rule val directory = TemporaryFolder()

    @Test(timeout = 5000)
    fun concurrentReadinessRequestsShareSetupAndPersistCompletion() = runBlocking {
        val root = directory.newFolder("alpine")
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var runs = 0
        val setup = SetupStep { _, progress ->
            runs++
            progress("Installing Alpine tools")
            started.complete(Unit)
            finish.await()
        }
        val distros: Distros = DistroStore(directory.root, this, setup, ::unexpectedChmod)
        assertEquals(DistroState.NeedsSetup, distros.states.value[Environment.Alpine])

        val first = async { distros.ready(Environment.Alpine) }
        started.await()
        assertEquals(DistroState.SettingUp("Installing Alpine tools"), distros.states.value[Environment.Alpine])
        val second = async(start = CoroutineStart.UNDISPATCHED) { distros.ready(Environment.Alpine) }
        finish.complete(Unit)

        assertEquals(DistroState.Ready, first.await())
        assertEquals(DistroState.Ready, second.await())
        assertEquals(1, runs)
        assertTrue(File(root, ".ghost-terminal-setup-v1").isFile)
        val reopened: Distros = DistroStore(directory.root, this, setup, ::unexpectedChmod)
        assertEquals(DistroState.Ready, reopened.states.value[Environment.Alpine])
        assertEquals(DistroState.Ready, reopened.ready(Environment.Alpine))
        assertEquals(1, runs)
    }

    @Test(timeout = 5000)
    fun cancellationLeavesAnInstalledArchiveAvailableForRetry() = runBlocking {
        val root = directory.newFolder("alpine")
        val started = CompletableDeferred<Unit>()
        var runs = 0
        val setup = SetupStep { _, _ ->
            if (++runs == 1) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val distros: Distros = DistroStore(directory.root, this, setup, ::unexpectedChmod)
        val first = async { distros.ready(Environment.Alpine) }
        started.await()
        distros.cancel(Environment.Alpine)

        val cancellation = runCatching { first.await() }.exceptionOrNull()
        assertTrue(cancellation is CancellationException)
        distros.states.first { it[Environment.Alpine] == DistroState.NeedsSetup }
        assertFalse(File(root, ".ghost-terminal-setup-v1").exists())
        assertEquals(DistroState.Ready, distros.ready(Environment.Alpine))
        assertEquals(2, runs)
    }

    @Test(timeout = 5000)
    fun failedRerunKeepsPreviouslyConfiguredAlpineReady() = runBlocking {
        val root = directory.newFolder("alpine")
        File(root, ".ghost-terminal-setup-v1").createNewFile()
        val setup = SetupStep { _, _ -> error("Test setup failure") }
        val distros: Distros = DistroStore(directory.root, this, setup, ::unexpectedChmod)

        val result = distros.ready(Environment.Alpine, rerunSetup = true)
        assertEquals(DistroState.Failed("Test setup failure", installed = true, wasReady = true), result)
        assertTrue(distros.states.value.getValue(Environment.Alpine).isReady)
        assertEquals(DistroState.Ready, distros.ready(Environment.Alpine))
    }

    @Test(timeout = 5000)
    fun anExistingUbuntuRootfsWithoutAMarkerNeedsSetup() = runBlocking {
        val root = directory.newFolder("ubuntu")
        val setup = SetupStep { environment, progress ->
            assertEquals(Environment.Ubuntu, environment)
            progress("Installing Ubuntu LTS tools")
        }
        val distros: Distros = DistroStore(directory.root, this, setup, ::unexpectedChmod)
        assertEquals(DistroState.NeedsSetup, distros.states.value[Environment.Ubuntu])

        assertEquals(DistroState.Ready, distros.ready(Environment.Ubuntu))
        assertTrue(File(root, ".ghost-terminal-setup-v1").isFile)
    }

    @Test(timeout = 5000)
    fun aConfiguredUbuntuRootfsIsReadyWithoutRunningSetupAgain() = runBlocking {
        val root = directory.newFolder("ubuntu")
        File(root, ".ghost-terminal-setup-v1").createNewFile()
        var runs = 0
        val setup = SetupStep { _, _ -> runs++ }
        val distros: Distros = DistroStore(directory.root, this, setup, ::unexpectedChmod)

        assertEquals(DistroState.Ready, distros.states.value[Environment.Ubuntu])
        assertEquals(DistroState.Ready, distros.ready(Environment.Ubuntu))
        assertEquals(0, runs)
    }

    @Test(timeout = 5000)
    fun anInterruptedUbuntuSetupResumesInPlace() = runBlocking {
        val root = directory.newFolder("ubuntu")
        val started = CompletableDeferred<Unit>()
        var runs = 0
        val setup = SetupStep { _, _ ->
            if (++runs == 1) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val distros: Distros = DistroStore(directory.root, this, setup, ::unexpectedChmod)
        val first = async { distros.ready(Environment.Ubuntu) }
        started.await()
        distros.cancel(Environment.Ubuntu)
        assertTrue(runCatching { first.await() }.exceptionOrNull() is CancellationException)

        assertEquals(DistroState.Ready, distros.ready(Environment.Ubuntu))
        assertEquals(2, runs)
        assertTrue(File(root, ".ghost-terminal-setup-v1").isFile)
    }

    @Test(timeout = 5000)
    fun setupRunsOnTheInjectedDispatcher() = runBlocking {
        directory.newFolder("alpine")
        val workers = Executors.newSingleThreadExecutor { Thread(it, "distro-io") }
        try {
            var ranOn = ""
            val setup = SetupStep { _, _ -> ranOn = Thread.currentThread().name }
            val distros: Distros = DistroStore(
                directory.root, this + workers.asCoroutineDispatcher(), setup, ::unexpectedChmod,
            )

            assertEquals(DistroState.Ready, distros.ready(Environment.Alpine))

            assertTrue("setup ran on $ranOn", ranOn.startsWith("distro-io"))
        } finally {
            workers.shutdownNow()
        }
    }

    private fun unexpectedChmod(path: String, mode: Int): Unit = error("Unexpected file mode for $path: $mode")
}
