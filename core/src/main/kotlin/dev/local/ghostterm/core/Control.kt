package dev.local.ghostterm.core

import kotlinx.coroutines.flow.StateFlow

interface Control {
    val token: StateFlow<String?>
    fun enable()
    fun disable()
}
