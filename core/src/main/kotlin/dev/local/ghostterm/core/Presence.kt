package dev.local.ghostterm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest

sealed interface PresenceSummary {
    data class SettingUp(val stage: String) : PresenceSummary
    enum class ServiceStatus { Starting, Running }
    data class Services(val status: ServiceStatus) : PresenceSummary
    data object Control : PresenceSummary
    data class Installing(val environment: Environment) : PresenceSummary
    data class Sessions(val running: Int) : PresenceSummary
}

interface Presence {
    val summary: StateFlow<PresenceSummary?>
    fun request()
}

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundPresence(
    scope: CoroutineScope,
    sessions: Sessions,
    distros: Distros,
    control: Control,
    services: Flow<PresenceSummary.Services?>,
    private val start: () -> Unit,
    waitForIdle: suspend () -> Unit = { delay(2500) },
) : Presence {
    override val summary: StateFlow<PresenceSummary?> = combine(
        sessions.list, distros.states, control.token, services,
    ) { list, states, token, daemon ->
        val setup = states.values.firstNotNullOfOrNull {
            when (it) {
                is DistroState.SettingUp -> it.stage
                is DistroState.Installing -> it.setupStage
                else -> null
            }
        }
        val installing = states.entries.firstOrNull { it.value is DistroState.Installing }
        val running = list.count { it.exitCode == null }
        when {
            setup != null -> PresenceSummary.SettingUp(setup)
            daemon != null -> daemon
            token != null -> PresenceSummary.Control
            installing != null -> PresenceSummary.Installing(installing.key)
            running != 0 -> PresenceSummary.Sessions(running)
            else -> null
        }
    }.transformLatest { active ->
        if (active == null) waitForIdle()
        emit(active)
    }.stateIn(
        scope,
        SharingStarted.WhileSubscribed(replayExpirationMillis = 0L),
        PresenceSummary.Sessions(0),
    )

    override fun request() = start()
}
