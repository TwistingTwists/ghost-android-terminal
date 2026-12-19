package dev.local.ghostterm.link

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.DecodeHintType
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanOptions
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.reader.Reader
import dev.local.ghostterm.reader.ReaderSource
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.input.LocalSharedImages
import dev.local.ghostterm.ui.input.noticeCandidate
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.notices.NoticeHostBar
import dev.local.ghostterm.ui.terminal.feedbackNoticeCandidate
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class Attach(val host: Host, val remote: Remote, val create: Boolean, val cached: SavedPage?, val reading: Boolean = false)

private data class HubSnapshot(
    val hosts: List<Host>,
    val remotes: List<Remote>,
    val pages: List<SavedPage>,
    val restored: Attach?,
    val error: String?,
)

@Composable
internal fun Hub(
    window: WorkspaceWindow, workspace: Workspace, dismiss: () -> Unit,
    invitation: String?, consumed: () -> Unit, scan: () -> Unit, lock: @Composable () -> Unit,
) {
    val access = CurrentAccess.current
    var recordingDialog by remember { mutableStateOf(false) }
    if (recordingDialog) RecordingDialog(window, null) { recordingDialog = false }
    var restoring by remember { mutableStateOf(false) }
    val vault = Library.vault(LocalContext.current)
    var pairing by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var reading by remember { mutableStateOf<SavedPage?>(null) }
    val links = CurrentLinks.current
    var epoch by remember { mutableIntStateOf(0) }
    var hosts by remember { mutableStateOf(emptyList<Host>()) }
    var hostsLoaded by remember { mutableStateOf(false) }
    var remotes by remember { mutableStateOf(emptyList<Remote>()) }
    var pages by remember { mutableStateOf(emptyList<SavedPage>()) }
    var error by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val transferEntries by links.transfersSnapshot.collectAsStateWithLifecycle()
    val transferReceipts = collectTransferReceipts(transferEntries)
    val scope = rememberCoroutineScope()
    fun change(block: () -> Unit) {
        scope.launch {
            runCatching { withContext(terminalIo) { block() } }
                .onFailure { error = it.message ?: "Could not save changes" }
            epoch++
        }
    }
    LaunchedEffect(invitation) { if (invitation != null) pairing = true }
    LaunchedEffect(epoch) {
        val shouldRestore = epoch == 0 && links.connection == null && vault.hasResume()
        restoring = shouldRestore
        val loaded = loadHubSnapshot(vault, shouldRestore, hosts, remotes)
        pages = loaded.pages
        hosts = loaded.hosts
        remotes = loaded.remotes
        if (loaded.error == null) hostsLoaded = true else error = loaded.error
        if (shouldRestore && links.connection == null) {
            if (loaded.restored == null) vault.resume(null) else links.select(loaded.restored)
        }
        restoring = false
    }
    val knownHostIds = remember(hosts) { hosts.mapTo(mutableSetOf()) { it.id } }
    val isHostActive: (String) -> Boolean = { hostId -> !hostsLoaded || hostId in knownHostIds }
    LaunchedEffect(hostsLoaded, knownHostIds) {
        if (hostsLoaded) links.pruneFilesForHosts(true, knownHostIds)
    }
    val openHostFiles: (String) -> Unit = { hostId -> links.openFiles(hostId, hostsLoaded, knownHostIds) }
    val activeTransferIds = activeTransferHostIds(transferEntries, transferReceipts, isHostActive)
    val openTransfers: () -> Unit = {
        if (activeTransferIds.size == 1) openHostFiles(activeTransferIds.single()) else links.openFilesList()
    }
    val filesCovered = links.selectedFilesHostId != null || links.filesListOpen || links.pickerActive
    BackHandler(onBack = dismiss)
    if (restoring) return
    HubFilesOverlay(links, hosts, hostsLoaded, knownHostIds, transferEntries, transferReceipts, openHostFiles)
    links.connection?.let { a ->
        LinkedScreen(
            connection = a,
            window = window,
            workspace = workspace,
            vault = vault,
            hosts = hosts,
            remotes = remotes,
            local = dismiss,
            onPruned = { epoch++ },
            transfers = transferEntries,
            hiddenFilesHostId = links.selectedFilesHostId,
            filesCovered = filesCovered,
            isHostActive = isHostActive,
            onOpenFiles = openHostFiles,
            onOpenTransfers = openTransfers,
            hubFeedback = links.hubFeedback,
        ) { next ->
            if (next == null) vault.resume(null)
            links.select(next)
            epoch++
        }
        return
    }
    reading?.let { page ->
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
            font = 13f,
            back = { reading = null; epoch++ },
        )
        return
    }
    if (pairing) {
        PairHost(invitation, consumed, scan) { links.endPairing(); pairing = false; epoch++ }
        return
    }
    CheckShortcuts(hosts, remotes) { epoch++ }
    confirm?.let { (question, act) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(question) },
            confirmButton = { TextButton(onClick = { confirm = null; act() }) { Text("Confirm", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
    Column(Modifier.fillMaxSize().edgeToEdgeScroll().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HubMainContent(
            hosts = hosts,
            remotes = remotes,
            pages = pages,
            links = links,
            vault = vault,
            access = access,
            transferEntries = transferEntries,
            transferReceipts = transferReceipts,
            error = error,
            filesCovered = filesCovered,
            recordingDialog = recordingDialog,
            confirmOpen = confirm != null,
            isHostActive = isHostActive,
            openHostFiles = openHostFiles,
            openTransfers = openTransfers,
            dismiss = dismiss,
            onPair = { pairing = true },
            onOpenRecorder = { recordingDialog = true },
            onChange = ::change,
            onRefresh = { epoch++ },
            onError = { error = it },
            onConfirm = { question, act -> confirm = question to act },
            onRead = { reading = it },
            lock = lock,
        )
    }
}

@Composable
private fun ColumnScope.HubMainContent(
    hosts: List<Host>,
    remotes: List<Remote>,
    pages: List<SavedPage>,
    links: LinkWorkspace,
    vault: Vault,
    access: LinkAccess,
    transferEntries: List<HostTransferEntry>,
    transferReceipts: List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>>,
    error: String,
    filesCovered: Boolean,
    recordingDialog: Boolean,
    confirmOpen: Boolean,
    isHostActive: (String) -> Boolean,
    openHostFiles: (String) -> Unit,
    openTransfers: () -> Unit,
    dismiss: () -> Unit,
    onPair: () -> Unit,
    onOpenRecorder: () -> Unit,
    onChange: (() -> Unit) -> Unit,
    onRefresh: () -> Unit,
    onError: (String) -> Unit,
    onConfirm: (String, () -> Unit) -> Unit,
    onRead: (SavedPage) -> Unit,
    lock: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = dismiss) { Text("‹ Terminal") }
        Spacer(Modifier.weight(1f))
        Button(onClick = onPair) { Text("Pair host") }
    }
    Text("Ghost Link", style = MaterialTheme.typography.headlineMedium)
    var newShellHost by remember { mutableStateOf<Host?>(null) }
    val shares = LocalSharedImages.current
    val sharedReceipt = shares?.observeNotice()?.collectAsStateWithLifecycle()?.value
    val shareDialogOpen = shares?.dialogOpen == true
    val hubFeedback = links.hubFeedback
    val hubFeedbackReceipt by hubFeedback.observe().collectAsStateWithLifecycle()
    val hubLiveChips = transferEntries.mapNotNull { transferLiveChip(it, openHostFiles, isHostActive) }
    val transferNoticeCandidates = transferReceipts
        .filterNot { it.first.host.id == links.selectedFilesHostId }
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
        liveChips = hubLiveChips,
        receipts = hubReceipts,
        eligible = !filesCovered && !recordingDialog && !confirmOpen && newShellHost == null && !shareDialogOpen,
        onOpenTransfers = openTransfers,
    )
    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
    if (hosts.isEmpty()) Text("Pair your Mac or Linux machine to keep a shell running there while you’re away.",
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    HubHostList(hosts, remotes, pages, links, vault, access, openHostFiles, { newShellHost = it }, onChange, onRefresh, onError, onConfirm)
    newShellHost?.let { target ->
        NewShellDialog(target, remotes.count { it.host == target.id }, { newShellHost = null }) { remote ->
            newShellHost = null
            scope.launch {
                runCatching { withContext(terminalIo) { vault.remember(remote) } }
                    .onSuccess { links.select(Attach(target, remote, true, null)); onRefresh() }
                    .onFailure {
                        if (it is CancellationException) throw it
                        onError("Couldn’t save the shell shortcut.")
                    }
            }
        }
    }
    HorizontalDivider()
    TextButton(onClick = onOpenRecorder) { Text("Connection recorder") }
    lock()
    HorizontalDivider()
    SavedHistorySection(
        pages = pages,
        onClear = { onConfirm("Clear all saved terminal history?") { onChange { vault.clear() } } },
        onRead = onRead,
    )
}

