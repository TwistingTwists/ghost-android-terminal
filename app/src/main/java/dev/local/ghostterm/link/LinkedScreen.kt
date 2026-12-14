package dev.local.ghostterm.link

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.input.PasteCapabilities
import dev.local.ghostterm.reader.Reading
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.reader.writes
import dev.local.ghostterm.ui.input.rememberPasteController
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalMenuAction
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.workspace.FocusTerminal
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceNavigation
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LinkedScreen(
    attachment: Attach, window: WorkspaceWindow, workspace: Workspace, vault: Vault,
    hosts: List<Host>, remotes: List<Remote>, local: () -> Unit, onPruned: () -> Unit, show: (Attach?) -> Unit,
) {
    // Fullscreen belongs to the linked workspace. Only the connection subtree follows the shell ID.
    val fullscreen = rememberSaveable { mutableStateOf(false) }
    key(attachment.remote.id) {
        LinkedAttachment(attachment, window, workspace, vault, fullscreen, hosts, remotes, local, onPruned, show)
    }
}

@Composable
private fun LinkedAttachment(
    attachment: Attach, window: WorkspaceWindow, workspace: Workspace, vault: Vault, fullscreen: MutableState<Boolean>,
    hosts: List<Host>, remotes: List<Remote>, local: () -> Unit, onPruned: () -> Unit, show: (Attach?) -> Unit,
) {
    val (host, remote, create, cached) = attachment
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
    val cache = androidx.compose.ui.platform.LocalContext.current.cacheDir
    val session = remember(attempt) { RemoteTerminal(resume, lastFrame, cache) }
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
    val pendingCreate = rememberPendingCreate(session, access, host, remote, create, vault)
    val currentCopy by rememberUpdatedState(reading)
    fun leave(destination: () -> Unit) {
        if (reading == null) saveBeforeDetach(session, vault, remote.id, title)
        destination()
    }
    val detach = { leave { show(null) } }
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
    if (!pendingCreate) RememberShortcut(status, holding, vault, remote) { show(null) }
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
    val scope = rememberCoroutineScope()
    val services = LocalTerminalServices.current
    LinkedWorkspace(
        attachment, vault, state, fullscreen, hosts, remotes, online = available,
        detach = detach, local = { destination -> leave { workspace.show(destination); local() } },
        readHistory = { privateMode ->
            scope.launch(terminalIo) {
                services.feedback.perform {
                    if (privateMode) vault.privateMode(remote.id, true)
                    session.freezeHistory()
                }
            }
        },
        show = { next -> if (next.remote.id == remote.id) show(next) else leave { show(next) } },
    ) { navigation, sessions ->
        val reader = reading.takeUnless { stayOnScreen }
        if (navigation.shouldCheckShortcuts(available, reading = reader != null)) {
            CheckShortcuts(hosts, remotes.filterNot { it.id == remote.id }, vault, onPruned)
        }
        if (reader != null) {
            fun returnLive() {
                pinned = false
                previous = null
                session.scroll(0)
                session.history.dismiss()
                keyboard = true
            }
            Reading(reader, state.fontSize, message, { if (live) returnLive() else detach() },
                if (!available || busy) null else ({
                    when {
                        live && unread -> returnLive()
                        live && page != null -> session.history.refresh()
                        live -> returnLive()
                        else -> { retry(manual = true); pinned = false }
                    }
                }), sessions = navigation.drawerButton, store = vault, newOutput = live && unread, onRead = { if (!live) pinned = true })
        } else if (!live && !stayOnScreen) {
            Column(Modifier.safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row {
                    TextButton(onClick = detach) { Text("‹ Ghost Link") }
                    navigation.drawerButton?.let { open -> TextButton(onClick = open) { Text("Sessions") } }
                }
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
                LiveScreen(session, host, remote, title, window, workspace, navigation, sessions, attempt, recovery, tools, paused,
                    if (available && !busy) ({ retry(manual = true) }) else null, detach, keyboard) { keyboard = false }
                RecoveryTools(tools, session, ready, if (navigation.fullscreen) paused else null)
            }
        }
    }
}

@Composable
private fun rememberPendingCreate(
    session: RemoteTerminal, access: LinkAccess, host: Host, remote: Remote, create: Boolean, vault: Vault,
): Boolean {
    // A skipped offline attempt sends nothing. After dispatch a lost acknowledgement
    // is ambiguous, so every subsequent retry must attach to the same ID.
    var pendingCreate by remember { mutableStateOf(create) }
    DisposableEffect(session) {
        vault.begin(remote.id)
        if (access.observeRoute().value != null) {
            session.start(access, host, remote, pendingCreate)
            pendingCreate = false
        } else session.offline()
        onDispose { session.close() }
    }
    return pendingCreate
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
    val feedback = LocalTerminalServices.current.feedback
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
    session: RemoteTerminal, host: Host, remote: Remote, destination: String, window: WorkspaceWindow, workspace: Workspace,
    navigation: WorkspaceNavigation, sessions: SessionNavigation, attempts: Int, recovery: Long, tools: LinkTools,
    paused: String?, reconnect: (() -> Unit)?, detach: () -> Unit,
    keyboard: Boolean, keyboardRequested: () -> Unit,
) {
    val services = LocalTerminalServices.current
    val state by workspace.observe().collectAsStateWithLifecycle()
    val config by services.config.observe().collectAsStateWithLifecycle()
    val ports = CurrentPreview.current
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
    var recordingDialog by remember { mutableStateOf(false) }
    if (recordingDialog) RecordingDialog(window, session) { recordingDialog = false }
    val images by key(session) { session.observeImages().collectAsStateWithLifecycle() }
    val paste = if (images == null) PasteCapabilities.TextOnly else PasteCapabilities.TextAndImages
    FocusTerminal(
        info = TerminalPane(SessionId(remote.id), remote.label, destination = destination),
        session = session,
        pasteController = rememberPasteController(session, paste, images),
        showKeyboardOnOpen = keyboard,
        onKeyboardRequested = keyboardRequested,
        fontSize = state.fontSize,
        onFontSizeChange = workspace::resizeFont,
        workspace = navigation,
        navigation = sessions.copy(
            context = paused ?: sessions.context,
            linkActions = listOfNotNull(
                reconnect?.let { TerminalMenuAction("Reconnect", it) },
                TerminalMenuAction(if (ports.hidden) "Manage preview" else "Preview port") { ports.request(host) },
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
                    services.feedback.perform { services.config.set("link.debug", (!debug).toString()) }
                }
            },
            statusBar = { ConnectionBar(session, debug, attempts, recovery) },
        ),
        onClose = detach,
        onNewSession = sessions.add,
        onCopy = { window.copy("Terminal", it, true) },
        onPaste = window.clip,
        onOpenLink = { uri -> if (!ports.intercept(host, uri)) window.openInBrowser(uri) },
        onSystemBars = window.systemBars,
    )
}
