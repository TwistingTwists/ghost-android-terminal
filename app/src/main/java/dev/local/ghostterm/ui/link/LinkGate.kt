package dev.local.ghostterm.ui.link

import android.content.Context
import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.link.AccessDenied
import dev.local.ghostterm.link.AccessState
import dev.local.ghostterm.link.CurrentPreview
import dev.local.ghostterm.link.FilesDialog
import dev.local.ghostterm.link.HostTransferEntry
import dev.local.ghostterm.link.LinkWorkspace
import dev.local.ghostterm.link.LockAction
import dev.local.ghostterm.link.ObserveLinkNetwork
import dev.local.ghostterm.link.TransferNotice
import dev.local.ghostterm.link.authorize
import dev.local.ghostterm.link.biometricAvailable
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.reader.LocalHistoryStore
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.notices.AmbientNotices
import dev.local.ghostterm.ui.notices.LocalAmbientNotices
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass
import dev.local.ghostterm.ui.workspace.OpenLibrary
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val EmptyAmbientNotices = AmbientNotices()
private val LockPanelShape = RoundedCornerShape(24.dp)
private val LockRowShape = RoundedCornerShape(16.dp)

private class UnlockedLinkSession(
    val transferEntries: List<HostTransferEntry>,
    val transferReceipts: List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>>,
    val filesCovered: Boolean,
    val isHostActive: (String) -> Boolean,
    val openHostFiles: (String) -> Unit,
    val openTransfers: () -> Unit,
    val ambient: AmbientNotices,
)

@Composable
internal fun GhostLibrary(window: WorkspaceWindow, workspace: Workspace, links: LinkWorkspace, content: @Composable () -> Unit) {
    val vault = links.vault
    var show by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(vault.hasResume()) }
    val currentShow by rememberUpdatedState(show)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val access = links.access
    val services = LocalTerminalServices.current
    val config by services.config.observe().collectAsStateWithLifecycle()
    LaunchedEffect(access, config.config.linkAdaptiveRecovery) {
        access?.recovery(config.config.linkAdaptiveRecovery)
    }
    val locked = access?.biometric == true
    val identity = links.identity
    val pending = identity as? AccessState.Authorizing
    var resetError by remember(identity) { mutableStateOf("") }
    val error = resetError.ifEmpty { identity.message }
    // CaptureActivity stops MainActivity. Receive its result outside the unlocked subtree.
    var invitation by remember { mutableStateOf<String?>(null) }
    val picker = rememberLinkFilePicker(links)
    val scan = rememberLauncherForActivityResult(ScanContract()) { invitation = it.contents }
    val dismiss = {
        vault.resume(null)
        links.select(null)
        show = false
    }
    BackHandler(enabled = show, onBack = dismiss)

    LifecycleStartEffect(vault) {
        links.transfers.setVisible(true)
        val silentUnlock = if (links.access == null) {
            if (currentShow) {
                links.request(LockAction.Open)
                null
            } else {
                scope.launch {
                    val shouldOpen = withContext(vault.io) {
                        !vault.protected() && vault.hosts().isNotEmpty()
                    }
                    if (shouldOpen && links.access == null) links.request(LockAction.Open)
                }
            }
        } else {
            null
        }
        onStopOrDispose {
            silentUnlock?.cancel()
            links.transfers.setVisible(false)
            links.background()
        }
    }
    LaunchedEffect(show) {
        if (show && links.access == null) links.request(LockAction.Open)
    }

    val activity = LocalActivity.current
    DisposableEffect(activity, locked) {
        if (locked && Build.VERSION.SDK_INT >= 33) activity?.setRecentsScreenshotEnabled(false)
        onDispose {
            if (locked && Build.VERSION.SDK_INT >= 33) activity?.setRecentsScreenshotEnabled(true)
        }
    }

    pending?.let { request ->
        AuthorizeLinkEffect(request, links, context) { currentShow }
    }

    val unlocked = access?.let { active -> rememberUnlockedLinkSession(active, links, picker) }

    if (!show) {
        CompositionLocalProvider(
            LocalHistoryStore provides vault,
            OpenLibrary provides { show = true },
            LocalAmbientNotices provides (unlocked?.ambient ?: EmptyAmbientNotices),
            content = content,
        )
        return
    }

    if (access == null || unlocked == null) {
        LockedLinkScreen(
            identity = identity,
            pending = pending != null,
            error = error,
            onUnlock = { links.request(LockAction.Open) },
            onReset = {
                links.clearPlainAccess()
                runCatching { vault.resetInvalidIdentity() }
                    .onSuccess {
                        links.lock()
                        dismiss()
                    }
                    .onFailure { resetError = "Couldn’t reset Ghost Link." }
            },
            onDismiss = dismiss,
        )
        return
    }

    val preview = links.preview
    key(access) {
        CompositionLocalProvider(
            CurrentLinks provides links,
            CurrentAccess provides access,
            CurrentPicker provides picker,
            CurrentPreview provides preview,
        ) {
            PreviewDialog(preview, access, window, links::startPreview, links::retryPreview)
            Hub(
                window = window,
                workspace = workspace,
                dismiss = dismiss,
                invitation = invitation,
                consumed = { invitation = null },
                scan = { scan.launch(invitationScanOptions()) },
                transferEntries = unlocked.transferEntries,
                transferReceipts = unlocked.transferReceipts,
                filesCovered = unlocked.filesCovered,
                isHostActive = unlocked.isHostActive,
                openHostFiles = unlocked.openHostFiles,
                openTransfers = unlocked.openTransfers,
            ) {
                BiometricLockControl(
                    context = context,
                    locked = locked,
                    pending = pending != null,
                    error = error,
                    onToggle = { links.request(if (it) LockAction.Enable else LockAction.Disable) },
                )
            }
        }
    }
}