@Composable
private fun HubHostList(
    hosts: List<Host>,
    remotes: List<Remote>,
    pages: List<SavedPage>,
    links: LinkWorkspace,
    vault: Vault,
    access: LinkAccess,
    openHostFiles: (String) -> Unit,
    onNewShell: (Host) -> Unit,
    onChange: (() -> Unit) -> Unit,
    onRefresh: () -> Unit,
    onError: (String) -> Unit,
    onConfirm: (String, () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    hosts.forEach { host ->
        HostCard(
            host = host,
            sessions = remotes.filter { it.host == host.id },
            openFiles = { openHostFiles(host.id) },
            onNewShell = { onNewShell(host) },
            connect = { remote, create ->
                if (create) scope.launch {
                    runCatching { withContext(terminalIo) { vault.remember(remote) } }
                        .onSuccess { links.select(Attach(host, remote, true, null)); onRefresh() }
                        .onFailure {
                            if (it is CancellationException) throw it
                            onError("Couldn’t save the shell shortcut.")
                        }
                } else links.select(Attach(host, remote, false, pages.find { it.id == remote.id }))
            },
            recover = { shell ->
                onChange {
                    require(vault.remotes().none { it.id == shell.id } && vault.hosts().none { it.id == shell.id })
                    vault.remember(shell)
                }
            },
            forget = {
                onConfirm("Forget this host and its saved copies? Remote shells keep running.") {
                    scope.launch {
                        runCatching { links.forget(host) }.onFailure {
                            if (it is CancellationException) throw it
                            onError("Couldn’t forget this host.")
                        }
                        onRefresh()
                    }
                }
            },
            end = { remote ->
                onConfirm("Terminate ${remote.label} on ${host.label}?") {
                    onChange {
                        access.call(host.ticket, "terminate", remote.id, -1, -1)
                        vault.forget(remote.id)
                    }
                }
            },
            remove = { remote ->
                onConfirm("Remove this shortcut and its saved copy?") {
                    onChange { vault.forget(remote.id) }
                }
            },
        )
    }
}

private suspend fun loadHubSnapshot(
    vault: Vault,
    shouldRestore: Boolean,
    currentHosts: List<Host>,
    currentRemotes: List<Remote>,
): HubSnapshot = withContext(terminalIo) {
    val savedPages = vault.pages()
    runCatching {
        val savedHosts = vault.hosts()
        val savedRemotes = vault.remotes()
        val attach = if (shouldRestore) vault.restore(savedHosts, savedRemotes, savedPages) else null
        HubSnapshot(savedHosts, savedRemotes, savedPages, attach, null)
    }.getOrElse { error ->
        if (error is CancellationException) throw error
        HubSnapshot(currentHosts, currentRemotes, savedPages, null, "Can’t unlock saved hosts on this device.")
    }
}

@Composable
private fun HubFilesOverlay(
    links: LinkWorkspace,
    hosts: List<Host>,
    hostsLoaded: Boolean,
    knownHostIds: Set<String>,
    transferEntries: List<HostTransferEntry>,
    transferReceipts: List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>>,
    openHostFiles: (String) -> Unit,
) {
    val selectedHostId = links.selectedFilesHostId
    if (selectedHostId != null) {
        if (hostsLoaded && selectedHostId !in knownHostIds) return
        val selectedHost = hosts.find { it.id == selectedHostId }
            ?: transferEntries.find { it.host.id == selectedHostId }?.host
            ?: return
        val task = remember(links, selectedHost.id) {
            links.existingTransfer(selectedHost.id)?.takeUnless { it.isClosed } ?: links.transfer(selectedHost)
        }
        if (!task.isClosed) {
            HostFilesDialog(
                host = selectedHost,
                task = task,
                picker = CurrentPicker.current,
                onClose = links::closeFiles,
            )
        }
    } else if (links.filesListOpen) {
        TransfersListDialog(
            entries = transferEntries,
            receipts = transferReceipts,
            onOpenHost = openHostFiles,
            onClose = links::closeFilesList,
        )
    }
}

@Composable
private fun SavedHistorySection(pages: List<SavedPage>, onClear: () -> Unit, onRead: (SavedPage) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Saved history", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        if (pages.isNotEmpty()) TextButton(onClick = onClear) { Text("Clear all") }
    }
    Text("Encrypted here · removed after 7 days without use · 32 MB total", style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (pages.isEmpty()) Text("Open Local history in a terminal to save a reading copy.")
    pages.forEach { page ->
        ListItem(headlineContent = { Text(page.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(page.time))) },
            trailingContent = { TextButton(onClick = { onRead(page) }) { Text("Read") } })
    }
}

