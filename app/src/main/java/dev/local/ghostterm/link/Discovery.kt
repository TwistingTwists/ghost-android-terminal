package dev.local.ghostterm.link

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.ui.input.terminalIo
import dev.local.ghostterm.ui.workspace.WorkspaceNavigation
import kotlinx.coroutines.withContext

private val shellId = Regex("[a-zA-Z0-9_-]{1,64}")

internal fun runningIds(reply: String): List<String> {
    if (reply.isEmpty()) return emptyList()
    val ids = reply.lines()
    require(ids.size <= 24 && ids.all { it.matches(shellId) })
    return ids.distinct()
}

// The host may be unreachable or too old to support discovery. Only a valid
// response for this phone can confirm that a previously saved shell is gone.
internal suspend fun pruneShortcuts(vault: Vault, access: LinkAccess, host: Host, saved: List<Remote>): Boolean {
    val snapshot = saved.filter { it.host == host.id }
    if (snapshot.isEmpty()) return false
    val live = withContext(terminalIo) {
        runCatching { runningIds(access.call(host.ticket, "discover", "")) }.getOrNull()
    } ?: return false
    val stale = snapshot.filterNot { it.id in live }
    if (stale.isEmpty()) return false
    return withContext(terminalIo) {
        runCatching { vault.removeShortcuts(stale) }.getOrDefault(false)
    }
}

// Opening the modal drawer is explicit even over history. An always-present
// sidebar should stay quiet while the reader or settings has focus.
internal fun WorkspaceNavigation.shouldCheckShortcuts(online: Boolean, reading: Boolean): Boolean =
    online && sessionsVisible(reading)

/** Check only while the user is looking at a shell list. Recovery remains opt-in. */
@Composable
internal fun CheckShortcuts(hosts: List<Host>, remotes: List<Remote>, vault: Vault = Library.vault(LocalContext.current), onPruned: () -> Unit) {
    val access = CurrentAccess.current
    val owner = LocalLifecycleOwner.current
    for (host in hosts) key(host.id) {
        val saved by rememberUpdatedState(remotes)
        if (saved.any { it.host == host.id }) LaunchedEffect(owner, host, access) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (pruneShortcuts(vault, access, host, saved)) onPruned()
                kotlinx.coroutines.awaitCancellation()
            }
        }
    }
}

/**
 * Opt-in host shell discovery lifecycle.
 *
 * ```
 *   Idle --[search()]--> Loading --[ok]--> Found(ids) --[hide()]--> Idle
 *     ^                     |                 |
 *     |                  [error]          [search()]
 *     |                     v                 |
 *     +---[saved changed]-- Failed(message) --+--> Loading
 * ```
 */
internal sealed interface DiscoveryState {
    data object Idle : DiscoveryState
    data object Loading : DiscoveryState
    data class Found(val ids: List<String>) : DiscoveryState
    data class Failed(val message: String) : DiscoveryState
}

internal class DiscoveryController(
    val state: DiscoveryState,
    val search: () -> Unit,
    val hide: () -> Unit,
) {
    val loading get() = state == DiscoveryState.Loading
    val hasResults get() = state is DiscoveryState.Found
}

@Composable
internal fun rememberDiscovery(host: Host, saved: List<Remote>): DiscoveryController {
    val access = CurrentAccess.current
    val scope = rememberCoroutineScope()
    var state by remember(host.id, saved) { mutableStateOf<DiscoveryState>(DiscoveryState.Idle) }
    val runner = remember(host.id, saved, scope) { SingleFlight(scope, terminalIo) }
    DisposableEffect(runner) { onDispose { runner.close() } }
    return DiscoveryController(
        state = state,
        search = {
            runner.launch(
                onStart = { state = DiscoveryState.Loading },
                onSuccess = { state = DiscoveryState.Found(it) },
                onCancel = { if (state == DiscoveryState.Loading) state = DiscoveryState.Idle },
                onError = { failure ->
                    val message = when (failure) {
                        is java.io.IOException ->
                            if ("unknown variant" in failure.message.orEmpty()) "Update ghostd to find shells."
                            else LinkStatus.failure(failure.message.orEmpty()).message
                        is IllegalArgumentException -> "Invalid shell list"
                        else -> LinkStatus.failure(failure.message.orEmpty()).message
                    }
                    state = DiscoveryState.Failed(message)
                },
            ) {
                val reply = io { access.call(host.ticket, "discover", "") }
                runningIds(reply)
            }
        },
        hide = { if (state is DiscoveryState.Found) state = DiscoveryState.Idle },
    )
}

/** Only an explicit Save shortcut can add a discovered shell. */
@Composable
internal fun DiscoveryResults(host: Host, saved: List<Remote>, discovery: DiscoveryController, recover: (Remote) -> Unit) {
    when (val current = discovery.state) {
        DiscoveryState.Idle, DiscoveryState.Loading -> Unit
        is DiscoveryState.Failed -> Text(current.message, color = MaterialTheme.colorScheme.error)
        is DiscoveryState.Found -> {
            val ids = current.ids
            if (ids.isEmpty()) Text("No running shells for this phone.")
            ids.forEach { id ->
                val known = saved.find { it.id == id }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(known?.label ?: "Shell · ${id.take(8)}", Modifier.weight(1f))
                    if (known != null) Text("Saved", style = MaterialTheme.typography.labelMedium)
                    else TextButton(onClick = { recover(Remote(id, "Shell · ${id.take(8)}", host.id, privateHistory = true)) }) {
                        Text("Save shortcut")
                    }
                }
            }
            if (ids.any { id -> saved.none { it.id == id } }) {
                Text("Recovered shortcuts start with private history.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
