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