@Composable
private fun HostCard(host: Host, sessions: List<Remote>, openFiles: () -> Unit, onNewShell: () -> Unit, connect: (Remote, Boolean) -> Unit,
    recover: (Remote) -> Unit, forget: () -> Unit, end: (Remote) -> Unit, remove: (Remote) -> Unit) {
    val discovery = rememberDiscovery(host, sessions)
    val preview = CurrentPreview.current
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(host.label, style = MaterialTheme.typography.titleLarge)
            Text(host.id.take(16), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            sessions.forEach { remote ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(remote.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { connect(remote, false) }) { Text("Attach") }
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
                HostFilesButton(host, onOpen = openFiles)
                TextButton(onClick = { preview.request(host) }) {
                    Text(if (preview.hidden) "Manage preview" else "Preview port")
                }
                TextButton(enabled = !discovery.loading, onClick = discovery.search) {
                    Text(if (discovery.loading) "Checking…" else "Find running shells")
                }
                if (discovery.hasResults) TextButton(onClick = discovery.hide) { Text("Hide") }
                TextButton(onClick = forget) { Text("Forget host") }
            }
            DiscoveryResults(host, sessions, discovery, recover)
        }
    }
}

@Composable
internal fun NewShellDialog(host: Host, count: Int, dismiss: () -> Unit, start: (Remote) -> Unit) {
    var name by remember(host.id) { mutableStateOf("Shell ${count + 1}") }
    var privateHistory by remember(host.id) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text("New remote shell") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(host.label, style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(name, { name = it.take(48) }, singleLine = true, label = { Text("Session name") })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(privateHistory, onCheckedChange = { privateHistory = it })
                    Text("Private · don’t save history")
                }
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = {
            start(Remote(UUID.randomUUID().toString(), name.trim(), host.id, privateHistory))
        }) { Text("Start shell") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}

