package dev.local.ghostterm.link.transport

import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import java.net.SocketTimeoutException

/** Stable JNI values shared with ghost-android/src/errors.rs. Never use enum ordinals. */
internal enum class LinkError(val code: Int) {
    Other(0), Denied(1), Busy(2), Unavailable(3), Ended(4), Limit(5), Invalid(6),
    Unreachable(7), Timeout(8), Reset(9), Closed(10), Unsupported(11), TooLarge(12),
    PartialMismatch(13), DestinationExists(14), Full(15), OfferChanged(16),
}

/** JNI calls the integer constructor. The message is diagnostic only. */
internal class LinkFailure(val error: LinkError, message: String) : IOException(message) {
    constructor(code: Int, message: String) : this(
        LinkError.entries.firstOrNull { it.code == code } ?: LinkError.Other, message,
    )
}

internal fun Exception.linkError(): LinkError = when {
    this is LinkFailure -> error
    this is SocketTimeoutException -> LinkError.Timeout
    (cause as? ErrnoException)?.errno == OsConstants.ENOSPC -> LinkError.Full
    else -> LinkError.Other
}
