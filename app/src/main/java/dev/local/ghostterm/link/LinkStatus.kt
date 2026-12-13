package dev.local.ghostterm.link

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
        fun failure(detail: String) = when {
            "not authorized" in detail || "access revoked" in detail -> Denied
            "already attached" in detail -> Busy
            "Session unavailable" in detail -> Unavailable
            "Session ended" in detail -> Ended
            "Session limit reached" in detail -> Limit
            "host identity changed" in detail || "Invalid session" in detail ||
                "already used" in detail || "invalid address" in detail -> Invalid
            "unreachable" in detail -> Unreachable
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

// Android may briefly lose its default route while QUIC still has a working path.
internal fun inputReady(status: LinkStatus, available: Boolean, slow: Boolean) =
    status == LinkStatus.Live && (available || !slow)
