package dev.local.ghostterm.core

import kotlinx.coroutines.flow.StateFlow

sealed interface DistroState {
    data object Absent : DistroState
    data class Installing(
        val stage: String,
        val bytes: Long = 0,
        val total: Long? = null,
        val setupStage: String? = null,
    ) : DistroState
    data object NeedsSetup : DistroState
    data class SettingUp(val stage: String, val wasReady: Boolean = false) : DistroState
    data object Ready : DistroState
    data class Failed(
        val message: String,
        val installed: Boolean = false,
        val wasReady: Boolean = false,
    ) : DistroState

    val isReady: Boolean
        get() = when (this) {
            Ready -> true
            is SettingUp -> wasReady
            is Failed -> wasReady
            else -> false
        }
}

interface Distros {
    val states: StateFlow<Map<Environment, DistroState>>
    suspend fun ready(environment: Environment, rerunSetup: Boolean = false): DistroState
    fun cancel(environment: Environment)
}
