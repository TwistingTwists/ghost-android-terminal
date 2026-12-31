package dev.local.ghostterm.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PresenceTest {
    @Test(timeout = 5000)
    fun idleGraceExpiresOnlyAfterCurrentWorkHasStopped() = runBlocking {
        val lifetime = CoroutineScope(coroutineContext + Job())
        val waits = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)
        val control = object : Control {
            override val token = MutableStateFlow<String?>(null)
            override var allowNormalization = false
            override fun enable() { token.value = "active" }
            override fun disable() { token.value = null }
        }
        val distros = object : Distros {
            override val states = MutableStateFlow<Map<Environment, DistroState>>(emptyMap())
            override suspend fun ready(environment: Environment, rerunSetup: Boolean) = error("Unexpected install")
            override fun cancel(environment: Environment) = Unit
        }
        val services = MutableStateFlow<PresenceSummary.Services?>(null)
        val sessions = SessionStore(object : Shells {
            override fun command(environment: Environment, mission: Mission): SessionCommand =
                error("Unexpected command")

            override fun open(command: SessionCommand, grid: Grid): Shell = error("Unexpected shell")
        }, scope = lifetime)
        var starts = 0
        val presence: Presence = ForegroundPresence(lifetime, sessions, distros, control, services, start = { starts++ }) {
            val release = CompletableDeferred<Unit>()
            waits.send(release)
            release.await()
        }
        val subscriber = launch { presence.summary.collect() }
        try {
            presence.request()
            assertEquals(1, starts)
            val firstIdle = waits.receive()
            assertEquals(PresenceSummary.Sessions(0), presence.summary.value)

            control.enable()
            presence.summary.first { it == PresenceSummary.Control }
            firstIdle.complete(Unit)
            val starting = PresenceSummary.Services(PresenceSummary.ServiceStatus.Starting)
            services.value = starting
            presence.summary.first { it == starting }

            distros.states.value = mapOf(Environment.Alpine to DistroState.Installing("Downloading", setupStage = "Preparing Alpine"))
            presence.summary.first { it == PresenceSummary.SettingUp("Preparing Alpine") }

            control.disable()
            services.value = null
            distros.states.value = emptyMap()
            val nextIdle = waits.receive()
            assertEquals(PresenceSummary.SettingUp("Preparing Alpine"), presence.summary.value)
            nextIdle.complete(Unit)
            assertEquals(null, presence.summary.first { it == null })
        } finally {
            subscriber.cancel()
            lifetime.cancel()
        }
    }
}
