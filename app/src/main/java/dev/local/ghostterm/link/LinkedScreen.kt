package dev.local.ghostterm.link

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.TerminalInput
import dev.local.ghostterm.core.TerminalKey
import dev.local.ghostterm.ui.TerminalView
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import dev.local.ghostterm.ui.workspace.rememberNetworkAvailable
import kotlinx.coroutines.launch

@Composable
internal fun LinkedScreen(host: Host, remote: Remote, create: Boolean, cached: SavedPage?, window: WorkspaceWindow, done: () -> Unit) {
    val vault = Library.vault(LocalContext.current)
    val available = rememberNetworkAvailable()
    var attempt by remember { mutableIntStateOf(0) }
    var previous by remember { mutableStateOf(cached) }
    var font by remember { mutableFloatStateOf(13f) }
    val session = remember(attempt) { RemoteTerminal() }
    val status by session.observe().collectAsStateWithLifecycle()
    val page by session.history.observe().collectAsStateWithLifecycle()
    val title = "${remote.label} · ${host.label}"
    val live = status.isEmpty()
    val busy = status == "Connecting…"
    DisposableEffect(session) {
        vault.begin(remote.id)
        if (available) session.start(vault, host, remote, create && attempt == 0)
        else session.offline()
        onDispose { session.close() }
    }
    LaunchedEffect(available) { if (!available) session.offline() }
    LaunchedEffect(live) { if (live) previous = null }
    fun detach() {
        if (live && page == null && !vault.isPrivate(remote.id)) {
            session.history.freeze()
            val time = System.currentTimeMillis()
            session.history.observe().value?.let {
                writes.launch { runCatching { vault.save(remote.id, title, it, time) } }
            }
        }
        done()
    }
    BackHandler { detach() }
    val reading = remember(page) { page?.let { SavedPage(remote.id, title, System.currentTimeMillis(), it) } }
        ?: previous.takeUnless { live }
    val message = when {
        !available -> "Offline"
        live -> "Local history"
        else -> status
    }
    if (reading != null) {
        Reading(reading, font, message, { if (live) session.history.dismiss() else done() },
            if (!available || busy) null else ({
                if (live) session.history.refresh()
                else { previous = reading; attempt++ }
            }))
    } else if (!live) {
        Column(Modifier.safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = done) { Text("‹ Ghost Link") }
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(message)
            if (!busy && available) Button(onClick = { attempt++ }) { Text("Attach") }
        }
    } else {
        LiveScreen(session, window, title, font, { font = it }, ::detach)
    }
}

@Composable
private fun LiveScreen(session: dev.local.ghostterm.core.TerminalSession, window: WorkspaceWindow, title: String, font: Float,
    zoom: (Float) -> Unit, detach: () -> Unit) {
    val frame by session.frame.collectAsStateWithLifecycle()
    val input = remember(session) { TerminalInput(session) }
    val ctrl by input.ctrlLatched.collectAsStateWithLifecycle()
    fun paste() {
        window.clip()?.getItemAt(0)?.text?.let { session.paste(it.toString()) }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = detach) { Text("Detach") }
            Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = { session.history?.freeze() }) { Text("History") }
        }
        AndroidView(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 6.dp),
            factory = { TerminalView(it) }, update = { view ->
                view.fontSizeSp = font
                view.frame = frame
                view.onFontSizeChange = zoom
                view.onInput = input::type
                view.onKey = input::key
                view.onGrid = session::resize
                view.onScroll = session::scroll
                view.onTouchScroll = session::scrollAt
                view.onTap = input::tap
                view.onSelect = session::selectCell
                view.onSelectRange = session::selectRange
                view.onCopySelection = { session.selectionText()?.let { window.copy("Terminal", it, true) } }
                view.isCtrlLatched = input::isCtrlLatched
                view.onPaste = ::paste
                view.reportGrid()
            })
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(onClick = input::toggleCtrl) { Text(if (ctrl) "Ctrl ✓" else "Ctrl") }
            for ((label, key) in listOf("Esc" to TerminalKey.Escape, "Tab" to TerminalKey.Tab,
                "←" to TerminalKey.Left, "↑" to TerminalKey.Up, "↓" to TerminalKey.Down, "→" to TerminalKey.Right)) {
                TextButton(onClick = { input.key(key) }) { Text(label) }
            }
            TextButton(onClick = ::paste) { Text("Paste") }
        }
    }
}
