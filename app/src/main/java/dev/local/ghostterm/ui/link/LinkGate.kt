package dev.local.ghostterm.ui.link

import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.journeyapps.barcodescanner.ScanContract
import dev.local.ghostterm.link.AccessDenied
import dev.local.ghostterm.link.AccessState
import dev.local.ghostterm.link.CurrentPreview
import dev.local.ghostterm.link.LinkWorkspace
import dev.local.ghostterm.link.LockAction
import dev.local.ghostterm.link.ObserveLinkNetwork
import dev.local.ghostterm.link.authorize
import dev.local.ghostterm.link.biometricAvailable
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.reader.LocalHistoryStore
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.workspace.OpenLibrary
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

@Composable
internal fun GhostLibrary(window: WorkspaceWindow, workspace: Workspace, links: LinkWorkspace, content: @Composable () -> Unit) {
    val vault = links.vault
    var show by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(vault.hasResume()) }
    if (!show) {
        CompositionLocalProvider(LocalHistoryStore provides vault, OpenLibrary provides { show = true }, content = content)
        return
    }
    val dismiss = {
        vault.resume(null)
        links.lock()
        show = false
    }
    BackHandler(onBack = dismiss)
    val context = LocalContext.current
    val access = links.access
    val locked = access?.biometric == true
    val identity = links.identity
    val pending = identity as? AccessState.Authorizing
    var resetError by remember(identity) { mutableStateOf("") }
    val error = resetError.ifEmpty { identity.message }
    // CaptureActivity stops MainActivity. Receive its result outside the unlocked subtree.
    var invitation by remember { mutableStateOf<String?>(null) }
    val picker = rememberLinkFilePicker(links)
    val scan = rememberLauncherForActivityResult(ScanContract()) { invitation = it.contents }
    LifecycleStartEffect(vault) {
        if (links.access == null) links.request(LockAction.Open)
        onStopOrDispose { links.background() }
    }

    val activity = LocalActivity.current
    DisposableEffect(activity, locked) {
        if (locked && Build.VERSION.SDK_INT >= 33) activity?.setRecentsScreenshotEnabled(false)
        onDispose {
            if (locked && Build.VERSION.SDK_INT >= 33) activity?.setRecentsScreenshotEnabled(true)
        }
    }

    pending?.let { request ->
        LaunchedEffect(request) {
            val action = request.action
            try {
                val plain = if (action == LockAction.Open) withContext(vault.io) {
                    if (vault.protected()) null else LinkAccess(vault.secret(), io = vault.io)
                } else null
                val next = plain ?: run {
                    check(Build.VERSION.SDK_INT >= 30 && biometricAvailable(context))
                    authorize(context, vault, action)
                }
                links.unlock(request, next)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: KeyPermanentlyInvalidatedException) {
                links.failed(request, "Your biometric key is no longer valid. Reset Ghost Link to pair again.", invalidated = true)
            } catch (denied: AccessDenied) {
                links.failed(request, denied.message.orEmpty())
            } catch (_: Exception) {
                links.failed(request, "Couldn’t unlock the phone identity. Check your biometric enrollment.")
            }
        }
    }
    val active = access
    if (active == null) {
        Column(Modifier.fillMaxSize().edgeToEdgeScroll().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
            Text("Ghost Link", style = MaterialTheme.typography.headlineMedium)
            if (error.isNotEmpty()) Text(error)
            Button(enabled = pending == null && identity !is AccessState.Invalidated, onClick = { links.request(LockAction.Open) }) { Text("Unlock") }
            if (identity is AccessState.Invalidated) ResetLink {
                links.clearPlainAccess()
                runCatching { vault.resetInvalidIdentity() }
                    .onSuccess { dismiss() }
                    .onFailure { resetError = "Couldn’t reset Ghost Link." }
            }
            TextButton(onClick = dismiss) { Text("Back to terminal") }
        }
    } else {
        ObserveLinkNetwork(active)
        ReceiveLocalAnnouncements(active)
        val preview = links.preview
        key(active) {
            CompositionLocalProvider(CurrentLinks provides links, CurrentAccess provides active, CurrentPicker provides picker, CurrentPreview provides preview) {
                PreviewDialog(preview, active, window, links::startPreview, links::retryPreview)
                Hub(window, workspace, dismiss, invitation, { invitation = null }, { scan.launch(invitationScanOptions()) }) {
                    val available = biometricAvailable(context)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Biometric lock", style = MaterialTheme.typography.titleMedium)
                            Text(if (locked || available) "Unlock when opening Ghost Link or returning to the app."
                                else "Requires Android 11 and an enrolled strong biometric.", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = locked, enabled = pending == null && (locked || available),
                            onCheckedChange = { links.request(if (it) LockAction.Enable else LockAction.Disable) })
                    }
                    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                }
            }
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
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("Reset Ghost Link on this phone?") },
        text = { Text("This deletes the phone identity, saved hosts, shortcuts and all saved history. Remote shells keep running. Revoke this phone on each host and pair again.") },
        confirmButton = {
            TextButton(onClick = { confirm = false; reset() }) { Text("Delete local data", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
}
