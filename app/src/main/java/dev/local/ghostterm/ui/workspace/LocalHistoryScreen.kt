package dev.local.ghostterm.ui.workspace

import android.net.ConnectivityManager
import android.net.Network
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.LocalHistory
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.ui.input.terminalIo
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
    onSessions: () -> Unit,
    live: @Composable () -> Unit,
) {
    val history = session.history
    if (history == null) {
        live()
        return
    }
    val available = rememberNetworkAvailable()
    val page by history.observe().collectAsStateWithLifecycle()
    LaunchedEffect(session, available, info.disconnected) {
        if (!available && info.connected) withContext(terminalIo) {
            if (session.foreground()?.program in setOf("ssh", "rssh", "mosh-client")) history.freeze()
        }
    }
    val reading = page
    if (reading == null) live()
    else HistoryPage(reading, history, info, available, fontSize, onSessions)
}

@Composable
private fun HistoryPage(
    page: ReadingPage,
    history: LocalHistory,
    info: SessionInfo,
    available: Boolean,
    fontSize: Float,
    onSessions: () -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(page) { keyboard?.hide() }
    BackHandler { history.dismiss() }
    val list = rememberLazyListState(page.row, page.offset)
    DisposableEffect(page, list) {
        onDispose { page.anchor(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset) }
    }
    var failed by remember(page) { mutableStateOf(false) }
    val online = info.connected && available
    val status = when {
        info.exitCode != null -> "Session ended"
        !available -> "Offline"
        info.disconnected -> "Reconnecting"
        failed -> "Waiting for terminal"
        else -> "Local history"
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = history::dismiss) { Text("‹ Terminal") }
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text(info.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = onSessions) { Text("Sessions") }
        }
        HorizontalDivider()
        SelectionContainer(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(state = list, modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                items(page.lines.size) { index ->
                    Text(page.lines[index].ifEmpty { " " }, fontFamily = FontFamily.Monospace,
                        fontSize = fontSize.sp, lineHeight = (fontSize * 1.35f).sp,
                        color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Local copy", modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium)
            if (online) TextButton(onClick = { failed = !history.refresh() }) { Text("Refresh from server") }
            else TextButton(onClick = history::dismiss) { Text("Back to terminal") }
        }
    }
}