@Composable
private fun AuthorizeLinkEffect(
    request: AccessState.Authorizing,
    links: LinkWorkspace,
    context: Context,
    isShowingLibrary: () -> Boolean,
) {
    val vault = links.vault
    LaunchedEffect(request) {
        val action = request.action
        try {
            val plain = if (action == LockAction.Open) withContext(vault.io) {
                if (vault.protected()) null else LinkAccess(vault.secret(), io = vault.io)
            } else null
            val next = plain ?: run {
                if (!isShowingLibrary()) {
                    links.background()
                    return@LaunchedEffect
                }
                check(Build.VERSION.SDK_INT >= 30 && biometricAvailable(context))
                authorize(context, vault, action)
            }
            links.unlock(request, next)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: KeyPermanentlyInvalidatedException) {
            if (isShowingLibrary()) {
                links.failed(request, "Your biometric key is no longer valid. Reset Ghost Link to pair again.", invalidated = true)
            } else {
                links.background()
            }
        } catch (denied: AccessDenied) {
            if (isShowingLibrary()) links.failed(request, denied.message.orEmpty()) else links.background()
        } catch (_: Exception) {
            if (isShowingLibrary()) {
                links.failed(request, "Couldn’t unlock the phone identity. Check your biometric enrollment.")
            } else {
                links.background()
            }
        }
    }
}

@Composable
private fun rememberUnlockedLinkSession(
    active: LinkAccess,
    links: LinkWorkspace,
    picker: FilePicker,
): UnlockedLinkSession {
    ObserveLinkNetwork(active)
    ReceiveLocalAnnouncements(active)
    val transferEntries by links.transfers.snapshot.collectAsStateWithLifecycle()
    val transferReceipts = collectTransferReceipts(transferEntries)
    val hubState = links.hub?.state
    val hosts = hubState?.hosts.orEmpty()
    val hostsLoaded = hubState?.hostsLoaded == true
    val knownHostIds = hubState?.knownHostIds.orEmpty()
    val isHostActive: (String) -> Boolean = remember(hostsLoaded, knownHostIds) {
        { hostId -> !hostsLoaded || hostId in knownHostIds }
    }
    LaunchedEffect(hostsLoaded, knownHostIds) {
        if (hostsLoaded) links.filePicker.pruneMissingHosts(true, knownHostIds)
    }
    val openHostFiles: (String) -> Unit = remember(links, hostsLoaded, knownHostIds) {
        { hostId -> links.filePicker.openFiles(hostId, hostsLoaded, knownHostIds) }
    }
    val openTransfers: () -> Unit = remember(links, transferEntries, transferReceipts, isHostActive, openHostFiles) {
        {
            val activeIds = activeTransferHostIds(transferEntries, transferReceipts, isHostActive)
            if (activeIds.size == 1) openHostFiles(activeIds.single()) else links.filePicker.openFilesList()
        }
    }
    val selectedFilesHostId = links.filePicker.selectedFilesHostId
    val filesCovered = links.filePicker.dialog != FilesDialog.Closed || links.filePicker.pickerActive

    key(active) {
        CompositionLocalProvider(CurrentPicker provides picker) {
            if (hubState != null && !hubState.loading) {
                LinkFilesOverlay(links, hosts, hostsLoaded, knownHostIds, transferEntries, transferReceipts, openHostFiles)
            }
        }
    }

    val transferNoticeCandidates = remember(transferReceipts, selectedFilesHostId, openHostFiles, isHostActive) {
        transferReceipts
            .filterNot { it.first.host.id == selectedFilesHostId }
            .filter { isHostActive(it.first.host.id) }
            .map { (entry, receipt) ->
                toTransferNoticeCandidate(entry.host, entry.transfer, receipt, openHostFiles)
            }
    }
    val liveChipsProvider = remember(transferEntries, openHostFiles, isHostActive) {
        { transferEntries.mapNotNull { transferLiveChip(it, openHostFiles, isHostActive) } }
    }
    val ambient = remember(liveChipsProvider, transferNoticeCandidates, filesCovered, openTransfers) {
        AmbientNotices(
            liveChipsProvider = liveChipsProvider,
            receipts = transferNoticeCandidates,
            covered = filesCovered,
            onOpenTransfers = openTransfers,
        )
    }
    return remember(transferEntries, transferReceipts, filesCovered, isHostActive, openHostFiles, openTransfers, ambient) {
        UnlockedLinkSession(
            transferEntries = transferEntries,
            transferReceipts = transferReceipts,
            filesCovered = filesCovered,
            isHostActive = isHostActive,
            openHostFiles = openHostFiles,
            openTransfers = openTransfers,
            ambient = ambient,
        )
    }
}

