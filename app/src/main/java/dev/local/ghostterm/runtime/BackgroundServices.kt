package dev.local.ghostterm.runtime

import android.os.FileObserver
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Mission
import dev.local.ghostterm.core.Shell
import dev.local.ghostterm.core.Shells
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class BackgroundServices(
    private val directory: File,
    private val environment: Environment,
    private val shells: Shells,
) {
    enum class Status { Off, Starting, Running, Failed }

    private val setting = File(directory, "enabled")
    private val error = File(directory, "error")
    private val current = MutableStateFlow(Status.Off)
    private val owner = Mutex()
    val enabled: Boolean get() = setting.isFile
    val status = current.asStateFlow()

    @Suppress("DEPRECATION")
    private fun changes() = callbackFlow {
        val events = FileObserver.CLOSE_WRITE or FileObserver.DELETE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM
        val observer = object : FileObserver(directory.path, events) {
            override fun onEvent(event: Int, path: String?) {
                if (path == setting.name) trySend(Unit)
            }
        }
        observer.startWatching()
        trySend(Unit)
        awaitClose { observer.stopWatching() }
    }

    suspend fun supervise(): Unit = owner.withLock {
        try {
            coroutineScope {
                var daemon: Job? = null
                changes().collect {
                    if (!enabled) {
                        daemon?.cancelAndJoin()
                        daemon = null
                        current.value = Status.Off
                    } else if (daemon?.isActive != true) {
                        daemon = launch { superviseDaemon() }
                    }
                }
            }
        } finally {
            current.value = Status.Off
        }
    }

    private suspend fun superviseDaemon() {
        current.value = Status.Starting
        var shell: Shell? = null
        val exited = CompletableDeferred<Int>()
        var started = false
        try {
            error.delete()
            val daemon = shells.open(environment, Mission.ManageServices)
            shell = daemon
            daemon.start { exited.complete(it) }
            started = true
            coroutineScope {
                val readiness = launch {
                    daemon.frame.first { "oxmgr daemon started at" in it.text() }
                    current.value = Status.Running
                }
                val code = exited.await()
                readiness.cancelAndJoin()
                val message = daemon.frame.value.text().lineSequence().lastOrNull { it.isNotBlank() }
                fail(message ?: "Oxmgr exited with code $code.")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            fail(failure.message ?: "Could not start Oxmgr.")
        } finally {
            shell?.close()
            if (started) withContext(NonCancellable) { exited.await() }
        }
    }

    private fun fail(message: String) {
        runCatching { error.writeText("$message\n") }
        current.value = Status.Failed
    }
}
