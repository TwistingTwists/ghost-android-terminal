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
import dev.local.ghostterm.core.input.PasteCapabilities
import dev.local.ghostterm.ui.input.rememberPasteController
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
    val recorder = access.recorder
    val route by access.observeRoute().collectAsStateWithLifecycle()
    val available = route != null
    var foreground by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var previous by remember { mutableStateOf(cached) }
    var pinned by remember { mutableStateOf(attachment.reading) }
    val state by workspace.observe().collectAsStateWithLifecycle()
    val resume = remember { ResumeScreen() }
    DisposableEffect(resume) {
        onDispose {
            recorder.event(LinkEvent.Detached)
            resume.close()
        }
    }
    val tools = remember { LinkTools() }
    var lastFrame by remember { mutableStateOf<dev.local.ghostterm.core.Frame?>(null) }
    val session = remember(attempt) { RemoteTerminal(resume, lastFrame) }
    val slow by key(session) { session.observeSlow().collectAsStateWithLifecycle() }
    val scroll by key(session) { session.observeScroll().collectAsStateWithLifecycle() }
    LaunchedEffect(scroll) { if (scroll) pinned = true }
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
        recorder.event(LinkEvent.Foreground)
        onStopOrDispose { foreground = false }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        recorder.event(LinkEvent.Background)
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
    fun retry(manual: Boolean) {
        if (manual) recorder.event(LinkEvent.ManualRetry)
        if (live) session.offline()
        lastFrame = session.frame.value.takeIf { it.rows.isNotEmpty() }
        previous = currentCopy ?: session.history.observe().value?.let { SavedPage(remote.id, title, System.currentTimeMillis(), it) }
        pinned = pinned || session.keepReading
        attempt++
    }
    val recovery = LinkRecovery(session, recorder, status, slow, available, foreground,
        onLive = { if (!pinned) previous = null }, onRetry = { retry(manual = false) })
    val ready = inputReady(status, available, slow)
    val holding = pinned || session.keepReading || (live && page != null)
    RememberShortcut(status, holding, vault, remote) { show(null) }
    BackHandler(onBack = detach)
    val message = when {
        !available && (!live || slow) -> "Offline · waiting for network"
        live && pinned -> "Reconnected · reading saved copy"
        live -> "Local history"
        busy && attempt > 0 -> "Reconnecting…"
        status.retry -> "Reconnecting…"
        else -> status.message
    }
    val recovering = !live && (status.retry || busy) && session.frame.value.rows.isNotEmpty()
    val stayOnScreen = recovering && !pinned && !session.keepReading
    if (stayOnScreen && reading != null) SaveRecoveryCopy(vault, reading)
    if (reading != null && !stayOnScreen) {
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
                    else -> { retry(manual = true); pinned = false }
                }
            }), sessions = detach, newOutput = live && unread, onRead = { if (!live) pinned = true })
    } else if (!live && !stayOnScreen) {
        Column(Modifier.safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = detach) { Text("‹ Ghost Link") }
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(message)
            if (!busy && available && status != LinkStatus.Ended) Button(onClick = { retry(manual = true) }) { Text("Retry now") }
        }
    } else {
        val keyboardVisible by rememberUpdatedState(WindowInsets.ime.getBottom(LocalDensity.current) > 0)
        DisposableEffect(Unit) { onDispose { keyboard = keyboardVisible } }
        val paused = when {
            ready -> null
            !available -> "Offline · input paused"
            else -> "Reconnecting…"
        }
        Box(Modifier.fillMaxSize()) {
            LiveScreen(session, attachment, window, workspace, hosts, remotes, attempt, recovery, tools, paused,
                if (available && !busy) ({ retry(manual = true) }) else null, { next ->
                    if (next?.remote?.id != remote.id) saveBeforeDetach(session, vault, remote.id, title)
                    show(next)
                }, onPruned, keyboard) { keyboard = false }
            RecoveryTools(tools, session, ready, if (state.fullscreen) paused else null)
        }
    }
}

