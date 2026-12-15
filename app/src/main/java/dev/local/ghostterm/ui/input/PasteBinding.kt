package dev.local.ghostterm.ui.input

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.local.ghostterm.core.input.PasteController

@Composable
internal fun rememberTerminalPaste(controller: PasteController): TerminalPaste {
    val resolver = LocalContext.current.applicationContext.contentResolver
    return remember(controller, resolver) { TerminalPaste(resolver, controller) }
}
