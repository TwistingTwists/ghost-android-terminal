package dev.local.ghostterm.io

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Start an admitted release before cancellation can skip it. Only the cleanup runs
 * in a non-cancellable context. A live parent still waits for the worker to finish.
 */
internal fun CoroutineScope.releaseOn(io: CoroutineDispatcher, release: suspend () -> Unit) =
    launch(start = CoroutineStart.UNDISPATCHED) {
        withContext(io + NonCancellable) { release() }
    }
