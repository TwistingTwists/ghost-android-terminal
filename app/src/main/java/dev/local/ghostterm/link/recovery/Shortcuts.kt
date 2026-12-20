package dev.local.ghostterm.link

import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkOp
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
    val live = withContext(access.io) {
        runCatching { runningIds(access.call(host.ticket, LinkOp.Discover, "")) }.getOrNull()
    } ?: return false
    val stale = snapshot.filterNot { it.id in live }
    if (stale.isEmpty()) return false
    return withContext(access.io) {
        runCatching { vault.removeShortcuts(stale) }.getOrDefault(false)
    }
}
