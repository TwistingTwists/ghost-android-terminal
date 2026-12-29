package dev.local.ghostterm.link.model

import dev.local.ghostterm.core.config.DevicesConfig

internal data class Host(
    val id: String,
    val label: String,
    val ticket: String,
    val defaultLabel: String = label,
    val hasLocalName: Boolean = false,
) {
    /** Applies local device name overrides from [devices], always falling back to [defaultLabel]. */
    fun withLocalNames(devices: DevicesConfig): Host {
        val local = devices.localName(id)
        return if (local != null) {
            copy(label = local, defaultLabel = defaultLabel, hasLocalName = true)
        } else {
            copy(label = defaultLabel, defaultLabel = defaultLabel, hasLocalName = false)
        }
    }
}

internal data class Remote(val id: String, val label: String, val host: String, val privateHistory: Boolean = false)
