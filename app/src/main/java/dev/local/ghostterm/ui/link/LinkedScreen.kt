package dev.local.ghostterm.ui.link

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.link.Attach
import dev.local.ghostterm.link.CurrentPreview
import dev.local.ghostterm.link.DraftState
import dev.local.ghostterm.link.HostTransferEntry
import dev.local.ghostterm.link.LinkConnection
import dev.local.ghostterm.link.LinkGapNotice
import dev.local.ghostterm.link.LinkTools
import dev.local.ghostterm.link.LinkedView
import dev.local.ghostterm.link.PathWarning
import dev.local.ghostterm.link.RecoveryTools
import dev.local.ghostterm.link.RemoteTerminal
import dev.local.ghostterm.link.Vault
import dev.local.ghostterm.link.intercept
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.perform
import dev.local.ghostterm.link.resolveLinkedView
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.reader.Reader
import dev.local.ghostterm.reader.ReaderSource
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.notices.LiveChip
import dev.local.ghostterm.ui.notices.NoticeAction
import dev.local.ghostterm.ui.notices.NoticeCandidate
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.terminal.TerminalMenuAction
import dev.local.ghostterm.ui.terminal.TerminalPane
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass
import dev.local.ghostterm.ui.workspace.AboutScreen
import dev.local.ghostterm.ui.workspace.FocusTerminal
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceNavigation
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val DisconnectedShape = RoundedCornerShape(20.dp)

@Composable
internal fun LinkedScreen(
    connection: LinkConnection, window: WorkspaceWindow, workspace: Workspace, vault: Vault,
    hosts: List<Host>, remotes: List<Remote>, local: () -> Unit, onPruned: () -> Unit,
    transfers: List<HostTransferEntry> = emptyList(),
    hiddenFilesHostId: String? = null,
    filesCovered: Boolean = false,
    isHostActive: (String) -> Boolean = { true },
    onOpenFiles: ((String) -> Unit)? = null,
    onOpenTransfers: (() -> Unit)? = null,
    hubFeedback: Feedback? = null,
    onRenameHost: (Host, String?) -> Unit = { _, _ -> },
    show: (Attach?) -> Unit,
) {
    // Fullscreen belongs to the linked workspace. Only the connection subtree follows the shell ID.
    val fullscreen = rememberSaveable { mutableStateOf(false) }
    key(connection) {
        LinkedAttachment(
            connection, window, workspace, vault, fullscreen, hosts, remotes, local, onPruned,
            transfers, hiddenFilesHostId, filesCovered, isHostActive, onOpenFiles, onOpenTransfers,
            hubFeedback, onRenameHost, show,
        )
    }
}

