package dev.local.ghostterm.link

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.ui.TerminalMenuAction
import android.os.SystemClock
import dev.local.ghostterm.terminalGraph
import dev.local.ghostterm.ui.FocusTerminal
import dev.local.ghostterm.ui.SessionNavigation
import dev.local.ghostterm.ui.TerminalPane
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.workspace.EdgeSwipe
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import dev.local.ghostterm.ui.workspace.rememberNetworkAvailable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LinkedScreen(
    attachment: Attach, window: WorkspaceWindow, workspace: Workspace,
    hosts: List<Host>, remotes: List<Remote>, onPruned: () -> Unit, show: (Attach?) -> Unit,
) {
    val (host, remote, create, cached) = attachment
    val vault = Library.vault(LocalContext.current)
    val access = CurrentAccess.current
    val available = rememberNetworkAvailable()
    var foreground by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var failures by remember { mutableIntStateOf(0) }
    var previous by remember { mutableStateOf(cached) }
    var pinned by remember { mutableStateOf(attachment.reading) }
    val state by workspace.observe().collectAsStateWithLifecycle()
    val resume = remember { ResumeScreen() }
    DisposableEffect(resume) { onDispose { resume.close() } }
    val session = remember(attempt) { RemoteTerminal(resume) }
    var droppedAt by remember { mutableLongStateOf(0L) }
    var recovery by remember { mutableLongStateOf(0L) }
    val unread by key(session) { session.observeUnread().collectAsStateWithLifecycle() }
    val status by key(session) { session.observe().collectAsStateWithLifecycle() }
    val page by key(session) { session.history.observe().collectAsStateWithLifecycle() }
    val title by rememberUpdatedState("${remote.label} · ${host.label}")
    var keyboard by remember { mutableStateOf(true) }
    val live = status == LinkStatus.Live
    val busy = status == LinkStatus.Connecting
    val frozen = remember(page) { page?.let { SavedPage(remote.id, title, System.currentTimeMillis(), it) } }
    val reading = previous?.takeIf { pinned } ?: frozen ?: previous.takeUnless { live }
    LifecycleStartEffect(Unit) {
        foreground = true
        onStopOrDispose { foreground = false }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (reading == null) saveBeforeDetach(session, vault, remote.id, title)
        if (access.biometric) session.close()
    }
    DisposableEffect(session) {
        vault.begin(remote.id)
        if (available) session.start(access, host, remote, create && attempt == 0)
        else session.offline()
        onDispose { session.close() }
    }
    val currentCopy by rememberUpdatedState(reading)
    val detach = {
        if (reading == null) saveBeforeDetach(session, vault, remote.id, title)
        show(null)
    }
    fun retry() {
        previous = currentCopy
        pinned = pinned || session.keepReading
        attempt++
    }
    LaunchedEffect(available, session) { if (!available) session.offline() }
    LaunchedEffect(status, available, foreground, session) {
        if (live) {
            if (droppedAt != 0L) {
                recovery = SystemClock.elapsedRealtime() - droppedAt
                droppedAt = 0L
            }
            failures = 0
            if (!pinned) previous = null
        } else if (status.retry) {
            if (droppedAt == 0L) droppedAt = SystemClock.elapsedRealtime()
            if (!available || !foreground) return@LaunchedEffect
            if (status != LinkStatus.Offline) {
                delay(retryMillis(failures))
                failures++
            }
            retry()
        }
    }
    val holding = pinned || session.keepReading || (live && page != null)
    val feedback = LocalContext.current.terminalGraph.feedback
    LaunchedEffect(status, holding) {
        when {
            live || status.retry -> feedback.perform("Couldn’t save this shell for next time.") {
                withContext(terminalIo) { vault.resume(remote.id, holding) }
            }
            status == LinkStatus.Ended || status == LinkStatus.Unavailable -> {
                feedback.perform("Couldn’t remove the ended shell.") {
                    withContext(terminalIo) { vault.removeShortcuts(listOf(remote)) }
                }
                show(null)
            }
            !busy -> vault.resume(null)
        }
    }
    BackHandler(onBack = detach)
    val message = when {
        !available -> "Offline · waiting for network"
        live && pinned -> "Reconnected · reading saved copy"
        live -> "Local history"
        busy && attempt > 0 -> "Reconnecting…"
        status.retry -> "Retrying in ${retryMillis(failures) / 1000}s"
        else -> status.message
    }
    if (reading != null) {
        fun returnLive() {
            pinned = false
            previous = null
            session.scroll(0)
            session.history.dismiss()
            keyboard = true
        }
        Reading(reading, state.fontSize, message, { if (live) returnLive() else detach() },
            if (!available || busy) null else ({
                when {
                    live && unread -> returnLive()
                    live && page != null -> session.history.refresh()
                    live -> returnLive()
                    else -> { retry(); pinned = false }
                }
            }), sessions = detach, newOutput = live && unread, onRead = { if (!live) pinned = true })
    } else if (!live) {
        Column(Modifier.safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = detach) { Text("‹ Ghost Link") }
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(message)
            if (!busy && available && status != LinkStatus.Ended) Button(onClick = ::retry) { Text("Retry now") }
        }
    } else {
        val keyboardVisible by rememberUpdatedState(WindowInsets.ime.getBottom(LocalDensity.current) > 0)
        DisposableEffect(session) { onDispose { keyboard = keyboardVisible } }
        LiveScreen(session, attachment, window, workspace, hosts, remotes, attempt, recovery, { next ->
            if (next?.remote?.id != remote.id) saveBeforeDetach(session, vault, remote.id, title)
            show(next)
        }, onPruned, keyboard) { keyboard = false }
    }
}

