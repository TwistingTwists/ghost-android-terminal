package dev.local.ghostterm.link

import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.journeyapps.barcodescanner.ScanContract
import dev.local.ghostterm.reader.LocalHistoryStore
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.workspace.OpenLibrary
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

internal val CurrentAccess = staticCompositionLocalOf<LinkAccess> { error("Ghost Link is locked") }

@Composable
internal fun GhostLibrary(window: WorkspaceWindow, workspace: Workspace, content: @Composable () -> Unit) {
    val vault = Library.vault(LocalContext.current)
    var show by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(vault.hasResume()) }
    if (!show) {
        CompositionLocalProvider(LocalHistoryStore provides vault, OpenLibrary provides { show = true }, content = content)
        return
    }
    val dismiss = {
        vault.resume(null)
        show = false
    }
    BackHandler(onBack = dismiss)
    val context = LocalContext.current
    var access by remember { mutableStateOf<LinkAccess?>(null) }
    val locked = access?.biometric == true
    var action by remember { mutableStateOf<LockAction?>(null) }
    var invalidated by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    // CaptureActivity stops MainActivity. Receive its result outside the unlocked subtree.
    var invitation by remember { mutableStateOf<String?>(null) }
    val picker = rememberFilePicker()
    val scan = rememberLauncherForActivityResult(ScanContract()) { invitation = it.contents }
    LifecycleStartEffect(vault) {
        if (access == null) action = LockAction.Open
        onStopOrDispose {
            action = null
            if (access?.biometric == true) {
                Library.execSocket(context).setUnlockedAccess(null)
                access?.close()
                access = null
            }
        }
    }
    DisposableEffect(vault) {
        onDispose {
            Library.execSocket(context).setUnlockedAccess(null)
            access?.close()
        }
    }

    val activity = LocalActivity.current
    DisposableEffect(activity, locked) {
        if (locked && Build.VERSION.SDK_INT >= 33) activity?.setRecentsScreenshotEnabled(false)
        onDispose {
            if (locked && Build.VERSION.SDK_INT >= 33) activity?.setRecentsScreenshotEnabled(true)
        }
    }

    action?.let { request ->
        LaunchedEffect(request) {
            error = ""
            try {
                val plain = if (request == LockAction.Open) withContext(terminalIo) {
                    if (vault.protected()) null else LinkAccess(vault.secret())
                } else null
                val next = plain ?: run {
                    check(Build.VERSION.SDK_INT >= 30 && biometricAvailable(context))
                    authorize(context, vault, request)
                }
                if (action != request) {
                    next.close()
                    return@LaunchedEffect
                }
                val previous = access
                Library.execSocket(context).setUnlockedAccess(next)
                access = next
                previous?.close()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: KeyPermanentlyInvalidatedException) {
                invalidated = true
                error = "Your biometric key is no longer valid. Reset Ghost Link to pair again."
            } catch (denied: AccessDenied) {
                error = denied.message.orEmpty()
            } catch (_: Exception) {
                error = "Couldn’t unlock the phone identity. Check your biometric enrollment."
            } finally {
                if (action == request) action = null
            }
        }
    }
    val active = access
    if (active == null) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
            Text("Ghost Link", style = MaterialTheme.typography.headlineMedium)
            if (error.isNotEmpty()) Text(error)
            Button(enabled = action == null, onClick = { action = LockAction.Open }) { Text("Unlock") }
            if (invalidated) ResetLink {
                Library.execSocket(context).clearPlainAccess()
                runCatching { vault.resetInvalidIdentity() }
                    .onSuccess { dismiss() }
                    .onFailure { error = "Couldn’t reset Ghost Link." }
            }
            TextButton(onClick = dismiss) { Text("Back to terminal") }
        }
    } else {
        ObserveLinkNetwork(active)
        val preview = remember(active) { PreviewController() }
        CompositionLocalProvider(CurrentAccess provides active, CurrentPicker provides picker, CurrentPreview provides preview) {
            PreviewDialog(preview, active, window.openInBrowser)
            Hub(window, workspace, dismiss, invitation, { invitation = null }, { scan.launch(invitationScanOptions()) }) {
                val available = biometricAvailable(context)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Biometric lock", style = MaterialTheme.typography.titleMedium)
                        Text(if (locked || available) "Unlock when opening Ghost Link or returning to the app."
                            else "Requires Android 11 and an enrolled strong biometric.", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = locked, enabled = action == null && (locked || available),
                        onCheckedChange = { action = if (it) LockAction.Enable else LockAction.Disable })
                }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        }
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
