package dev.local.ghostterm.ui.input

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.core.input.ImageStore
import dev.local.ghostterm.core.input.PasteCapabilities
import dev.local.ghostterm.core.input.PasteController

/** Bind work to this particular attachment, including when a reconnect keeps the same screen. */
@Composable
internal fun rememberPasteController(
    session: TerminalSession, capabilities: PasteCapabilities, images: ImageStore? = null,
): PasteController {
    val scope = rememberCoroutineScope()
    val controller = remember(session, capabilities, images) {
        PasteController(scope, terminalIo, capabilities, images, session::capturePaste)
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    return controller
}

@Composable
internal fun rememberTerminalPaste(controller: PasteController): TerminalPaste {
    val resolver = LocalContext.current.applicationContext.contentResolver
    return remember(controller, resolver) { TerminalPaste(resolver, controller) }
}
