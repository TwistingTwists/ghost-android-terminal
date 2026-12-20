package dev.local.ghostterm.io

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal class AppDispatchers(val io: CoroutineDispatcher = Dispatchers.IO)

internal interface DispatcherOwner {
    val dispatchers: AppDispatchers
}

internal val Context.appDispatchers: AppDispatchers
    get() = (applicationContext as? DispatcherOwner)?.dispatchers
        ?: error("Missing application dispatchers")
