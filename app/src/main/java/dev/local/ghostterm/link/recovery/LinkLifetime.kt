package dev.local.ghostterm.link

/** An attach call lasts as long as its reader, including silent periods. */
internal class LinkLifetime(
    private val open: () -> Long,
    private val release: (Long) -> Unit,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
) : AutoCloseable {
    private var owner: Long? = null
    private var users = 0
    private var pending: Runnable? = null
    private var closed = false

    fun <T> useConnection(block: (Long) -> T): T {
        val handle = synchronized(this) {
            check(!closed)
            pending?.let(cancel)
            pending = null
            val current = owner ?: open().also { owner = it }
            users++
            current
        }
        return try { block(handle) } finally { finished() }
    }

    @Synchronized fun ifOpen(block: (Long) -> Unit) {
        owner?.let(block)
    }

    @Synchronized private fun finished() {
        users--
        if (users != 0 || closed) return
        val timer = object : Runnable {
            override fun run() = expire(this)
        }
        pending = timer
        schedule(timer, 120_000L)
    }

    @Synchronized private fun expire(timer: Runnable) {
        if (pending !== timer) return
        pending = null
        owner?.let(release)
        owner = null
    }

    @Synchronized override fun close() {
        closed = true
        pending?.let(cancel)
        pending = null
        owner?.let(release)
        owner = null
    }
}
