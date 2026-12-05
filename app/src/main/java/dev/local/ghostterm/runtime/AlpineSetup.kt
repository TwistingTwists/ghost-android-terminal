package dev.local.ghostterm.runtime

import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Installation
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class AlpineSetup(
    private val distros: DistroStore,
    private val shells: LocalShells,
    private val scope: CoroutineScope,
) {
    sealed interface Status {
        data object Required : Status
        data class Working(val stage: String) : Status
        data object Ready : Status
        data class Failed(val message: String) : Status
    }

    private val marker = File(distros.root(Environment.Alpine), ".ghost-terminal-setup-v1")
    val hasCompleted: Boolean get() = marker.isFile
    private val current = MutableStateFlow<Status>(if (hasCompleted) Status.Ready else Status.Required)
    val status = current.asStateFlow()
    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job != null) return
        current.value = Status.Working("Preparing Alpine")
        val work = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                installAlpine()
                bootstrap()
                check(marker.createNewFile() || marker.isFile) { "Could not save Alpine setup status." }
                current.value = Status.Ready
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                current.value = Status.Failed(failure.message ?: "Alpine setup failed.")
            }
        }
        job = work
        work.invokeOnCompletion {
            synchronized(this) {
                if (current.value is Status.Working) {
                    current.value = if (hasCompleted) Status.Ready else Status.Required
                }
                job = null
            }
        }
        work.start()
    }

    @Synchronized
    fun cancel() {
        job?.cancel()
    }

    private suspend fun installAlpine() {
        distros.install(Environment.Alpine)
        try {
            when (val state = distros.installations.first { it[Environment.Alpine] !is Installation.Installing }[Environment.Alpine]) {
                Installation.Installed -> Unit
                is Installation.Failed -> error(state.message)
                else -> error("Alpine installation stopped. Retry setup to continue.")
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { distros.cancelAndJoin(Environment.Alpine) }
            throw cancelled
        }
    }

    private suspend fun bootstrap() = coroutineScope {
        current.value = Status.Working("Installing Alpine tools")
        val shell = shells.bootstrapAlpine()
        val exited = CompletableDeferred<Int>()
        try {
            shell.start { exited.complete(it) }
        } catch (failure: Exception) {
            shell.close()
            throw failure
        }
        try {
            val progress = launch {
                shell.frame.collect { frame ->
                    val stage = frame.text().lineSequence().lastOrNull { it.startsWith("Ghost setup: ") }
                    if (stage != null) current.value = Status.Working(stage.removePrefix("Ghost setup: "))
                }
            }
            val code = exited.await()
            progress.cancelAndJoin()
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
