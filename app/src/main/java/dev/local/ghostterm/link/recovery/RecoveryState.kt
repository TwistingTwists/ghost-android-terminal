package dev.local.ghostterm.link

import dev.local.ghostterm.reader.SavedPage

/**
 * Remote shell creation vs. attach-only ownership for one [LinkConnection].
 *
 * ```
 *   New --[dispatch()]--> Dispatched --[observe(Live)]--> Attached
 *    |                       |                               |
 *    | [observe(Offline)]    +-[dispatch()/non-Connecting]-->+--> AttachOnly
 *    +--> New                                                      |
 *                             [observe(Ended/Unavailable)] --------+--> Ended
 *                             [close()] ------------------------------> Closed
 * ```
 *
 * An offline skip is the only failure that permits sending Create later.
 */
internal enum class ShellPhase {
    New, Dispatched, AttachOnly, Attached, Ended, Closed;

    fun dispatch(): ShellPhase = when (this) {
        New -> Dispatched
        Dispatched, AttachOnly, Attached -> AttachOnly
        Ended, Closed -> error("Shell has ended")
    }

    fun observe(status: LinkStatus): ShellPhase = when {
        this == Closed || this == Ended -> this
        status == LinkStatus.Ended || status == LinkStatus.Unavailable -> Ended
        status == LinkStatus.Live -> Attached
        status != LinkStatus.Connecting && this != New -> AttachOnly
        else -> this
    }
}

/**
 * Reconnection and backoff lifecycle for one [LinkConnection].
 *
 * ```
 *   Connecting(since?) --[live(slow)]--> Healthy <--> Degraded
 *      ^      |                             |            |
 *      |      +-----------[failed()]--------+------------+
 *      |                                                 v
 *      |                                      Backoff(deadline, since)
 *      |                                                 | [deadline elapsed]
 *      |                           +---------------------+---------------------+
 *      |                           v                                           v
 *      |              WaitingForForeground(since) <---------------> WaitingForRoute(since)
 *      |                           |                                           |
 *      |                           +------------[visible & online]-------------+
 *      |                                                 v
 *      +-------------[connecting()]--------------- Retrying(since)
 *
 *   [stop()] from any state --> Stopped (terminal)
 * ```
 */
internal sealed interface RecoveryPhase {
    val since: Long? get() = null
    data class Connecting(override val since: Long? = null) : RecoveryPhase
    data object Healthy : RecoveryPhase
    data object Degraded : RecoveryPhase
    data class Backoff(val deadline: Long, override val since: Long) : RecoveryPhase
    data class WaitingForForeground(override val since: Long) : RecoveryPhase
    data class WaitingForRoute(override val since: Long) : RecoveryPhase
    data class Retrying(override val since: Long) : RecoveryPhase
    data object Stopped : RecoveryPhase
}

/** One deadline per failure. Network and visibility events can only release it once. */
internal class RetrySchedule(private val now: () -> Long) {
    private val backoff = LinkRetry()
    var phase: RecoveryPhase = RecoveryPhase.Connecting()
        private set
    var recoveryMs = 0L
        private set

    fun connecting() {
        if (phase == RecoveryPhase.Stopped) return
        phase = RecoveryPhase.Connecting(phase.since)
    }

    fun live(slow: Boolean) {
        if (phase == RecoveryPhase.Stopped) return
        val next = if (slow) RecoveryPhase.Degraded else RecoveryPhase.Healthy
        if (phase == next) return
        val time = now()
        phase.since?.let { recoveryMs = time - it }
        backoff.healthChanged(time, slow)
        phase = next
    }

    fun failed(status: LinkStatus): Long {
        require(status.retry)
        check(phase != RecoveryPhase.Stopped) { "Recovery has stopped" }
        val time = now()
        val since = phase.since ?: time
        val delay = if (status == LinkStatus.Offline) 0L else backoff.disconnected(time)
        phase = RecoveryPhase.Backoff(time + delay, since)
        return delay
    }

    fun remaining(): Long = ((phase as? RecoveryPhase.Backoff)?.deadline?.minus(now()) ?: 0L).coerceAtLeast(0L)