@Composable
private fun LinkFilesOverlay(
    links: LinkWorkspace,
    hosts: List<Host>,
    hostsLoaded: Boolean,
    knownHostIds: Set<String>,
    transferEntries: List<HostTransferEntry>,
    transferReceipts: List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>>,
    openHostFiles: (String) -> Unit,
) {
    when (val dialog = links.filePicker.dialog) {
        FilesDialog.Closed -> Unit
        is FilesDialog.Host -> {
            val selectedHostId = dialog.hostId
            if (hostsLoaded && selectedHostId !in knownHostIds) return
            val selectedHost = hosts.find { it.id == selectedHostId }
                ?: transferEntries.find { it.host.id == selectedHostId }?.host
                ?: return
            val task = remember(links, selectedHost.id) {
                links.transfers.existing(selectedHost.id)?.takeUnless { it.isClosed } ?: links.transfers.forHost(selectedHost)
            }
            if (!task.isClosed) {
                HostFilesDialog(
                    host = selectedHost,
                    task = task,
                    picker = CurrentPicker.current,
                    onClose = links.filePicker::closeFiles,
                )
            }
        }
        FilesDialog.AllTransfers -> {
            TransfersListDialog(
                entries = transferEntries,
                receipts = transferReceipts,
                onOpenHost = openHostFiles,
                onClose = links.filePicker::closeFilesList,
            )
        }
    }
}

@Composable
private fun LockedLinkScreen(
    identity: AccessState,
    pending: Boolean,
    error: String,
    onUnlock: () -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().edgeToEdgeScroll().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Panel, shape = LockPanelShape),
            shape = LockPanelShape,
            color = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Ghost Link", style = MaterialTheme.typography.headlineMedium)
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                Button(enabled = !pending && identity !is AccessState.Invalidated, onClick = onUnlock) { Text("Unlock") }
                if (identity is AccessState.Invalidated) ResetLink(onReset)
                TextButton(onClick = onDismiss) { Text("Back to terminal") }
            }
        }
    }
}

@Composable
private fun BiometricLockControl(
    context: Context,
    locked: Boolean,
    pending: Boolean,
    error: String,
    onToggle: (Boolean) -> Unit,
) {
    val available = biometricAvailable(context)
    val role = if (error.isNotEmpty()) GlassRole.Error else GlassRole.Panel
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = role, shape = LockRowShape),
        shape = LockRowShape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Biometric lock", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (locked || available) "Unlock when opening Ghost Link or returning to the app."
                        else "Requires Android 11 and an enrolled strong biometric.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = locked,
                    enabled = !pending && (locked || available),
                    onCheckedChange = onToggle,
                )
            }
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun rememberLinkFilePicker(links: LinkWorkspace): FilePicker {
    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        links.filePicker.deliver(uri)
    }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        links.filePicker.deliver(uri)
    }
    val currentOpen by rememberUpdatedState(openLauncher)
    val currentSave by rememberUpdatedState(saveLauncher)
    return remember(links) {
        FilePicker(
            controller = links.filePicker,
            onLaunchOpen = { currentOpen.launch(arrayOf("*/*")) },
            onLaunchSave = { name -> currentSave.launch(name) },
        )
    }
}

@Composable
private fun ResetLink(reset: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    TextButton(onClick = { confirm = true }) { Text("Reset Ghost Link") }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Reset Ghost Link on this phone?") },
        text = { Text("This deletes the phone identity, saved hosts, shortcuts and all saved history. Remote shells keep running. Revoke this phone on each host and pair again.") },
        confirmButton = {
            TextButton(onClick = { confirm = false; reset() }) { Text("Delete local data", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
    )
}