private fun saveBeforeDetach(session: RemoteTerminal, vault: Vault, id: String, title: String) {
    if (vault.isPrivate(id)) return
    val time = System.currentTimeMillis()
    session.detachCopy()?.let { copy ->
        writes.launch { runCatching { vault.save(id, title, copy, time) } }
    }
}

@Composable
private fun LiveScreen(
    session: RemoteTerminal, attachment: Attach, window: WorkspaceWindow, workspace: Workspace,
    hosts: List<Host>, remotes: List<Remote>, attempts: Int, recovery: Long, show: (Attach?) -> Unit,
    onPruned: () -> Unit, keyboard: Boolean, keyboardRequested: () -> Unit,
) {
    val (host, remote) = attachment

    val graph = LocalContext.current.terminalGraph
    val vault = Library.vault(LocalContext.current)
    val state by workspace.observe().collectAsStateWithLifecycle()
    val config by graph.config.observe().collectAsStateWithLifecycle()
    val debug = config.config.linkDebug
    val scope = rememberCoroutineScope()
    var drawer by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf<Host?>(null) }
    val shells = remotes.filter { it.host == host.id }.ifEmpty { listOf(remote) }
    fun change(block: () -> Attach) {
        scope.launch {
            graph.feedback.perform("Couldn’t update remote session.") {
                show(withContext(terminalIo) { block() })
            }
        }
    }
    fun switch(target: Host, shell: Remote) {
        drawer = false
        if (shell.id != remote.id) change {
            Attach(target, shell, false, vault.pages().find { it.id == shell.id })
        }
    }
    val add = { creating = host }
    val open = { drawer = true }
    Box(Modifier.fillMaxSize()) {
        FocusTerminal(
            info = TerminalPane(SessionId(remote.id), remote.label),
            session = session,
            showKeyboardOnOpen = keyboard,
            onKeyboardRequested = keyboardRequested,
            fontSize = state.fontSize,
            onFontSizeChange = workspace::resizeFont,
            fullscreen = state.fullscreen,
            drawerOpen = drawer,
            onFullscreen = workspace::setFullscreen,
            navigation = SessionNavigation(
                count = shells.size,
                add = add,
                choose = open,
                step = { delta ->
                    val index = shells.indexOfFirst { it.id == remote.id }
                    if (index >= 0) shells.getOrNull(index + delta)?.let { switch(host, it) }
                },
                rename = { editing = true },
                open = open,
                context = "Ghost Link · ${host.label}",
                debugAction = TerminalMenuAction(if (debug) "Hide connection details" else "Show connection details") {
                    scope.launch(terminalIo) {
                        graph.feedback.perform { graph.config.set("link.debug", (!debug).toString()) }
                    }
                },
                statusBar = { ConnectionBar(session, debug, attempts, recovery) },
                readHistory = { privateMode ->
                    scope.launch(terminalIo) {
                        graph.feedback.perform {
                            if (privateMode) vault.privateMode(remote.id, true)
                            session.freezeHistory()
                        }
                    }
                },
            ),
            onClose = { show(null) },
            onNewSession = add,
            onCopy = { window.copy("Terminal", it, true) },
            onPaste = window.clip,
            onOpenLink = window.openInBrowser,
            onSystemBars = window.systemBars,
            feedback = graph.feedback,
            dictationEngines = graph.dictationEngines,
            dictationStore = graph.dictationStore,
            recorder = graph.recorder,
            config = graph.config,
        )
        if (!drawer) EdgeSwipe(open)
    }
    if (drawer) {
        CheckShortcuts(hosts, remotes.filterNot { it.id == remote.id }, onPruned)
        RemoteSwitcher(hosts, remotes, remote, ::switch,
            create = { drawer = false; creating = it }, detach = { show(null) },
            dismiss = { drawer = false })
    }
    if (editing) RenameRemote(remote, { editing = false }) { renamed ->
        editing = false
        change {
            vault.rename(renamed)
            attachment.copy(remote = renamed)
        }
    }
    creating?.let { target ->
        NewShellDialog(target, remotes.count { it.host == target.id }, { creating = null }) { shell ->
            creating = null
            change {
                vault.remember(shell)
                Attach(target, shell, true, null)
            }
        }
    }
}