    fun claim(visible: Boolean, online: Boolean): Boolean {
        val since = when (val current = phase) {
            is RecoveryPhase.Backoff -> {
                if (now() < current.deadline) return false
                current.since
            }
            is RecoveryPhase.WaitingForRoute -> current.since
            is RecoveryPhase.WaitingForForeground -> current.since
            else -> return false
        }
        phase = when {
            !visible -> RecoveryPhase.WaitingForForeground(since)
            !online -> RecoveryPhase.WaitingForRoute(since)
            else -> RecoveryPhase.Retrying(since)
        }
        return phase is RecoveryPhase.Retrying
    }

    fun stop() { phase = RecoveryPhase.Stopped }
}

/**
 * Reader pin ownership across reconnects.
 *
 * ```
 *   Following(copy?) --[interrupted(keep=true) / pin()]--> Holding(copy?)
 *      ^     |                                                 |
 *      |     +---[live()]---> Following(null)                  |
 *      +-----------------[returnLive() / retry(resumeLive)]----+
 * ```
 */
internal sealed interface ReaderMode {
    val copy: SavedPage?
    data class Following(override val copy: SavedPage? = null) : ReaderMode
    data class Holding(override val copy: SavedPage?) : ReaderMode

    fun interrupted(page: SavedPage?, keep: Boolean): ReaderMode =
        if (this is Holding || keep) Holding(page) else Following(page)

    fun live(): ReaderMode = if (this is Holding) this else Following()
}

/**
 * Scrollback and screen presentation state derived for [LinkedScreen].
 *
 * ```
 *   Live --[reader / offline scroll]--> Reading(live=true)
 *    | ^                                   |        ^
 *    | | [reconnect while following]       | [drop] | [reconnect while holding]
 *    | +--- Live(paused, recoveryCopy) <---+        v
 *    |          | [no frame / permanent]  Reading(live=false)
 *    +--------> Disconnected(canRetry)       | [reconnect + unread]
 *                                            v
 *                                     Reading(live=true, newOutput=true)
 * ```
 */
internal sealed interface LinkedView {
    val message: String
    val holding: Boolean

    data class Live(
        override val message: String,
        val paused: String?,
        val recoveryCopy: SavedPage?,
    ) : LinkedView {
        override val holding: Boolean get() = false
    }

    data class Reading(
        val page: SavedPage,
        override val message: String,
        val live: Boolean,
        val newOutput: Boolean,
        val hasLivePage: Boolean,
        override val holding: Boolean,
    ) : LinkedView

    data class Disconnected(
        override val message: String,
        val canRetry: Boolean,
    ) : LinkedView {
        override val holding: Boolean get() = false
    }
}

internal fun resolveLinkedView(
    status: LinkStatus,
    available: Boolean,
    slow: Boolean,
    unread: Boolean,
    attempt: Int,
    pinned: Boolean,
    keepReading: Boolean,
    hasFrame: Boolean,
    hasLivePage: Boolean,
    reading: SavedPage?,
): LinkedView {
    val live = status == LinkStatus.Live
    val busy = status == LinkStatus.Connecting
    val ready = inputReady(status, available, slow)
    val holding = pinned || keepReading || (live && hasLivePage)
    val message = when {
        !available && (!live || slow) -> "Offline · waiting for network"
        live && pinned -> "Reconnected · reading saved copy"
        live -> "Local history"
        busy && attempt > 0 -> "Reconnecting…"
        status.retry -> "Reconnecting…"
        else -> status.message
    }
    val recovering = !live && (status.retry || busy) && hasFrame
    val stayOnScreen = recovering && !pinned && !keepReading
    return when {
        reading != null && !stayOnScreen -> LinkedView.Reading(
            page = reading,
            message = message,
            live = live,
            newOutput = live && unread,
            hasLivePage = hasLivePage,
            holding = holding,
        )
        !live && !stayOnScreen -> LinkedView.Disconnected(
            message = message,
            canRetry = !busy && available && status != LinkStatus.Ended,
        )
        else -> LinkedView.Live(
            message = message,
            paused = when {
                ready -> null
                !available -> "Offline · input paused"
                else -> "Reconnecting…"
            },
            recoveryCopy = if (stayOnScreen) reading else null,
        )
    }
}
