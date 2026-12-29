package dev.local.ghostterm.ui.link

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.link.Attach
import dev.local.ghostterm.link.CurrentPreview
import dev.local.ghostterm.link.HostTransferEntry
import dev.local.ghostterm.link.HubState
import dev.local.ghostterm.link.LinkWorkspace
import dev.local.ghostterm.link.TransferNotice
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.reader.PageSummary
import dev.local.ghostterm.reader.Reader
import dev.local.ghostterm.reader.ReaderSource
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.input.LocalSharedImages
import dev.local.ghostterm.ui.input.noticeCandidate
import dev.local.ghostterm.ui.notices.NoticeHostBar
import dev.local.ghostterm.ui.terminal.feedbackNoticeCandidate
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private val HubPanelShape = RoundedCornerShape(20.dp)
private val HubRowShape = RoundedCornerShape(16.dp)
private val HubHeaderShape = RoundedCornerShape(25.dp)

@Composable
internal fun Hub(
    window: WorkspaceWindow,
    workspace: Workspace,
    dismiss: () -> Unit,
    invitation: String?,
    consumed: () -> Unit,
    scan: () -> Unit,
    transferEntries: List<HostTransferEntry>,
    transferReceipts: List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>>,
    filesCovered: Boolean,
    isHostActive: (String) -> Boolean,
    openHostFiles: (String) -> Unit,
    openTransfers: () -> Unit,
    lock: @Composable () -> Unit,
) {
    var recordingDialog by remember { mutableStateOf(false) }
    if (recordingDialog) RecordingDialog(window, null) { recordingDialog = false }
    var pairing by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var reading by remember { mutableStateOf<SavedPage?>(null) }
    val links = CurrentLinks.current
    val vault = links.vault
    val hub = links.hub ?: return
    val scope = rememberCoroutineScope()
    val pageLoader = remember(hub, scope, vault) { SingleFlight(scope, vault.io) }
    DisposableEffect(pageLoader) { onDispose { pageLoader.close() } }
    val state = hub.state
    val (hosts, remotes, pages) = state
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    LaunchedEffect(invitation) { if (invitation != null) pairing = true }
    BackHandler(onBack = dismiss)
    if (state.loading) return
    links.connection?.let { a ->
        LinkedScreen(
            connection = a,
            window = window,
            workspace = workspace,
            vault = vault,
            hosts = hosts,
            remotes = remotes,
            local = dismiss,
            onPruned = hub::refresh,
            transfers = transferEntries,
            hiddenFilesHostId = links.filePicker.selectedFilesHostId,
            filesCovered = filesCovered,
            isHostActive = isHostActive,
            onOpenFiles = openHostFiles,
            onOpenTransfers = openTransfers,
            hubFeedback = links.hubFeedback,
            onRenameHost = { host, name -> links.renameHost(host, name, onError = a::reportFeedback) },
            show = links::showAttachment,
        )
        return
    }
    reading?.let { page ->
        val preferences by workspace.observe().collectAsStateWithLifecycle()
        val remote = remotes.find { it.id == page.id }
        val host = hosts.find { it.id == remote?.host }
        Reader(
            source = ReaderSource.SavedHistory(
                saved = page,
                status = "Saved copy",
                store = vault,
                refresh = if (remote == null || host == null) null else ({
                    reading = null
                    links.select(Attach(host, remote, false, page))
                }),
            ),
            font = preferences.fontSize,
            back = { reading = null; hub.refresh() },
        )
        return
    }
    if (pairing) {
        PairHost(invitation, consumed, scan) { links.endPairing(); pairing = false; hub.refresh() }
        return
    }
    CheckShortcuts(hosts, remotes, vault, hub::refresh)
    confirm?.let { (question, act) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(question) },
            confirmButton = { TextButton(onClick = { confirm = null; act() }) { Text("Confirm", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
    Column(Modifier.fillMaxSize().edgeToEdgeScroll().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HubMainContent(
            state = state,
            links = links,
            transferEntries = transferEntries,
            transferReceipts = transferReceipts,
            filesCovered = filesCovered,
            recordingDialog = recordingDialog,
            confirmOpen = confirm != null,
            isHostActive = isHostActive,
            openHostFiles = openHostFiles,
            openTransfers = openTransfers,
            dismiss = dismiss,
            onPair = { pairing = true },
            onOpenRecorder = { recordingDialog = true },
            onConfirm = { question, act -> confirm = question to act },
            onAttach = { host, remote ->
                if (remote.privateHistory || pages.none { it.id == remote.id }) {
                    links.select(Attach(host, remote, false, null))
                } else {
                    pageLoader.launch(
                        onSuccess = { cached -> links.select(Attach(host, remote, false, cached)) },
                        onError = { links.select(Attach(host, remote, false, null)) },
                    ) { io { vault.page(remote.id) } }
                }
            },
            onRead = { summary ->
                pageLoader.launch(
                    onSuccess = { loaded ->
                        if (loaded != null) reading = loaded
                        else {
                            links.hubFeedback.report("Couldn’t open saved copy.")
                            hub.refresh()
                        }
                    },
                    onError = { links.hubFeedback.report("Couldn’t open saved copy.") },
                ) { io { vault.page(summary.id) } }
            },
            lock = lock,
        )
    }
}

@Composable
private fun ColumnScope.HubMainContent(
    state: HubState,
    links: LinkWorkspace,
    transferEntries: List<HostTransferEntry>,
    transferReceipts: List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>>,
    filesCovered: Boolean,
    recordingDialog: Boolean,
    confirmOpen: Boolean,
    isHostActive: (String) -> Boolean,
    openHostFiles: (String) -> Unit,
    openTransfers: () -> Unit,
    dismiss: () -> Unit,
    onPair: () -> Unit,
    onOpenRecorder: () -> Unit,
    onConfirm: (String, () -> Unit) -> Unit,
    onAttach: (Host, Remote) -> Unit,
    onRead: (PageSummary) -> Unit,
    lock: @Composable () -> Unit,
) {
    val (hosts, remotes, pages) = state
    Row(
        Modifier.glass(role = GlassRole.Panel, shape = HubHeaderShape).clip(HubHeaderShape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = dismiss) { Text("‹ Terminal") }
        Spacer(Modifier.weight(1f))
        Button(onClick = onPair) { Text("Pair host") }
    }
    Text("Ghost Link", style = MaterialTheme.typography.headlineMedium)
    var newShellHost by remember { mutableStateOf<Host?>(null) }
    var renamingHostId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(renamingHostId, hosts) {
        if (renamingHostId != null && hosts.none { it.id == renamingHostId }) renamingHostId = null
    }
    HubNoticeBar(
        transferEntries = transferEntries,
        transferReceipts = transferReceipts,
        selectedFilesHostId = links.filePicker.selectedFilesHostId,
        hubFeedback = links.hubFeedback,
        eligible = !filesCovered && !recordingDialog && !confirmOpen && newShellHost == null && renamingHostId == null,
        isHostActive = isHostActive,
        openHostFiles = openHostFiles,
        openTransfers = openTransfers,
    )
    if (hosts.isEmpty()) Text("Pair your Mac or Linux machine to keep a shell running there while you’re away.",
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    HubHostList(
        state = state,
        links = links,
        transferEntries = transferEntries,
        openHostFiles = openHostFiles,
        onNewShell = { newShellHost = it },
        onRenameHost = { renamingHostId = it.id },
        onConfirm = onConfirm,
        onAttach = onAttach,
    )
    newShellHost?.let { target ->
        NewShellDialog(target, remotes.count { it.host == target.id }, { newShellHost = null }) { remote ->
            newShellHost = null
            links.createShell(target, remote)
        }
    }
    renamingHostId?.let { id -> hosts.find { it.id == id } }?.let { target ->
        RenameDeviceDialog(
            host = target,
            dismiss = { renamingHostId = null },
            save = { renamed ->
                renamingHostId = null
                links.renameHost(target, renamed)
            },
            clear = {
                renamingHostId = null
                links.renameHost(target, null)
            },
        )
    }
    HorizontalDivider()
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Panel, shape = HubRowShape),
        shape = HubRowShape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onOpenRecorder) { Text("Connection recorder") }
        }
    }
    lock()
    HorizontalDivider()
    SavedHistorySection(
        pages = pages,
        onClear = { onConfirm("Clear all saved terminal history?", links::clearHistory) },
        onRead = onRead,
    )
}