@Composable
private fun LinkedAttachment(
    connection: LinkConnection, window: WorkspaceWindow, workspace: Workspace, vault: Vault, fullscreen: MutableState<Boolean>,
    hosts: List<Host>, remotes: List<Remote>, local: () -> Unit, onPruned: () -> Unit,
    transfers: List<HostTransferEntry>,
    hiddenFilesHostId: String?,
    filesCovered: Boolean,
    isHostActive: (String) -> Boolean,
    onOpenFiles: ((String) -> Unit)?,
    onOpenTransfers: (() -> Unit)?,
    hubFeedback: Feedback?,
    onRenameHost: (Host, String?) -> Unit,
    show: (Attach?) -> Unit,
) {
    val attachment = connection.attachment
    val (host, remote) = attachment
    val attempt = connection.attempt
    val pinned = connection.pinned
    val state by workspace.observe().collectAsStateWithLifecycle()
    val tools = remember { LinkTools() }
    val session = connection.session
    val unread by key(session) { session.observeUnread().collectAsStateWithLifecycle() }
    val status by key(session) { session.observe().collectAsStateWithLifecycle() }
    val pathWarning by key(session) { session.observePathWarning().collectAsStateWithLifecycle() }
    val page by key(session) { session.history.observe().collectAsStateWithLifecycle() }
    val title by rememberUpdatedState("${remote.label} · ${host.label}")
    var keyboard by remember { mutableStateOf(true) }
    val busy = status == LinkStatus.Connecting
    val reading = remember(connection, session, page, status, pinned, title) { connection.reading() }
    val view = resolveLinkedView(
        status = status,
        unread = unread,
        attempt = attempt,
        pinned = pinned,
        keepReading = session.keepReading,
        hasFrame = session.frame.value.rows.isNotEmpty(),
        hasLivePage = page != null,
        reading = reading,
        pathWarning = pathWarning,
    )
    LifecycleStartEffect(connection) {
        connection.visible(true)
        onStopOrDispose { connection.visible(false) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (reading == null) saveBeforeDetach(session, vault, remote.id, title)
    }
    fun leave(destination: () -> Unit) {
        if (reading == null) saveBeforeDetach(session, vault, remote.id, title)
        destination()
    }
    val detach = { leave { show(null) } }
    RememberShortcut(status, view.holding, vault, remote, connection::reportFeedback, hubFeedback) { show(null) }
    var confirmDetach by rememberSaveable { mutableStateOf(false) }
    BackHandler {
        if (view is LinkedView.Live) confirmDetach = true else detach()
    }
    if (confirmDetach) {
        AlertDialog(
            onDismissRequest = { confirmDetach = false },
            title = { Text("Detach from ${remote.label}?") },
            text = { Text("The shell will keep running on ${host.label}.") },
            confirmButton = { TextButton(onClick = detach) { Text("Detach") } },
            dismissButton = { TextButton(onClick = { confirmDetach = false }) { Text("Stay") } },
        )
    }
    (view as? LinkedView.Live)?.recoveryCopy?.let { SaveRecoveryCopy(vault, it) }
    val scope = rememberCoroutineScope()
    LinkedWorkspace(
        attachment, vault, state, fullscreen, hosts, remotes,
        onError = { connection.reportFeedback(it) },
        detach = detach, local = { destination -> leave { workspace.show(destination); local() } },
        readHistory = { privateMode ->
            scope.launch(vault.io) {
                connection.perform {
                    if (privateMode) vault.privateMode(remote.id, true)
                    session.freezeHistory()
                }
            }
        },
        show = { next -> if (next.remote.id == remote.id) show(next) else leave { show(next) } },
        onRenameHost = onRenameHost,
        about = { AboutScreen(state, workspace, window.appVersion) },
    ) { navigation, sessions ->
        if (navigation.sessionsVisible(reading = view is LinkedView.Reading)) {
            CheckShortcuts(hosts, remotes.filterNot { it.id == remote.id }, vault, onPruned)
        }
        when (view) {
            is LinkedView.Reading -> {
                fun returnLive() {
                    connection.returnLive()
                    keyboard = true
                }
                Reader(
                    source = ReaderSource.SavedHistory(
                        saved = view.page,
                        status = view.message,
                        store = vault,
                        refresh = if (busy) null else ({
                            when {
                                view.newOutput -> returnLive()
                                view.live && view.hasLivePage -> session.history.refresh()
                                view.live -> returnLive()
                                else -> { connection.retry(session, resumeLive = true) }
                            }
                        }),
                        sessions = navigation.drawerButton,
                        onRead = { if (!view.live) connection.pin() },
                        newOutput = view.newOutput,
                    ),
                    font = state.fontSize,
                    back = { if (view.live) returnLive() else detach() },
                    backEnabled = !navigation.covered,
                )
            }
            is LinkedView.Disconnected -> LinkedDisconnected(
                view = view, title = title, connection = connection, session = session,
                detach = detach, drawerButton = navigation.drawerButton,
            )
            is LinkedView.Live -> {
                val keyboardVisible by rememberUpdatedState(WindowInsets.ime.getBottom(LocalDensity.current) > 0)
                DisposableEffect(Unit) { onDispose { keyboard = keyboardVisible } }
                val onRetry: (() -> Unit)? = remember(connection, session, busy) {
                    if (!busy) ({ connection.retry(session) }) else null
                }
                val connectionChip = remember(view, onRetry) {
                    linkedConnectionChip(view, onRetry = onRetry)
                }
                Box(Modifier.fillMaxSize()) {
                    LiveScreen(
                        connection, title, window, workspace, navigation, sessions, tools, view.paused,
                        connectionChip, onRetry, transfers, hiddenFilesHostId, filesCovered,
                        confirmDetach, isHostActive, onOpenFiles, onOpenTransfers, detach, keyboard,
                    ) { keyboard = false }
                    RecoveryTools(tools, session, view.paused == null)
                }
            }
        }
    }
}

@Composable
private fun LinkedDisconnected(
    view: LinkedView.Disconnected,
    title: String,
    connection: LinkConnection,
    session: RemoteTerminal,
    detach: () -> Unit,
    drawerButton: (() -> Unit)?,
) {
    Column(
        Modifier.fillMaxSize().edgeToEdgeScroll().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Panel, shape = DisconnectedShape),
            shape = DisconnectedShape,
            color = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row {
                    TextButton(onClick = detach) { Text("‹ Ghost Link") }
                    drawerButton?.let { open -> TextButton(onClick = open) { Text("Sessions") } }
                }
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(view.message)
                if (view.canRetry) Button(onClick = { connection.retry(session) }) { Text("Retry now") }
            }
        }
    }
}

