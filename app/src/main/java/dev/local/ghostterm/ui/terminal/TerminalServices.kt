package dev.local.ghostterm.ui.terminal

import androidx.compose.runtime.staticCompositionLocalOf
import dev.local.ghostterm.config.ConfigStore
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.dictation.Recorder
import dev.local.ghostterm.runtime.DictationStore
import dev.local.ghostterm.runtime.dictation.DictationEngines

/** Shared by the local and linked terminal surfaces and their settings. */
internal interface TerminalServices {
    val localWork: LocalSessionWork
    val config: ConfigStore
    val feedback: Feedback
    val dictationStore: DictationStore
    val dictationEngines: DictationEngines
    val recorder: Recorder
}

internal val LocalTerminalServices = staticCompositionLocalOf<TerminalServices> {
    error("Terminal services missing")
}
