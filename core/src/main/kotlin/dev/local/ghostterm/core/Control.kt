package dev.local.ghostterm.core

import kotlinx.coroutines.flow.StateFlow

interface Control {
    val token: StateFlow<String?>
    var allowNormalization: Boolean
    fun enable()
    fun disable()
}