@Composable
private fun LinkRecovery(
    session: RemoteTerminal, recorder: LinkRecorder, status: LinkStatus, slow: Boolean,
    available: Boolean, foreground: Boolean, onLive: () -> Unit, onRetry: () -> Unit,
): Long {
    val live = status == LinkStatus.Live
    val backoff = remember { LinkRetry() }
    var droppedAt by remember { mutableLongStateOf(0L) }
    var recovery by remember { mutableLongStateOf(0L) }
    val currentLive by rememberUpdatedState(onLive)
    val currentRetry by rememberUpdatedState(onRetry)
    val canRetry by rememberUpdatedState(available && foreground)
    LaunchedEffect(session, live, slow) {
        if (live) backoff.healthChanged(SystemClock.elapsedRealtime(), slow)
    }
    // One timer per failed attachment. Route callbacks and lifecycle changes
    // can release a pending retry, but cannot restart its clock.
    LaunchedEffect(status, session) {
        val now = SystemClock.elapsedRealtime()
        if (live) {
            if (droppedAt != 0L) {
                recovery = now - droppedAt
                droppedAt = 0L
            }
            currentLive()
        } else if (status.retry) {
            if (droppedAt == 0L) droppedAt = now
            val wait = if (status == LinkStatus.Offline) 0L else backoff.disconnected(now)
            recorder.retry(wait)
            delay(wait)
            snapshotFlow { canRetry }.first { it }
            currentRetry()
        }
    }
    val ready = inputReady(status, available, slow)
    LaunchedEffect(ready) {
        recorder.event(if (ready) LinkEvent.InputResumed else LinkEvent.InputPaused)
    }
    return recovery
}

@Composable
private fun SaveRecoveryCopy(vault: Vault, saved: SavedPage) {
    DisposableEffect(saved) {
        if (!vault.isPrivate(saved.id)) writes.launch {
            runCatching { vault.save(saved.id, saved.title, saved.page, saved.time) }
        }
        onDispose {}
    }
}

@Composable
private fun RememberShortcut(status: LinkStatus, holding: Boolean, vault: Vault, remote: Remote, onEnd: () -> Unit) {
    val feedback = LocalContext.current.terminalGraph.feedback
    LaunchedEffect(status, holding) {
        when {
            status == LinkStatus.Live || status.retry -> feedback.perform("Couldn’t save this shell for next time.") {
                withContext(terminalIo) { vault.resume(remote.id, holding) }
            }
            status == LinkStatus.Ended || status == LinkStatus.Unavailable -> {
                feedback.perform("Couldn’t remove the ended shell.") {
                    withContext(terminalIo) { vault.removeShortcuts(listOf(remote)) }
                }
                onEnd()
            }
            status != LinkStatus.Connecting -> vault.resume(null)
        }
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
    hosts: List<Host>, remotes: List<Remote>, attempts: Int, recovery: Long, tools: LinkTools,
    paused: String?, reconnect: (() -> Unit)?, show: (Attach?) -> Unit,
    onPruned: () -> Unit, keyboard: Boolean, keyboardRequested: () -> Unit,
) {
    val (host, remote) = attachment

    val graph = LocalContext.current.terminalGraph
    val vault = Library.vault(LocalContext.current)
    val state by workspace.observe().collectAsStateWithLifecycle()
    val config by graph.config.observe().collectAsStateWithLifecycle()
    val debug = config.config.linkDebug
    val previewing by key(session) { session.typing().observeEnabled().collectAsStateWithLifecycle() }
    val preview by key(session) { session.typing().observePaint().collectAsStateWithLifecycle() }
    LaunchedEffect(preview) {
        if (preview != null) {
            delay(1200)
            session.typing().clear()
        }
    }
    val scope = rememberCoroutineScope()
    var drawer by remember { mutableStateOf(false) }
    var recordingDialog by remember { mutableStateOf(false) }
    if (recordingDialog) RecordingDialog(window, session) { recordingDialog = false }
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
    val images by key(session) { session.observeImages().collectAsStateWithLifecycle() }
    val paste = if (images == null) PasteCapabilities.TextOnly else PasteCapabilities.TextAndImages
    Box(Modifier.fillMaxSize()) {
        FocusTerminal(
            info = TerminalPane(SessionId(remote.id), remote.label),
            session = session,
            pasteController = rememberPasteController(session, paste, images),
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
                context = paused ?: "Ghost Link · ${host.label}",
                linkActions = listOfNotNull(
                    reconnect?.let { TerminalMenuAction("Reconnect", it) },
                    TerminalMenuAction("Connection recorder") { recordingDialog = true },
                    TerminalMenuAction("Draft command") { tools.editing = true },
                    TerminalMenuAction(if (previewing) "Disable typing preview" else "Enable typing preview") {
                        session.typing().toggle()
                    },
                ),
                inputPaused = paused != null,
                displayFrame = { frame -> preview?.takeIf { it.base === frame }?.display ?: frame },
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
