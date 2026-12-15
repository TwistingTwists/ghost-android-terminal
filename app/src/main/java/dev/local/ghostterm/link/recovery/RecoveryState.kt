package dev.local.ghostterm.link

import dev.local.ghostterm.reader.SavedPage

/** An offline skip is the only failure that permits sending Create later. */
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

internal sealed interface RecoveryPhase {
    data object Connecting : RecoveryPhase
    data object Healthy : RecoveryPhase
    data object Degraded : RecoveryPhase
    data class Backoff(val deadline: Long) : RecoveryPhase
    data object WaitingForForeground : RecoveryPhase
    data object WaitingForRoute : RecoveryPhase
    data object Retrying : RecoveryPhase
    data object Stopped : RecoveryPhase
}

/** One deadline per failure. Network and visibility events can only release it once. */
internal class RetrySchedule(private val now: () -> Long) {
    private val backoff = LinkRetry()
    private var dropped: Long? = null
    var phase: RecoveryPhase = RecoveryPhase.Connecting
        private set
    var recoveryMs = 0L
        private set

    fun live(slow: Boolean) {
        val next = if (slow) RecoveryPhase.Degraded else RecoveryPhase.Healthy
        if (phase == next) return
        val time = now()
        dropped?.let { recoveryMs = time - it }
        dropped = null
        backoff.healthChanged(time, slow)
        phase = next
    }

    fun failed(status: LinkStatus): Long {
        require(status.retry)
        val time = now()
        if (dropped == null) dropped = time
        val delay = if (status == LinkStatus.Offline) 0L else backoff.disconnected(time)
        phase = RecoveryPhase.Backoff(time + delay)
        return delay
    }

    fun remaining(): Long = ((phase as? RecoveryPhase.Backoff)?.deadline?.minus(now()) ?: 0L).coerceAtLeast(0L)

    fun claim(visible: Boolean, online: Boolean): Boolean {
        when (val current = phase) {
            is RecoveryPhase.Backoff -> if (now() < current.deadline) return false
            RecoveryPhase.WaitingForRoute, RecoveryPhase.WaitingForForeground -> Unit
            else -> return false
        }
        phase = when {
            !visible -> RecoveryPhase.WaitingForForeground
            !online -> RecoveryPhase.WaitingForRoute
            else -> RecoveryPhase.Retrying
        }
        return phase == RecoveryPhase.Retrying
    }

    fun stop() { phase = RecoveryPhase.Stopped }
}

internal sealed interface ReaderMode {
    val copy: SavedPage?
    data class Following(override val copy: SavedPage? = null) : ReaderMode
    data class Holding(override val copy: SavedPage?) : ReaderMode

    fun interrupted(page: SavedPage?, keep: Boolean): ReaderMode =
        if (this is Holding || keep) Holding(page) else Following(page)

    fun live(): ReaderMode = if (this is Holding) this else Following()
}
