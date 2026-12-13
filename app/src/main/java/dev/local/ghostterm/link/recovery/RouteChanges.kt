package dev.local.ghostterm.link

/** Android may deliver a late loss for the previous default network. */
internal class RouteChanges<L : Any, C : Any>(
    private val route: (Long?) -> Unit,
    private val changed: () -> Unit,
    private val schedule: (Runnable) -> Unit,
    private val cancel: (Runnable) -> Unit,
) : AutoCloseable {
    private var current: Long? = 0L
    private var links: L? = null
    private var capabilities: C? = null
    private var active = true
    private val refresh = Runnable { if (active) changed() }

    fun select(handle: Long?) {
        if (!active || handle == current) return
        cancel(refresh)
        current = handle
        links = null
        capabilities = null
        route(handle)
    }

    fun accepts(handle: Long) = active && current == handle

    fun lost(handle: Long) {
        if (current == handle) select(null)
    }

    fun links(handle: Long, value: L) {
        if (active && current == handle) links = compare(links, value)
    }

    fun capabilities(handle: Long, value: C) {
        if (active && current == handle) capabilities = compare(capabilities, value)
    }

    private fun <T> compare(previous: T?, next: T): T {
        if (previous != null && previous != next) {
            cancel(refresh)
            schedule(refresh)
        }
        return next
    }

    override fun close() {
        active = false
        cancel(refresh)
    }
}
