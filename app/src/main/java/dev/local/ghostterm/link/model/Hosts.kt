package dev.local.ghostterm.link.model

internal data class Host(val id: String, val label: String, val ticket: String)
internal data class Remote(val id: String, val label: String, val host: String, val privateHistory: Boolean = false)
