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
import dev.local.ghostterm.reader.Reader
import dev.local.ghostterm.reader.ReaderSource
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import java.text.DateFormat
import java.util.Date
import java.util.UUID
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
    val route by access.observeRoute().collectAsStateWithLifecycle()
    val online = route != null
    var pairing by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var reading by remember { mutableStateOf<SavedPage?>(null) }
    val links = CurrentLinks.current
    var epoch by remember { mutableIntStateOf(0) }
    var hosts by remember { mutableStateOf(emptyList<Host>()) }
    var remotes by remember { mutableStateOf(emptyList<Remote>()) }
    var pages by remember { mutableStateOf(emptyList<SavedPage>()) }
    var error by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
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
        val currentHosts = hosts
        val currentRemotes = remotes
        val loaded = withContext(terminalIo) {
            val savedPages = vault.pages()
            runCatching {
                val savedHosts = vault.hosts()
                val savedRemotes = vault.remotes()
                val attach = if (shouldRestore) vault.restore(savedHosts, savedRemotes, savedPages) else null
                HubSnapshot(savedHosts, savedRemotes, savedPages, attach, null)
            }.getOrElse {
                HubSnapshot(currentHosts, currentRemotes, savedPages, null, "Can’t unlock saved hosts on this device.")
            }
        }
        pages = loaded.pages
        hosts = loaded.hosts
        remotes = loaded.remotes
        loaded.error?.let { error = it }
        if (shouldRestore && links.connection == null) {
            if (loaded.restored == null) vault.resume(null) else links.select(loaded.restored)
        }
        restoring = false
    }
    BackHandler(onBack = dismiss)
    if (restoring) return
    links.connection?.let { a ->
        LinkedScreen(a, window, workspace, vault, hosts, remotes, local = dismiss, onPruned = { epoch++ }) { next ->
            if (next == null) vault.resume(null)
            links.select(next)
            epoch++
        }
        return
    }
    reading?.let { page ->
        val remote = remotes.find { it.id == page.id }
        val host = hosts.find { it.id == remote?.host }
        val available = online
        Reader(
            source = ReaderSource.SavedHistory(
                saved = page,
                status = if (available) "Saved copy" else "Offline",
                store = vault,
                refresh = if (!available || remote == null || host == null) null else ({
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
    if (online) CheckShortcuts(hosts, remotes) { epoch++ }
    confirm?.let { (question, act) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(question) },
            confirmButton = { TextButton(onClick = { confirm = null; act() }) { Text("Confirm", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
    Column(Modifier.fillMaxSize().edgeToEdgeScroll().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = dismiss) { Text("‹ Terminal") }
            Spacer(Modifier.weight(1f))
            Button(enabled = online, onClick = { pairing = true }) { Text("Pair host") }
        }
        Text("Ghost Link", style = MaterialTheme.typography.headlineMedium)
        if (!online) Text("Offline · saved history is available below")
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        if (hosts.isEmpty()) Text("Pair your Mac or Linux machine to keep a shell running there while you’re away.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        hosts.forEach { host ->
            HostCard(host, online, remotes.filter { it.host == host.id },
                connect = { remote, create ->
                    if (create) scope.launch {
                        runCatching { withContext(terminalIo) { vault.remember(remote) } }
                            .onSuccess { links.select(Attach(host, remote, true, null)); epoch++ }
                            .onFailure { error = "Couldn’t save the shell shortcut." }
                    } else links.select(Attach(host, remote, false, pages.find { it.id == remote.id }))
                },
                recover = { shell ->
                    change {
                        require(vault.remotes().none { it.id == shell.id } && vault.hosts().none { it.id == shell.id })
                        vault.remember(shell)
                    }
                },
                forget = { confirm = "Forget this host and its saved copies? Remote shells keep running." to {
                    scope.launch {
                        runCatching { links.forget(host) }.onFailure { error = "Couldn’t forget this host." }
                        epoch++
                    }
                } },
                end = { remote -> confirm = "Terminate ${remote.label} on ${host.label}?" to {
                    change {
                        access.call(host.ticket, "terminate", remote.id, -1, -1)
                        vault.forget(remote.id)
                    }
                } }, remove = { remote -> confirm = "Remove this shortcut and its saved copy?" to { change { vault.forget(remote.id) } } })
        }
        HorizontalDivider()
        TextButton(onClick = { recordingDialog = true }) { Text("Connection recorder") }
        lock()
        HorizontalDivider()
        SavedHistorySection(
            pages = pages,
            onClear = { confirm = "Clear all saved terminal history?" to { change { vault.clear() } } },
            onRead = { reading = it },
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
private fun HostCard(host: Host, online: Boolean, sessions: List<Remote>, connect: (Remote, Boolean) -> Unit,
    recover: (Remote) -> Unit, forget: () -> Unit, end: (Remote) -> Unit, remove: (Remote) -> Unit) {
    var creating by remember(host.id) { mutableStateOf(false) }
    if (creating) NewShellDialog(host, sessions.size, online, { creating = false }) { remote ->
        creating = false
        connect(remote, true)
    }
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
                    TextButton(enabled = online, onClick = { connect(remote, false) }) { Text("Attach") }
                    var menu by remember(remote.id) { mutableStateOf(false) }
                    Box {
                        TextButton(onClick = { menu = true }) { Text("More") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Remove shortcut") }, onClick = { menu = false; remove(remote) })
                            DropdownMenuItem(enabled = online, text = { Text("Terminate shell") }, onClick = { menu = false; end(remote) })
                        }
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.surfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(enabled = online, onClick = { creating = true }) { Text("+ New shell") }
                HostFiles(host)
                TextButton(enabled = online || preview.hidden, onClick = { preview.request(host) }) {
                    Text(if (preview.hidden) "Manage preview" else "Preview port")
                }
                TextButton(enabled = online && !discovery.loading, onClick = discovery.search) {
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
internal fun NewShellDialog(host: Host, count: Int, online: Boolean, dismiss: () -> Unit, start: (Remote) -> Unit) {
    val route = CurrentAccess.current.observeRoute()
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
        confirmButton = { TextButton(enabled = online && name.isNotBlank(), onClick = {
            if (route.value != null) start(Remote(UUID.randomUUID().toString(), name.trim(), host.id, privateHistory))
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
