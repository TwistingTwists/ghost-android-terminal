package dev.local.ghostterm.ui.link

import dev.local.ghostterm.link.TransferState
import dev.local.ghostterm.ui.notices.NoticeTone

/**
 * One display-only projection of [TransferState] shared by the Files dialog, the transfers
 * list and live chips. Every surface reads the same status, concise file label, human size
 * and bounded progress instead of formatting raw state on its own.
 */
internal data class TransferPresentation(
    val status: String,
    val badge: String,
    val fileName: String?,
    val size: String?,
    val progress: Float?,
    val progressText: String?,
    val tone: NoticeTone,
) {
    /** File label plus either live progress or total size. */
    val detail: String?
        get() = listOfNotNull(fileName, progressText ?: size)
            .joinToString(" · ")
            .takeIf { it.isNotEmpty() }

    /** Short status line used by the host transfers list. */
    val badgeWithFile: String
        get() = fileName?.let { "$badge · $it" } ?: badge
}

internal fun transferPresentation(state: TransferState): TransferPresentation {
    val file = state.file
    val copy = state as? TransferState.Copying
    val batch = when (state) {
        is TransferState.Copying -> state.batch
        is TransferState.Exporting -> state.batch
        else -> null
    }
    val batchSuffix = batch?.takeIf { it.total > 1 }?.let { " ${it.index}/${it.total}" }.orEmpty()
    val badge = when (state) {
        TransferState.Checking -> "Checking"
        TransferState.Preparing -> "Preparing"
        is TransferState.Exporting -> "Saving$batchSuffix"
        TransferState.Discarding -> "Discarding"
        is TransferState.Copying -> (if (state.item.sending) "Sending" else "Receiving") + batchSuffix
        is TransferState.Offered -> "Ready to send"
        is TransferState.Paused -> "Paused"
        is TransferState.Verified -> "Ready to save"
        is TransferState.Failed -> "Transfer failed"
        is TransferState.Idle -> state.message
    }
    val status = if (batchSuffix.isNotEmpty()) "$badge…" else state.message
    val tone = when (state) {
        is TransferState.Working -> NoticeTone.Progress
        is TransferState.Paused -> NoticeTone.Warning
        is TransferState.Verified -> NoticeTone.Success
        is TransferState.Failed -> NoticeTone.Error
        is TransferState.Offered, is TransferState.Idle -> NoticeTone.Info
    }
    return TransferPresentation(
        status = status,
        badge = badge,
        fileName = file?.let { conciseFileName(it.name) },
        size = file?.let { transferSize(it.size) },
        progress = copy?.progress,
        progressText = copy?.let { transferProgressLabel(it.bytes, it.item.size) },
        tone = tone,
    )
}

private const val KIB = 1024L
private const val MIB = 1024L * 1024L

/** Human-readable binary file size with one decimal for KiB and MiB. */
internal fun transferSize(bytes: Long): String {
    val value = bytes.coerceAtLeast(0L)
    return when {
        value < KIB -> "$value B"
        value < MIB -> formatOneDecimal(value, KIB, "KiB")
        else -> formatOneDecimal(value, MIB, "MiB")
    }
}

/** Exact half-up 1-decimal binary unit formatting matching `String.format(Locale.US, "%.1f", ...)`. */
private fun formatOneDecimal(value: Long, divisor: Long, unit: String): String {
    val whole = value / divisor
    val rem = value % divisor
    val tenths = (rem * 10L + divisor / 2L) / divisor
    return if (tenths == 10L) {
        "${whole + 1L}.0 $unit"
    } else {
        "$whole.$tenths $unit"
    }
}

/**
 * "1.0 MiB of 2.0 MiB · 50%" while the total is known, or just the copied amount when the
 * offer has no bytes. The percentage is truncated and clamped so it never reads 100% early.
 */
internal fun transferProgressLabel(bytes: Long, total: Long): String {
    val done = bytes.coerceAtLeast(0L)
    if (total <= 0L) return transferSize(done)
    val bounded = done.coerceAtMost(total)
    val percent = (bounded * 100 / total).toInt().coerceIn(0, 100)
    return "${transferSize(bounded)} of ${transferSize(total)} · $percent%"
}

/** Keeps both ends of a long filename and its extension inside [maxChars]. */
internal fun conciseFileName(name: String, maxChars: Int = 28): String {
    require(maxChars >= 8) { "maxChars must be at least 8" }
    if (name.length <= maxChars) return name
    val dot = name.lastIndexOf('.')
    val extension = if (dot > 0 && name.length - dot <= 12) name.substring(dot) else ""
    val stemChars = maxChars - 1 - extension.length
    if (stemChars < 4) return name.take(maxChars - 1).trimEnd() + "…"
    val stem = name.substring(0, name.length - extension.length)
    val head = (stemChars + 1) / 2
    val tail = stemChars - head
    val prefix = stem.take(head).trimEnd()
    val suffix = if (tail > 0) stem.takeLast(tail).trimStart() else ""
    return "$prefix…$suffix$extension"
}
