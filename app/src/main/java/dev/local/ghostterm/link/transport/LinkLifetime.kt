package dev.local.ghostterm.link.transport

/**
 * Shared native Ghost Link endpoint lease.
 *
 * ```
 *   Dormant --[useConnection()]--> Active(handle, readers=1..N)
 *      ^                              |          ^
 *      |                         [last exit]  [useConnection() cancels timer]
 *      |                              v          |
 *      +------[expire(timer)]------ Idle(handle, timer)
 *
 *   [close()] from any state --> Closed (terminal; cancels timer & releases handle)
 * ```
 *
 * Only the last reader starts the idle timer. Locking releases even an active handle.
 */
internal class LinkLifetime(
    private val open: () -> Long,
    private val release: (Long) -> Unit,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
) : AutoCloseable {
    private sealed interface Lease {
        data object Dormant : Lease
        data object Closed : Lease
        sealed interface Open : Lease { val handle: Long }
        data class Active(override val handle: Long, val readers: Int) : Open
        data class Idle(override val handle: Long, val timer: Runnable) : Open
    }

    private var lease: Lease = Lease.Dormant

    fun <T> useConnection(block: (Long) -> T): T {
        val handle = synchronized(this) {
            val next = when (val current = lease) {
                Lease.Closed -> error("Connection closed")
                Lease.Dormant -> Lease.Active(open(), 1)
                is Lease.Active -> current.copy(readers = current.readers + 1)
                is Lease.Idle -> {
                    cancel(current.timer)
                    Lease.Active(current.handle, 1)
                }
            }
            lease = next
            next.handle
        }
        return try { block(handle) } finally { finished() }
    }

    @Synchronized fun ifOpen(block: (Long) -> Unit) {
        (lease as? Lease.Open)?.let { block(it.handle) }
    }

    @Synchronized private fun finished() {
        val current = lease as? Lease.Active ?: return
        if (current.readers > 1) {
            lease = current.copy(readers = current.readers - 1)
            return
        }
        val timer = object : Runnable { override fun run() = expire(this) }
        lease = Lease.Idle(current.handle, timer)
        schedule(timer, 120_000L)
    }

    @Synchronized private fun expire(timer: Runnable) {
        val idle = lease as? Lease.Idle ?: return
        if (idle.timer !== timer) return
        lease = Lease.Dormant
        release(idle.handle)
    }

    @Synchronized override fun close() {
        val old = lease
        lease = Lease.Closed
        if (old is Lease.Idle) cancel(old.timer)
        if (old is Lease.Open) release(old.handle)
    }
}
