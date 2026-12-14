package dev.local.ghostterm.link

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.DecodeHintType
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanOptions
import dev.local.ghostterm.reader.Reading
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class Attach(val host: Host, val remote: Remote, val create: Boolean, val cached: SavedPage?, val reading: Boolean = false)

@Composable
internal fun Hub(
    window: WorkspaceWindow, workspace: Workspace, dismiss: () -> Unit,
    invitation: String?, consumed: () -> Unit, scan: () -> Unit, lock: @Composable () -> Unit,
) {
    val access = CurrentAccess.current
    val ports = CurrentPreview.current
    var recordingDialog by remember { mutableStateOf(false) }
    if (recordingDialog) RecordingDialog(window, null) { recordingDialog = false }
    var restoring by remember { mutableStateOf(false) }
    val vault = Library.vault(LocalContext.current)
    val route by access.observeRoute().collectAsStateWithLifecycle()
    val online = route != null
    var pairing by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var reading by remember { mutableStateOf<SavedPage?>(null) }
    var attach by remember { mutableStateOf<Attach?>(null) }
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
        restoring = epoch == 0 && vault.hasResume()
        withContext(terminalIo) {
            pages = vault.pages()
            runCatching {
                hosts = vault.hosts()
                remotes = vault.remotes()
                if (restoring) {
                    attach = vault.restore(hosts, remotes, pages)
                    if (attach == null) vault.resume(null)
                }
            }
                .onFailure { error = "Can’t unlock saved hosts on this device." }
        }
        restoring = false
    }
    BackHandler(onBack = dismiss)
    if (restoring) return
    attach?.let { a ->
        LinkedScreen(a, window, workspace, vault, hosts, remotes, local = dismiss, onPruned = { epoch++ }) { next ->
            if (next == null) vault.resume(null)
            attach = next
            epoch++
        }
        return
    }
    reading?.let { page ->
        val remote = remotes.find { it.id == page.id }
        val host = hosts.find { it.id == remote?.host }
        val available = online
        Reading(page, 13f, if (available) "Saved copy" else "Offline", { reading = null; epoch++ },
            if (!available || remote == null || host == null) null else ({
                reading = null
                attach = Attach(host, remote, false, page)
            }), store = vault)
        return
    }
    if (pairing) {
        PairHost(vault, invitation, consumed, scan) { pairing = false; epoch++ }
        return
    }
    if (online) CheckShortcuts(hosts, remotes) { epoch++ }
    confirm?.let { (question, act) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(question) },
            confirmButton = { TextButton(onClick = { confirm = null; act() }) { Text("Confirm", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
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
                            .onSuccess { attach = Attach(host, remote, true, null); epoch++ }
                            .onFailure { error = "Couldn’t save the shell shortcut." }
                    } else attach = Attach(host, remote, false, pages.find { it.id == remote.id })
                },
                recover = { shell ->
                    change {
                        require(vault.remotes().none { it.id == shell.id } && vault.hosts().none { it.id == shell.id })
                        vault.remember(shell)
                    }
                },
                forget = { confirm = "Forget this host and its saved copies? Remote shells keep running." to {
                    if (ports.current?.host?.id == host.id) ports.close()
                    change { vault.forget(host.id) }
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Saved history", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (pages.isNotEmpty()) TextButton(onClick = {
                confirm = "Clear all saved terminal history?" to { change { vault.clear() } }
            }) { Text("Clear all") }
        }
        Text("Encrypted here · removed after 7 days without use · 32 MB total", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (pages.isEmpty()) Text("Open Local history in a terminal to save a reading copy.")
        pages.forEach { page ->
            ListItem(headlineContent = { Text(page.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(page.time))) },
                trailingContent = { TextButton(onClick = { reading = page }) { Text("Read") } })
        }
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
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Text(host.label, style = MaterialTheme.typography.titleLarge)
            Text(host.id.take(16), style = MaterialTheme.typography.bodySmall)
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
            Discovery(host, online, sessions, recover)
            HostFiles(host)
            val preview = CurrentPreview.current
            TextButton(enabled = online || preview.hidden, onClick = { preview.request(host) }) {
                Text(if (preview.hidden) "Manage preview" else "Preview port")
            }
            Row {
                TextButton(enabled = online, onClick = { creating = true }) { Text("+ New shell") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = forget) { Text("Forget host") }
            }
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
private fun PairHost(vault: Vault, invitation: String?, consumed: () -> Unit, scan: () -> Unit, done: () -> Unit) {
    val access = CurrentAccess.current
    var code by remember { mutableStateOf("") }
    var name by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var waiting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(invitation) {
        if (invitation != null) {
            error = ""
            code = invitation
            consumed()
        }
    }
    val parts = code.trim().split('.')
    val ticket = parts.getOrNull(1).orEmpty()
    val host = remember(code) {
        if (parts.size == 3 && parts[0] == "ghost1") runCatching {
            LinkNative.call(ByteArray(32), ticket, "host", "", -1, -1)
        }.getOrNull() else null
    }
    val device by produceState("", vault) {
        value = withContext(terminalIo) { runCatching { access.call("", "device", "", -1, -1) }.getOrDefault("") }
    }
    BackHandler { if (!waiting) done() }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        TextButton(onClick = done, enabled = !waiting) { Text("‹ Ghost Link") }
        Text("Pair a host", style = MaterialTheme.typography.headlineMedium)
        Text("Start ghostd on your computer and run ghostctl invite. Only pair with a host you trust.")
        if (!waiting) {
            Button(onClick = { scan() }) {
                Text("Scan QR code")
            }
            OutlinedTextField(code, { code = it.take(4500) }, label = { Text("Or paste invitation") }, maxLines = 2)
            OutlinedTextField(name, { name = it.take(48) }, label = { Text("Host name") }, singleLine = true)
        }
        if (host != null) {
            Text("Check the host ID against ghostd")
            Text(host, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            Text("This phone")
            Text(device, style = MaterialTheme.typography.bodySmall)
            if (waiting) Text("Compare this phone ID on your computer and approve there within 90 seconds.")
            else Button(enabled = device.isNotBlank(), onClick = {
                waiting = true
                error = ""
                scope.launch {
                    runCatching {
                        withContext(terminalIo) {
                            access.call(ticket, "pair", parts[2], -1, -1)
                            vault.remember(Host(host, name.trim().ifEmpty { host.take(12) }, ticket))
                        }
                    }.onSuccess { done() }.onFailure { error = it.message ?: "Could not pair" }
                    waiting = false
                }
            }) { Text("Request pairing") }
        } else if (code.isNotBlank()) Text("Invalid invitation", color = MaterialTheme.colorScheme.error)
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
    }
}
