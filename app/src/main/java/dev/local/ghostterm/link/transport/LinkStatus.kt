package dev.local.ghostterm.link.transport

internal enum class LinkStatus(val message: String, val retry: Boolean = false) {
    Connecting("Connecting…"),
    Live("Live"),
    Offline("Offline", true),
    Interrupted("Connection lost", true),
    Unreachable("Host unreachable", true),
    Ended("Shell ended"),
    Unavailable("Shell unavailable"),
    Busy("Shell already attached"),
    Denied("Access revoked · pair this phone again"),
    Limit("Host shell limit reached"),
    Invalid("Couldn’t verify the host or session");

    companion object {
        fun failure(error: LinkError) = when (error) {
            LinkError.Denied -> Denied
            LinkError.Busy -> Busy
            LinkError.Unavailable -> Unavailable
            LinkError.Ended -> Ended
            LinkError.Limit -> Limit
            LinkError.Invalid -> Invalid
            LinkError.Unreachable -> Unreachable
            else -> Interrupted
        }
    }
}

// A route hint or a brief successful attach must not re-arm the fast retry.
internal class LinkRetry {
    private var healthySince: Long? = null
    private var delayMs = 0L

    fun healthChanged(now: Long, slow: Boolean) {
        if (slow) endHealthyRun(now) else healthySince = now
    }

    private fun endHealthyRun(now: Long) {
        healthySince?.let { if (now - it >= 15_000L) delayMs = 0L }
        healthySince = null
    }

    fun disconnected(now: Long): Long {
        endHealthyRun(now)
        val wait = delayMs
        delayMs = if (wait == 0L) 1_000L else (2 * wait).coerceAtMost(30_000L)
        return wait
    }
}
