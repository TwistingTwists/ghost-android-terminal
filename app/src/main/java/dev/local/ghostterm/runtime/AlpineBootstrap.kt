package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Mission
import dev.local.ghostterm.core.Shells
import dev.local.ghostterm.core.SetupStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun alpineBootstrap(shells: Shells) = SetupStep { progress ->
    coroutineScope {
        progress("Installing Alpine tools")
        val shell = shells.open(Environment.Alpine, Mission.SetupTools)
        val exited = CompletableDeferred<Int>()
        try {
            shell.start { exited.complete(it) }
        } catch (failure: Exception) {
            shell.close()
            throw failure
        }
        try {
            val stages = launch {
                shell.frame.collect { frame ->
                    val stage = frame.text().lineSequence().lastOrNull { it.startsWith("Ghost setup: ") }
                    if (stage != null) progress(stage.removePrefix("Ghost setup: "))
                }
            }
            val code = exited.await()
            stages.cancelAndJoin()
            if (code != 0) {
                val lastLine = shell.frame.value.text().lineSequence().lastOrNull { it.isNotBlank() }
                error(lastLine?.take(180) ?: "Alpine setup exited with code $code.")
            }
        } finally {
            shell.close()
            withContext(NonCancellable) { exited.await() }
        }
    }
}
