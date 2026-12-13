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

internal fun retryMillis(failures: Int) = (1000L shl failures.coerceIn(0, 5)).coerceAtMost(30_000L)
