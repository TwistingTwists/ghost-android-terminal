package dev.local.ghostterm.ui.link

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.link.Attach
import dev.local.ghostterm.link.Vault
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.ui.components.SectionLabel
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.terminal.SessionNavigation
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.SelectedInk
import dev.local.ghostterm.ui.theme.glass
import dev.local.ghostterm.ui.workspace.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val RemoteGroupShape = RoundedCornerShape(14.dp)
private val RemoteRowShape = RoundedCornerShape(17.dp)

/** Session choices belong to the attachment, even while its stream is reconnecting. */
@Composable
internal fun LinkedWorkspace(
    attachment: Attach, vault: Vault, state: WorkspaceState,
    fullscreen: MutableState<Boolean>, hosts: List<Host>, remotes: List<Remote>,
    onError: (String) -> Unit,
    detach: () -> Unit, local: (WorkspaceTab) -> Unit, readHistory: (Boolean) -> Unit, show: (Attach) -> Unit,
    onRenameHost: (Host, String?) -> Unit = { _, _ -> },
    about: @Composable () -> Unit = {},
    content: @Composable (WorkspaceNavigation, SessionNavigation) -> Unit,
) {
    val (host, remote) = attachment
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableStateOf(WorkspaceTab.Sessions) }
    LaunchedEffect(state.developerMode.enabled) {
        if (tab == WorkspaceTab.Control && !state.developerMode.enabled) tab = WorkspaceTab.Sessions
    }
    var editing by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf<Host?>(null) }
    var renamingHostId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(renamingHostId, hosts) {
        if (renamingHostId != null && hosts.none { it.id == renamingHostId }) renamingHostId = null
    }
    val shells = remotes.filter { it.host == host.id }.ifEmpty { listOf(remote) }
    fun change(block: () -> Attach) {
        scope.launch {
            try {
                show(withContext(vault.io) { block() })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onError(error.message ?: "Couldn’t update remote session.")
            }
        }
    }
    fun switch(target: Host, shell: Remote) {
        if (shell.id != remote.id) change {
            val cached = if (shell.privateHistory) null else vault.page(shell.id)
            Attach(target, shell, false, cached)
        }
    }
    val add = { creating = host }
    WorkspaceScaffold(
        title = "Ghost Link", create = add,
        management = { destination ->
            when (destination) {
                WorkspaceTab.About -> about()
                WorkspaceTab.Distros -> PhoneStatus(state, destination) { local(destination) }
                WorkspaceTab.Control -> if (state.developerMode.enabled) PhoneStatus(state, destination) { local(destination) }
                else -> Unit
            }
        },
        fullscreen = fullscreen.value, setFullscreen = { fullscreen.value = it },
        tab = tab, show = { tab = state.allowedTab(it) },
        developerMode = state.developerMode.enabled,
        rows = { dismiss ->
            RemoteRows(hosts, remotes, remote,
                select = { target, shell -> dismiss(); switch(target, shell) },
                create = { dismiss(); creating = it },
                renameHost = { dismiss(); renamingHostId = it.id })
            TextButton(onClick = detach) { Text("Detach") }
            WorkspaceAction(WorkspaceIcon.Shell, "Local sessions", "Detach and return to this phone", onClick = { local(WorkspaceTab.Sessions) })
        },
    ) { navigation ->
        content(navigation, SessionNavigation(
            count = shells.size,
            add = add,
            choose = navigation.openDrawer,
            step = { delta ->
                val index = shells.indexOfFirst { it.id == remote.id }
                if (index >= 0) shells.getOrNull(index + delta)?.let { switch(host, it) }
            },
            rename = { editing = true },
            open = navigation.toggleDrawer,
            context = "Ghost Link · ${host.label}",
            readHistory = readHistory,
            modalCovered = editing || creating != null || renamingHostId != null,
        ))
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
    renamingHostId?.let { id -> hosts.find { it.id == id } }?.let { target ->
        RenameDeviceDialog(
            host = target,
            dismiss = { renamingHostId = null },
            save = { renamed ->
                renamingHostId = null
                onRenameHost(target, renamed)
            },
            clear = {
                renamingHostId = null
                onRenameHost(target, null)
            },
        )
    }
}

/** Browsing phone settings never launches a shell or ends an attachment. */
@Composable
private fun PhoneStatus(state: WorkspaceState, destination: WorkspaceTab, manage: () -> Unit) {
    Column(
        Modifier.fillMaxSize()
            .edgeToEdgeScroll(sides = WindowInsetsSides.Bottom)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionLabel("On this phone")
        if (destination == WorkspaceTab.Distros) {
            Environment.entries.filter { it != Environment.Android }.forEach { DistroCard(it, state.distro(it)) }
        } else {
            ControlStateCard(enabled = state.token != null)
        }
        Text("Switch to this phone to make changes. The remote shell will keep running.")
        Button(onClick = manage) { Text("Detach and manage on phone") }
    }
}

@Composable
private fun RemoteRows(
    hosts: List<Host>, remotes: List<Remote>, current: Remote,
    select: (Host, Remote) -> Unit, create: (Host) -> Unit, renameHost: (Host) -> Unit,
) {
    hosts.sortedBy { it.id != current.host }.forEach { host ->
        HorizontalDivider()
        Surface(
            modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Panel, shape = RemoteGroupShape),
            shape = RemoteGroupShape,
            color = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(host.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { renameHost(host) }) { Text("Rename") }
                if (host.id != current.host) TextButton(onClick = { create(host) }) { Text("+ New") }
            }
        }
        remotes.filter { it.host == host.id }.forEach { shell ->
            val selected = shell.id == current.id
            val role = if (selected) GlassRole.Selected else GlassRole.Panel
            val content = if (selected) SelectedInk else MaterialTheme.colorScheme.onSurface
            Surface(
                modifier = Modifier.fillMaxWidth().glass(role = role, shape = RemoteRowShape),
                shape = RemoteRowShape,
                color = Color.Transparent,
                contentColor = content,
            ) {
                ListItem(
                    headlineContent = {
                        Text(shell.label, maxLines = 1, overflow = TextOverflow.Ellipsis, color = content)
                    },
                    trailingContent = {
                        if (selected) Text("Attached", color = SelectedInk)
                        else Text("Attach", color = MaterialTheme.colorScheme.primary)
                    },
                    colors = ListItemDefaults.colors(
                        containerColor = Color.Transparent,
                        headlineColor = content,
                    ),
                    modifier = Modifier.clickable { select(host, shell) },
                )
            }
        }
    }
}

@Composable
internal fun RenameRemote(remote: Remote, dismiss: () -> Unit, save: (Remote) -> Unit) {
    var name by remember { mutableStateOf(remote.label) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Rename session") },
        text = { OutlinedTextField(name, { name = it.take(48) }, singleLine = true, label = { Text("Name") }) },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { save(remote.copy(label = name.trim())) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}
