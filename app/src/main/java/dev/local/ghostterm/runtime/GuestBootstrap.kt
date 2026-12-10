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

/**
 * Runs the setup shell inside one guest and reports each `Ghost setup:` stage it prints.
 *
 * The same bundled script serves Alpine and Ubuntu, so the only thing this adapter adds is the
 * environment to open and the sentence a failed stage ends with.
 */
internal fun guestBootstrap(shells: Shells) = SetupStep { environment, progress ->
    coroutineScope {
        progress("Installing ${environment.label} tools")
        val shell = shells.open(environment, Mission.SetupTools)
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
                error(lastLine?.take(180) ?: "${environment.label} setup exited with code $code.")
            }
        } finally {
            shell.close()
            withContext(NonCancellable) { exited.await() }
        }
    }
}