@Composable
private fun SaveRecoveryCopy(vault: Vault, saved: SavedPage) {
    DisposableEffect(saved) {
        vault.checkpoint(saved)
        onDispose {}
    }
}

@Composable
private fun RememberShortcut(
    status: LinkStatus,
    holding: Boolean,
    vault: Vault,
    remote: Remote,
    onSaveError: (String) -> Unit,
    hubFeedback: Feedback?,
    onEnd: () -> Unit,
) {
    LaunchedEffect(status, holding) {
        when {
            status == LinkStatus.Live || status.retry -> try {
                withContext(vault.io) { vault.resume(remote.id, holding) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onSaveError(error.message ?: "Couldn’t save this shell for next time.")
            }
            status == LinkStatus.Ended || status == LinkStatus.Unavailable -> {
                try {
                    withContext(vault.io) { vault.removeShortcuts(listOf(remote)) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val msg = error.message ?: "Couldn’t remove the ended shell."
                    if (hubFeedback != null) hubFeedback.report(msg) else onSaveError(msg)
                }
                onEnd()
            }
            status != LinkStatus.Connecting -> withContext(vault.io) { vault.resume(null) }
        }
    }
}

private fun saveBeforeDetach(session: RemoteTerminal, vault: Vault, id: String, title: String) {
    if (vault.isPrivate(id)) return
    val time = System.currentTimeMillis()
    session.detachCopy()?.let { copy ->
        vault.checkpoint(SavedPage(id, title, time, copy))
    }
}

@Composable
private fun LiveScreen(
    connection: LinkConnection, destination: String, window: WorkspaceWindow, workspace: Workspace,
    navigation: WorkspaceNavigation, sessions: SessionNavigation, tools: LinkTools,
    paused: String?, connectionChip: LiveChip?, reconnect: (() -> Unit)?,
    transfers: List<HostTransferEntry>, hiddenFilesHostId: String?, filesCovered: Boolean,
    confirmDetach: Boolean, isHostActive: (String) -> Boolean, onOpenFiles: ((String) -> Unit)?,
    onOpenTransfers: (() -> Unit)?, detach: () -> Unit, keyboard: Boolean, keyboardRequested: () -> Unit,
) {
    val session = connection.session
    val (host, remote) = connection.attachment
    val services = LocalTerminalServices.current
    val state by workspace.observe().collectAsStateWithLifecycle()
    val config by services.config.observe().collectAsStateWithLifecycle()
    val ports = CurrentPreview.current
    val debug = config.config.linkDebug
    val adaptiveRecovery = config.config.linkAdaptiveRecovery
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
    val gapReceipt by connection.observeGap().collectAsStateWithLifecycle()
    val gapCandidate = remember(gapReceipt, host.id, connection) {
        linkGapCandidate(gapReceipt, host.id, connection)
    }
    val transferReceipts = collectTransferReceipts(transfers)
    val transferNoticeCandidates = remember(transferReceipts, hiddenFilesHostId, onOpenFiles, isHostActive) {
        transferReceipts
            .filterNot { it.first.host.id == hiddenFilesHostId }
            .filter { isHostActive(it.first.host.id) }
            .map { (entry, receipt) ->
                toTransferNoticeCandidate(entry.host, entry.transfer, receipt, onOpenFiles)
            }
    }
    // Defer reading entry.transfer.state into TerminalNotices so byte progress ticks never
    // recompose LiveScreen, FocusTerminal, AndroidView, or TerminalShortcutBar.
    val resolveLiveChips = remember(connectionChip, transfers, onOpenFiles, isHostActive) {
        {
            buildList {
                connectionChip?.let(::add)
                transfers.forEach { entry ->
                    transferLiveChip(entry, onOpenFiles, isHostActive)?.let(::add)
                }
            }
        }
    }
    val combinedNotices = remember(gapCandidate, transferNoticeCandidates) {
        buildList {
            gapCandidate?.let(::add)
            addAll(transferNoticeCandidates)
        }
    }
    val openTransfersAction = onOpenTransfers
    val previewOpen = ports.current != null
    val draftOpen = tools.state is DraftState.Editing
    FocusTerminal(
        info = TerminalPane(SessionId(remote.id), remote.label, destination = destination),
        binding = connection.bind(services, images),
        showKeyboardOnOpen = keyboard,
        onKeyboardRequested = keyboardRequested,
        fontSize = state.fontSize,
        onFontSizeChange = workspace::resizeFont,
        workspace = navigation,
        navigation = sessions.copy(
            context = sessions.context,
            linkActions = listOfNotNull(
                reconnect?.let { TerminalMenuAction("Reconnect", it) },
                onOpenFiles?.let { open -> TerminalMenuAction("Files") { open(host.id) } },
                TerminalMenuAction("Tunnels") { ports.request(host) },
                TerminalMenuAction("Connection recorder") { recordingDialog = true },
                TerminalMenuAction(
                    if (adaptiveRecovery) "Disable adaptive recovery" else "Enable adaptive recovery",
                ) {
                    scope.launch(services.dispatchers.io) {
                        connection.perform {
                            services.config.set("link.adaptiveRecovery", (!adaptiveRecovery).toString())
                        }
                    }
                },
                TerminalMenuAction("Draft command") { tools.open() },
                TerminalMenuAction(if (previewing) "Disable typing preview" else "Enable typing preview") {
                    session.typing().toggle()
                },
            ),
            inputPaused = paused != null,
            displayFrame = { frame -> preview?.takeIf { it.base === frame }?.display ?: frame },
            debugAction = TerminalMenuAction(if (debug) "Hide connection details" else "Show connection details") {
                scope.launch(services.dispatchers.io) {
                    connection.perform { services.config.set("link.debug", (!debug).toString()) }
                }
            },
            statusBar = { ConnectionBar(session, debug, connection.attempt, connection.recovery) },
        ),
        onClose = detach,
        onNewSession = sessions.add,
        onCopy = { window.copy("Terminal", it, true) },
        onPaste = window.clip,
        onOpenLink = { uri -> if (!ports.intercept(host, uri)) window.openInBrowser(uri) },
        onSystemBars = window.systemBars,
        liveChipsProvider = resolveLiveChips,
        notices = combinedNotices,
        noticeCovered = confirmDetach || recordingDialog || previewOpen || draftOpen || filesCovered || sessions.modalCovered,
        reserveTopEnd = tools.state is DraftState.Ready,
        onOpenTransfers = openTransfersAction,
    )
}

internal fun linkGapCandidate(
    receipt: NoticeReceipt<LinkGapNotice>?,
    hostId: String,
    connection: LinkConnection,
): NoticeCandidate? {
    receipt ?: return null
    val (text, detail) = linkGapCopy(receipt.value)
    return NoticeCandidate(
        id = receipt.id,
        admittedAtMs = receipt.admittedAtMs,
        source = NoticeSourceOrder.GAP,
        hostId = hostId,
        text = text,
        detail = detail,
        tone = NoticeTone.Warning,
        omitted = receipt.omitted,
        dismiss = { connection.dismissGap(receipt.id) },
        present = connection::presentGap,
        hide = connection::hideGap,
    )
}

private fun linkGapCopy(notice: LinkGapNotice): Pair<String, String> = when {
    notice.cursorLost && notice.truncated ->
        "Output gap · cursor lost & truncated" to "Earlier output may be missing"
    notice.cursorLost ->
        "Earlier output may be missing" to "Cursor expired or session changed"
    else ->
        "History truncated" to "Earlier output may be missing"
}

/**
 * Projects [LinkedView] onto a shared [LiveChip] for the live terminal surface.
 *
 * - Returns `null` when healthy, disconnected without a retained frame (the dedicated
 *   [LinkedView.Disconnected] screen stays authoritative), or pinned in [LinkedView.Reading]
 *   (Reader retains its own recovery UI and unread indicator; [onResume] is reserved for
 *   live-return actions on Reader surfaces).
 * - Uses a simple reconnect label without exposing the connection-wide attempt counter.
 */
internal fun linkedConnectionChip(
    view: LinkedView,
    onRetry: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
): LiveChip? {
    if (view !is LinkedView.Live) return null
    val paused = view.paused
    if (paused != null) {
        val initialConnect = view.message == LinkStatus.Connecting.message
        val text = if (initialConnect) LinkStatus.Connecting.message else paused
        val retry = if (initialConnect) null else onRetry
        return LiveChip(
            key = if (initialConnect) "link-connecting" else "link-reconnecting",
            text = text,
            progress = null,
            tone = if (retry == null) NoticeTone.Progress else NoticeTone.Warning,
            action = retry?.let { NoticeAction("Retry", it) },
            source = NoticeSourceOrder.CONNECTION,
        )
    }
    return when (view.pathWarning) {
        PathWarning.None -> null
        PathWarning.SlowReply -> LiveChip(
            key = "link-path-slow",
            text = "Slow reply",
            progress = null,
            tone = NoticeTone.Progress,
            source = NoticeSourceOrder.CONNECTION,
        )
        PathWarning.Stalled -> LiveChip(
            key = "link-path-stalled",
            text = "Recovering path",
            progress = null,
            tone = NoticeTone.Warning,
            source = NoticeSourceOrder.CONNECTION,
        )
    }
}
