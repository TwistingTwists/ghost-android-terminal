package dev.local.ghostterm.link

internal enum class LinkStatus(val message: String, val retry: Boolean = false) {
    Connecting("Connecting…"),
    Live("Live"),
    Offline("Offline", true),
    Interrupted("Connection lost", true),
    Prepared("Switching connection…", true),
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
            "replacement ready" in detail -> Prepared
            "unreachable" in detail -> Unreachable
            else -> Interrupted
        }
    }
}

internal fun retryMillis(failures: Int) = when (failures) {
    0 -> 0L
    1 -> 500L
    2 -> 1000L
    3 -> 2000L
    else -> 3000L
}