@Composable
private fun HubNoticeBar(
    transferEntries: List<HostTransferEntry>,
    transferReceipts: List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>>,
    selectedFilesHostId: String?,
    hubFeedback: Feedback,
    eligible: Boolean,
    isHostActive: (String) -> Boolean,
    openHostFiles: (String) -> Unit,
    openTransfers: () -> Unit,
) {
    val shares = LocalSharedImages.current
    val sharedReceipt = shares?.observeNotice()?.collectAsStateWithLifecycle()?.value
    val shareDialogOpen = shares?.dialogOpen == true
    val hubFeedbackReceipt by hubFeedback.observe().collectAsStateWithLifecycle()
    val liveChipsProvider = remember(transferEntries, openHostFiles, isHostActive) {
        { transferEntries.mapNotNull { transferLiveChip(it, openHostFiles, isHostActive) } }
    }
    val transferNoticeCandidates = transferReceipts
        .filterNot { it.first.host.id == selectedFilesHostId }
        .filter { isHostActive(it.first.host.id) }
        .map { (entry, receipt) -> toTransferNoticeCandidate(entry.host, entry.transfer, receipt, openHostFiles) }
    val hubReceipts = remember(transferNoticeCandidates, hubFeedback, hubFeedbackReceipt, shares, sharedReceipt) {
        buildList(transferNoticeCandidates.size + 2) {
            addAll(transferNoticeCandidates)
            hubFeedbackReceipt?.let { add(feedbackNoticeCandidate(hubFeedback, it)) }
            shares?.noticeCandidate(sharedReceipt)?.let(::add)
        }
    }
    NoticeHostBar(
        liveChipsProvider = liveChipsProvider,
        receipts = hubReceipts,
        eligible = eligible && !shareDialogOpen,
        onOpenTransfers = openTransfers,
    )
}

