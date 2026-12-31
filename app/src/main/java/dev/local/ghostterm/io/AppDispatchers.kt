package dev.local.ghostterm.io

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal class AppDispatchers(
    val io: CoroutineDispatcher = blockingIo,
    val compute: CoroutineDispatcher = Dispatchers.Default,
) {
    companion object {
        val blockingIo = Dispatchers.IO
        // A socket reader can occupy the last IO slot. Its JNI peer must be able
        // to start independently, even with the IO parallelism set to one.
        val nativeTransfers = blockingIo.limitedParallelism(16)
    }
}

internal interface DispatcherOwner {
    val dispatchers: AppDispatchers
}

internal val Context.appDispatchers: AppDispatchers
    get() = (applicationContext as? DispatcherOwner)?.dispatchers
        ?: error("Missing application dispatchers")
