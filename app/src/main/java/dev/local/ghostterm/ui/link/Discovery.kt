package dev.local.ghostterm.ui.link

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.local.ghostterm.async.SingleFlight
import dev.local.ghostterm.link.Vault
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.pruneShortcutsBatch
import dev.local.ghostterm.link.runningIds
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.linkError
import kotlinx.coroutines.launch

/** Check only while the user is looking at a shell list. Recovery remains opt-in. */
@Composable
internal fun CheckShortcuts(hosts: List<Host>, remotes: List<Remote>, vault: Vault, onPruned: () -> Unit) {
    val access = CurrentAccess.current
    val owner = LocalLifecycleOwner.current
    val latestHosts by rememberUpdatedState(hosts)
    val latestRemotes by rememberUpdatedState(remotes)
    val latestOnPruned by rememberUpdatedState(onPruned)
    LaunchedEffect(owner, access) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val checked = mutableSetOf<Pair<String, String>>()
            snapshotFlow {
                val currentRemotes = latestRemotes
                val currentHosts = latestHosts
                val withRemotes = currentRemotes.mapTo(mutableSetOf()) { it.host }
                val pending = currentHosts.filter { it.id in withRemotes && (it.id to it.ticket) !in checked }
                pending to currentRemotes
            }.collect { (pending, snapshotRemotes) ->
                if (pending.isEmpty()) return@collect
                pending.forEach { checked.add(it.id to it.ticket) }
                launch {
                    pruneShortcutsBatch(vault, access, pending, snapshotRemotes) { latestOnPruned() }
                }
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
    var state by remember(host.id, saved, access) { mutableStateOf<DiscoveryState>(DiscoveryState.Idle) }
    val runner = remember(host.id, saved, access, scope) { SingleFlight(scope, access.io) }
    DisposableEffect(runner) { onDispose { runner.close() } }
    return DiscoveryController(
        state = state,
        search = {
            runner.launch(
                onStart = { state = DiscoveryState.Loading },
                onSuccess = { state = DiscoveryState.Found(it) },
                onError = { failure ->
                    val message = when (failure) {
                        is java.io.IOException ->
                            if (failure.linkError() == LinkError.Unsupported) "Update ghostd to find shells."
                            else LinkStatus.failure(failure.linkError()).message
                        is IllegalArgumentException -> "Invalid shell list"
                        else -> throw failure
                    }
                    state = DiscoveryState.Failed(message)
                },
            ) {
                val reply = io { access.call(host.ticket, LinkOp.Discover, "") }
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