@Composable
private fun HubHostList(
    state: HubState,
    links: LinkWorkspace,
    transferEntries: List<HostTransferEntry>,
    openHostFiles: (String) -> Unit,
    onNewShell: (Host) -> Unit,
    onRenameHost: (Host) -> Unit,
    onConfirm: (String, () -> Unit) -> Unit,
    onAttach: (Host, Remote) -> Unit,
) {
    val (hosts, remotes) = state
    hosts.forEach { host ->
        val incomingCount = transferEntries.find { it.host.id == host.id }?.transfer?.incomingCount ?: 0
        HostCard(
            host = host,
            sessions = remotes.filter { it.host == host.id },
            incomingCount = incomingCount,
            openFiles = { openHostFiles(host.id) },
            onNewShell = { onNewShell(host) },
            onRename = { onRenameHost(host) },
            connect = { remote -> onAttach(host, remote) },
            recover = links::recoverShell,
            forget = {
                onConfirm("Forget this host and its saved copies? Remote shells keep running.") {
                    links.forget(host)
                }
            },
            end = { remote ->
                onConfirm("Terminate ${remote.label} on ${host.label}?") { links.terminateShell(host, remote) }
            },
            remove = { remote ->
                onConfirm("Remove this shortcut and its saved copy?") { links.removeShortcut(remote) }
            },
        )
    }
}

@Composable
private fun SavedHistorySection(pages: List<PageSummary>, onClear: () -> Unit, onRead: (PageSummary) -> Unit) {
    val dateFormat = remember(Locale.getDefault()) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Saved history", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        if (pages.isNotEmpty()) TextButton(onClick = onClear) { Text("Clear all") }
    }
    Text("Encrypted here · removed after 7 days without use · 32 MB total", style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (pages.isEmpty()) Text("Open Local history in a terminal to save a reading copy.")
    pages.forEach { page ->
        Surface(
            modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Panel, shape = HubRowShape),
            shape = HubRowShape,
            color = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            ListItem(
                headlineContent = { Text(page.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text(dateFormat.format(Date(page.time))) },
                trailingContent = { TextButton(onClick = { onRead(page) }) { Text("Read") } },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )
        }
    }
}

@Composable
private fun HostCard(host: Host, sessions: List<Remote>, incomingCount: Int, openFiles: () -> Unit, onNewShell: () -> Unit, onRename: () -> Unit, connect: (Remote) -> Unit,
    recover: (Remote) -> Unit, forget: () -> Unit, end: (Remote) -> Unit, remove: (Remote) -> Unit) {
    val discovery = rememberDiscovery(host, sessions)
    val preview = CurrentPreview.current
    val subtitle = if (host.hasLocalName && host.defaultLabel != host.label && !host.id.startsWith(host.defaultLabel)) {
        "${host.defaultLabel} · ${host.id.take(16)}"
    } else {
        host.id.take(16)
    }
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Panel, shape = HubPanelShape),
        shape = HubPanelShape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(host.label, style = MaterialTheme.typography.titleLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            sessions.forEach { remote ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(remote.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { connect(remote) }) { Text("Attach") }
                    var menu by remember(remote.id) { mutableStateOf(false) }
                    Box {
                        TextButton(onClick = { menu = true }) { Text("More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Remove shortcut") }, onClick = { menu = false; remove(remote) })
                            DropdownMenuItem(text = { Text("Terminate shell") }, onClick = { menu = false; end(remote) })
                        }
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.surfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onNewShell) { Text("+ New shell") }
                HostFilesButton(host, incomingCount = incomingCount, onOpen = openFiles)
                TextButton(onClick = { preview.request(host) }) {
                    Text("Tunnels")
                }
                TextButton(enabled = !discovery.loading, onClick = discovery.search) {
                    Text(if (discovery.loading) "Checking…" else "Find running shells")
                }
                if (discovery.hasResults) TextButton(onClick = discovery.hide) { Text("Hide") }
                TextButton(onClick = onRename) { Text("Rename") }
                TextButton(onClick = forget) { Text("Forget host") }
            }
            DiscoveryResults(host, sessions, discovery, recover)
        }
    }
}
