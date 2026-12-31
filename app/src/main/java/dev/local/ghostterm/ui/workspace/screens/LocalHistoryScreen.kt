package dev.local.ghostterm.ui.workspace

import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.LocalHistory
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.reader.LocalHistoryStore
import dev.local.ghostterm.reader.Reader
import dev.local.ghostterm.reader.ReaderSource
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext

/** A nested ssh command has no supervisor. Loss of the default route is an early hint,
 * while a remote-only outage can always be handled by opening Local history manually. */
@Composable
internal fun rememberNetworkAvailable(): Boolean {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    val network = remember(manager) {
        callbackFlow {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { trySend(true) }
                override fun onLost(network: Network) { trySend(false) }
            }
            manager.registerDefaultNetworkCallback(callback)
            if (manager.activeNetwork == null) trySend(false)
            awaitClose { manager.unregisterNetworkCallback(callback) }
        }
    }
    return network.collectAsStateWithLifecycle(remember(manager) { manager.activeNetwork != null }).value
}

@Composable
internal fun HistoryOrTerminal(
    session: TerminalSession,
    info: SessionInfo,
    fontSize: Float,
    onSessions: (() -> Unit)?,
    backEnabled: Boolean,
    live: @Composable () -> Unit,
) {
    val history = session.history
    if (history == null) {
        live()
        return
    }
    val io = LocalTerminalServices.current.dispatchers.io
    val available = rememberNetworkAvailable()
    val page by history.observe().collectAsStateWithLifecycle()
    LaunchedEffect(session, available, info.connected, io) {
        if (!available && info.connected) withContext(io) {
            if (session.foreground()?.program in setOf("ssh", "rssh", "mosh-client")) history.freeze()
        }
    }
    val reading = page
    if (reading == null) live()
    else HistoryPage(reading, history, info, available, fontSize, onSessions, backEnabled)
}

@Composable
private fun HistoryPage(
    page: ReadingPage,
    history: LocalHistory,
    info: SessionInfo,
    available: Boolean,
    fontSize: Float,
    onSessions: (() -> Unit)?,
    backEnabled: Boolean,
) {
    val saved = remember(page) { SavedPage(info.id.value, info.title, System.currentTimeMillis(), page) }
    var failed by remember(page) { mutableStateOf(false) }
    val status = when {
        info.phase is SessionInfo.Phase.Ended -> "Session ended"
        !available -> "Offline"
        info.phase is SessionInfo.Phase.Reconnecting -> "Reconnecting"
        failed -> "Waiting for terminal"
        else -> "Local history"
    }
    Reader(
        source = ReaderSource.SavedHistory(
            saved = saved,
            status = status,
            store = LocalHistoryStore.current,
            refresh = if (info.connected && available) ({ failed = !history.refresh() }) else null,
            sessions = onSessions,
        ),
        font = fontSize,
        back = history::dismiss,
        backEnabled = backEnabled,
    )
}
