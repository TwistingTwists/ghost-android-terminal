package dev.local.ghostterm.link

import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkOp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val shellId = Regex("[a-zA-Z0-9_-]{1,64}")
internal const val DEFAULT_PRUNE_CONCURRENCY = 6
internal const val DEFAULT_PRUNE_COALESCE_MS = 100L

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
    val live = withContext(access.io) {
        try {
            runningIds(access.call(host.ticket, LinkOp.Discover, ""))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    } ?: return false
    val liveSet = live.toHashSet()
    val stale = snapshot.filterNot { it.id in liveSet }
    if (stale.isEmpty()) return false
    return withContext(access.io) {
        try {
            vault.removeShortcuts(stale)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Checks [hosts] with bounded concurrency and coalesces stale shortcut removals across reachable
 * hosts into a single [Vault.removeShortcuts] + [onPruned] notification per batch window.
 * Each host is isolated so an unreachable or stalled host never blocks or cancels reachable hosts.
 */
internal suspend fun pruneShortcutsBatch(
    vault: Vault,
    access: LinkAccess,
    hosts: List<Host>,
    saved: List<Remote>,
    maxConcurrency: Int = DEFAULT_PRUNE_CONCURRENCY,
    coalesceMs: Long = DEFAULT_PRUNE_COALESCE_MS,
    onPruned: () -> Unit,
) {
    pruneShortcutsBatch(
        hosts = hosts,
        saved = saved,
        io = access.io,
        discover = { host -> runningIds(access.call(host.ticket, LinkOp.Discover, "")) },
        remove = { stale -> vault.removeShortcuts(stale) },
        maxConcurrency = maxConcurrency,
        coalesceMs = coalesceMs,
        onPruned = onPruned,
    )
}

internal suspend fun pruneShortcutsBatch(
    hosts: List<Host>,
    saved: List<Remote>,
    io: CoroutineDispatcher,
    discover: suspend (Host) -> List<String>,
    remove: (List<Remote>) -> Boolean,
    maxConcurrency: Int = DEFAULT_PRUNE_CONCURRENCY,
    coalesceMs: Long = DEFAULT_PRUNE_COALESCE_MS,
    onPruned: () -> Unit,
) {
    val byHost = saved.groupBy { it.host }
    val candidates = hosts.filter { !byHost[it.id].isNullOrEmpty() }
    if (candidates.isEmpty()) return

    val staleChannel = Channel<List<Remote>>(Channel.UNLIMITED)
    coroutineScope {
        val collector = launch {
            drainAndFlushStale(staleChannel, io, remove, onPruned, coalesceMs)
        }
        val permits = Semaphore(maxConcurrency.coerceAtLeast(1))
        try {
            supervisorScope {
                for (host in candidates) {
                    val snapshot = byHost[host.id].orEmpty()
                    launch {
                        permits.withPermit {
                            val live = try {
                                withContext(io) { discover(host) }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                null
                            } ?: return@withPermit
                            val liveSet = live.toHashSet()
                            val stale = snapshot.filterNot { it.id in liveSet }
                            if (stale.isNotEmpty()) staleChannel.trySend(stale)
                        }
                    }
                }
            }
        } finally {
            staleChannel.close()
        }
        collector.join()
    }
}

private suspend fun drainAndFlushStale(
    staleChannel: Channel<List<Remote>>,
    io: CoroutineDispatcher,
    remove: (List<Remote>) -> Boolean,
    onPruned: () -> Unit,
    coalesceMs: Long,
) {
    while (true) {
        val first = staleChannel.receiveCatching().getOrNull() ?: break
        val batch = ArrayList<Remote>(first.size)
        batch.addAll(first)
        while (true) {
            val next = staleChannel.tryReceive().getOrNull() ?: break
            batch.addAll(next)
        }
        if (coalesceMs > 0L) {
            withTimeoutOrNull(coalesceMs) {
                while (true) {
                    val more = staleChannel.receiveCatching().getOrNull() ?: break
                    batch.addAll(more)
                }
            }
        }
        val changed = withContext(io) {
            try {
                remove(batch)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
        if (changed) onPruned()
    }
}
