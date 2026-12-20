package dev.local.ghostterm.ui.link

import androidx.compose.runtime.staticCompositionLocalOf
import dev.local.ghostterm.link.LinkWorkspace
import dev.local.ghostterm.link.transport.LinkAccess

internal val CurrentLinks = staticCompositionLocalOf<LinkWorkspace> { error("Missing link workspace") }
internal val CurrentAccess = staticCompositionLocalOf<LinkAccess> { error("Ghost Link is locked") }