// Terminal themes can invert the foreground and background of the QR modules.
internal fun invitationScanOptions() = ScanOptions()
    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
    .addExtra(Intents.Scan.SCAN_TYPE, Intents.Scan.MIXED_SCAN)
    .addExtra(DecodeHintType.TRY_HARDER.name, true)
    .setOrientationLocked(false)
    .setPrompt("Fit the whole QR code and its border inside the frame.")
    .setBeepEnabled(false)

@Composable
private fun PairHost(invitation: String?, consumed: () -> Unit, scan: () -> Unit, done: () -> Unit) {
    val request = CurrentLinks.current.pairing()
    var name by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    LaunchedEffect(request.complete) { if (request.complete) done() }
    LaunchedEffect(invitation) {
        if (invitation != null) {
            request.edit(invitation)
            consumed()
        }
    }
    BackHandler { if (!request.waiting) done() }
    Column(
        Modifier.fillMaxSize().edgeToEdgeScroll().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TextButton(onClick = done, enabled = !request.waiting) { Text("‹ Ghost Link") }
        Text("Pair a host", style = MaterialTheme.typography.headlineMedium)
        Text("Start ghostd on your computer and run ghostctl invite or ghostctl pair --code. Only pair with a host you trust.")
        if (!request.waiting && !request.resolving) {
            PairHostInput(request, name, onNameChange = { name = it.take(48) }, scan = scan)
        }
        if (request.resolving) PairCodeProgress(onCancel = request::cancelResolve)
        request.resolved?.let { resolved ->
            PairHostApproval(
                hostId = resolved.hostId,
                deviceId = request.deviceId,
                waiting = request.waiting,
                onPair = { request.pair(name) },
            )
        }
        if (request.invalidInvitation) Text("Invalid invitation", color = MaterialTheme.colorScheme.error)
        if (request.error.isNotEmpty()) Text(request.error, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun PairHostInput(request: Pairing, name: String, onNameChange: (String) -> Unit, scan: () -> Unit) {
    Button(onClick = scan) { Text("Scan QR code") }
    OutlinedTextField(
        value = request.code,
        onValueChange = request::edit,
        label = { Text("Or paste invitation or two-word code") },
        maxLines = 2,
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Ascii,
            imeAction = if (request.canLookupCode) ImeAction.Done else ImeAction.Default,
        ),
        keyboardActions = KeyboardActions(onDone = { request.resolveCode() }),
    )
    if (request.canLookupCode) {
        Button(onClick = request::resolveCode) { Text("Look up host") }
    }
    OutlinedTextField(name, onNameChange, label = { Text("Host name") }, singleLine = true)
}

@Composable
private fun PairCodeProgress(onCancel: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text("Looking up host…", Modifier.weight(1f))
        TextButton(onClick = onCancel) { Text("Cancel") }
    }
}

@Composable
private fun PairHostApproval(hostId: String, deviceId: String, waiting: Boolean, onPair: () -> Unit) {
    Text("Check the host ID against ghostd")
    Text(hostId, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    Text("This phone")
    Text(deviceId, style = MaterialTheme.typography.bodySmall)
    if (waiting) {
        Text("Compare this phone ID on your computer and approve there within 90 seconds.")
    } else {
        Button(enabled = deviceId.isNotBlank(), onClick = onPair) { Text("Request pairing") }
    }
}
