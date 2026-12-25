package dev.local.ghostterm.link.transport

/**
 * Default Android network route tracking with debounced route and link/capability refresh.
 *
 * ```
 *   Online(handle, links?, caps?) --[select(null) / lost(handle)]--> Offline
 *      ^             |                                                  |
 *      |      [select(other)]                                    [select(handle)]
 *      +-------------+--------------------------------------------------+
 *
 *   [close()] from any state --> Closed (terminal; cancels pending route & refresh tasks)
 * ```
 *
 * [state] and [accepts] update immediately on [select] so subsequent callbacks for the new handle
 * are never dropped. A genuine `Offline -> Online` transition notifies [route] immediately for fast
 * reconnect; rapid handoff/flap transitions coalesce into a single trailing [route] callback.
 * Android may deliver a late loss for the previous default network.
 */
internal class RouteChanges<L : Any, C : Any>(
    private val route: (Long?) -> Unit,
    private val changed: () -> Unit,
    private val schedule: (Runnable) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val scheduleRoute: (Runnable) -> Unit = schedule,
    private val cancelRoute: (Runnable) -> Unit = cancel,
) : AutoCloseable {
    private sealed interface RouteState<out L : Any, out C : Any> {
        data object Offline : RouteState<Nothing, Nothing>
        data class Online<L : Any, C : Any>(val handle: Long, val links: L? = null, val capabilities: C? = null) :
            RouteState<L, C>
        data object Closed : RouteState<Nothing, Nothing>
    }

    private var state: RouteState<L, C> = RouteState.Online(0L)
    private var routePending = false
    private val routeNotify = Runnable { flushRoute() }
    private val refresh = Runnable { if (state != RouteState.Closed) changed() }

    fun select(handle: Long?) {
        val current = state
        if (current == RouteState.Closed) return
        if ((current as? RouteState.Online)?.handle == handle) return
        if (current == RouteState.Offline && handle == null) return
        cancel(refresh)
        state = if (handle == null) RouteState.Offline else RouteState.Online(handle)
        if (current == RouteState.Offline && handle != null && !routePending) {
            route(handle)
        } else {
            cancelRoute(routeNotify)
            routePending = true
            scheduleRoute(routeNotify)
        }
    }

    private fun flushRoute() {
        val current = state
        if (current == RouteState.Closed) return
        routePending = false
        cancel(refresh)
        route((current as? RouteState.Online)?.handle)
    }

    fun accepts(handle: Long) = (state as? RouteState.Online)?.handle == handle

    fun lost(handle: Long) {
        if ((state as? RouteState.Online)?.handle == handle) select(null)
    }

    fun links(handle: Long, value: L) {
        val online = state as? RouteState.Online<L, C> ?: return
        if (online.handle != handle) return
        state = online.copy(links = compare(online.links, value))
    }

    fun capabilities(handle: Long, value: C) {
        val online = state as? RouteState.Online<L, C> ?: return
        if (online.handle != handle) return
        state = online.copy(capabilities = compare(online.capabilities, value))
    }

    private fun <T> compare(previous: T?, next: T): T {
        if (previous != null && previous != next) {
            cancel(refresh)
            schedule(refresh)
        }
        return next
    }

    override fun close() {
        state = RouteState.Closed
        routePending = false
        cancel(refresh)
        cancelRoute(routeNotify)
    }
}
