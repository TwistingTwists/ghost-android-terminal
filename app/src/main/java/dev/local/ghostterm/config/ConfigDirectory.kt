package dev.local.ghostterm.config

import android.os.FileObserver
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One directory watch survives editor renames and debounces each canonical file independently. */
internal class ConfigDirectory(private val scope: CoroutineScope, private val root: File) {
    private val callbacks = mutableMapOf<String, () -> Unit>()
    private val pending = mutableMapOf<String, Job>()

    @Suppress("DEPRECATION")
    private val observer = object : FileObserver(
        root.path, CREATE or MOVED_TO or CLOSE_WRITE or DELETE or MOVED_FROM,
    ) {
        override fun onEvent(event: Int, path: String?) {
            if (path != null) schedule(path)
        }
    }

    init {
        root.mkdirs()
        observer.startWatching()
        scope.coroutineContext[Job]?.invokeOnCompletion { observer.stopWatching() }
    }

    fun files(name: String) = ConfigFiles(File(root, name))

    /** Register before the first read so an overlapping edit always gets another read. */
    @Synchronized fun watch(file: File, reload: () -> Unit) {
        require(file.parentFile == root && file.name !in callbacks)
        callbacks[file.name] = reload
    }

    @Synchronized private fun schedule(name: String) {
        val reload = callbacks[name] ?: return
        pending[name]?.cancel()
        pending[name] = scope.launch {
            delay(150)
            reload()
        }
    }
}
