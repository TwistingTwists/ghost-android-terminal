package dev.local.ghostterm.link

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.TerminalSession
import dev.local.ghostterm.terminalGraph
import dev.local.ghostterm.ui.FocusTerminal
import dev.local.ghostterm.ui.SessionNavigation
import dev.local.ghostterm.ui.TerminalPane
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.workspace.EdgeSwipe
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceWindow
import dev.local.ghostterm.ui.workspace.rememberNetworkAvailable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LinkedScreen(
    attachment: Attach, window: WorkspaceWindow, workspace: Workspace,
    hosts: List<Host>, remotes: List<Remote>, show: (Attach?) -> Unit,
) {
    val (host, remote, create, cached) = attachment
    val vault = Library.vault(LocalContext.current)
    val available = rememberNetworkAvailable()
    var attempt by remember { mutableIntStateOf(0) }
    var previous by remember { mutableStateOf(cached) }
    val state by workspace.observe().collectAsStateWithLifecycle()
    val session = remember(attempt) { RemoteTerminal() }
    val status by session.observe().collectAsStateWithLifecycle()
    val page by session.history.observe().collectAsStateWithLifecycle()
    val title by rememberUpdatedState("${remote.label} · ${host.label}")
    var keyboard by remember { mutableStateOf(true) }
    val live = status.isEmpty()
    val busy = status == "Connecting…"
    DisposableEffect(session) {
        vault.begin(remote.id)
        if (available) session.start(vault, host, remote, create && attempt == 0)
        else session.offline()
        onDispose {
            try {
                saveBeforeDetach(session, vault, remote.id, title)
            } finally {
                session.close()
            }
        }
    }
    LaunchedEffect(available) { if (!available) session.offline() }
    LaunchedEffect(live) { if (live) previous = null }
    val detach = { show(null) }
    BackHandler(onBack = detach)
    val reading = remember(page) { page?.let { SavedPage(remote.id, title, System.currentTimeMillis(), it) } }
        ?: previous.takeUnless { live }
    val message = when {
        !available -> "Offline"
        live -> "Local history"
        else -> status
    }
    if (reading != null) {
        Reading(reading, state.fontSize, message, { if (live) session.history.dismiss() else detach() },
            if (!available || busy) null else ({
                if (live) session.history.refresh()
                else { previous = reading; attempt++ }
            }), sessions = detach)
    } else if (!live) {
        Column(Modifier.safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = detach) { Text("‹ Ghost Link") }
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(message)
            if (!busy && available) Button(onClick = { attempt++ }) { Text("Attach") }
        }
    } else {
        LiveScreen(session, attachment, window, workspace, hosts, remotes, show, keyboard) { keyboard = false }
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
    session: TerminalSession, attachment: Attach, window: WorkspaceWindow, workspace: Workspace,
    hosts: List<Host>, remotes: List<Remote>, show: (Attach?) -> Unit,
    keyboard: Boolean, keyboardRequested: () -> Unit,
) {
    val (host, remote) = attachment

    val graph = LocalContext.current.terminalGraph
    val vault = Library.vault(LocalContext.current)
    val state by workspace.observe().collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var drawer by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf<Host?>(null) }
    val shells = remotes.filter { it.host == host.id }.ifEmpty { listOf(remote) }
    fun change(block: () -> Attach) {
        scope.launch {
            graph.feedback.perform("Couldn’t update remote session.") {
                show(withContext(terminalIo) { block() })
            }
        }
    }
    fun switch(target: Host, shell: Remote) {
        drawer = false
        if (shell.id != remote.id) change {
            Attach(target, shell, false, vault.pages().find { it.id == shell.id })
        }
    }
    val add = { creating = host }
    val open = { drawer = true }
    Box(Modifier.fillMaxSize()) {
        FocusTerminal(
            info = TerminalPane(SessionId(remote.id), remote.label),
            session = session,
            showKeyboardOnOpen = keyboard,
            onKeyboardRequested = keyboardRequested,
            fontSize = state.fontSize,
            onFontSizeChange = workspace::resizeFont,
            fullscreen = state.fullscreen,
            drawerOpen = drawer,
            onFullscreen = workspace::setFullscreen,
            navigation = SessionNavigation(
                count = shells.size,
                add = add,
                choose = open,
                step = { delta ->
                    val index = shells.indexOfFirst { it.id == remote.id }
                    if (index >= 0) shells.getOrNull(index + delta)?.let { switch(host, it) }
                },
                rename = { editing = true },
                open = open,
                context = "Ghost Link · ${host.label}",
                readHistory = { privateMode ->
                    scope.launch(terminalIo) {
                        graph.feedback.perform {
                            if (privateMode) vault.privateMode(remote.id, true)
                            session.history?.freeze()
                        }
                    }
                },
            ),
            onClose = { show(null) },
            onNewSession = add,
            onCopy = { window.copy("Terminal", it, true) },
            onPaste = window.clip,
            onOpenLink = window.openInBrowser,
            onSystemBars = window.systemBars,
            feedback = graph.feedback,
            dictationEngines = graph.dictationEngines,
            dictationStore = graph.dictationStore,
            recorder = graph.recorder,
            config = graph.config,
        )
        if (!drawer) EdgeSwipe(open)
    }
    if (drawer) RemoteSwitcher(hosts, remotes, remote, ::switch,
        create = { drawer = false; creating = it }, detach = { show(null) },
        dismiss = { drawer = false })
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
}
