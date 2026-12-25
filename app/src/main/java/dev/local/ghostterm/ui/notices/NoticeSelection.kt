package dev.local.ghostterm.ui.notices

import androidx.compose.runtime.compositionLocalOf
import dev.local.ghostterm.async.NoticeId
import dev.local.ghostterm.async.PresentationToken

/**
 * Stable source priority used only to break ties when two receipts share the exact same
 * monotonic [NoticeCandidate.admittedAtMs]. Never depends on recomposition or list order.
 */
internal enum class NoticeSourceOrder {
    CONNECTION,
    PASTE,
    GAP,
    TRANSFER,
    IMAGE_READY,
    ACTION_FEEDBACK,
}

internal enum class NoticeTone {
    Info,
    Progress,
    Success,
    Warning,
    Error,
}

internal data class NoticeAction(
    val label: String,
    val onClick: () -> Unit,
)

/**
 * Neutral receipt descriptor produced by an owning feature's local [dev.local.ghostterm.async.NoticeQueue].
 * The UI package never imports feature packages or stores receipt state itself.
 */
internal data class NoticeCandidate(
    val id: NoticeId,
    val admittedAtMs: Long,
    val source: NoticeSourceOrder,
    val hostId: String = "",
    val text: String,
    val detail: String? = null,
    val tone: NoticeTone,
    val omitted: Int = 0,
    val action: NoticeAction? = null,
    val dismiss: () -> Unit,
    val present: (NoticeId, PresentationToken) -> Boolean,
    val hide: (PresentationToken) -> Unit,
)

/**
 * Ongoing condition chip rendered independently of transient [NoticeCandidate] receipts.
 * Never carries a receipt ID or presentation timer.
 */
internal data class LiveChip(
    val key: String,
    val text: String,
    val detail: String? = null,
    val progress: Float? = null,
    val tone: NoticeTone,
    val action: NoticeAction? = null,
    val dismiss: (() -> Unit)? = null,
    val dismissDescription: String = "Dismiss",
    val hostId: String = "",
    val source: NoticeSourceOrder = NoticeSourceOrder.CONNECTION,
    val isTransfer: Boolean = false,
)

/** Ambient live chips and receipts provided across surfaces without coupling UI packages to features. */
internal data class AmbientNotices(
    val liveChipsProvider: () -> List<LiveChip> = { emptyList() },
    val receipts: List<NoticeCandidate> = emptyList(),
    val covered: Boolean = false,
    val onOpenTransfers: (() -> Unit)? = null,
)

internal val LocalAmbientNotices = compositionLocalOf { AmbientNotices() }

internal data class NoticeClearance(
    val topStartDp: Int = 0,
    val topEndDp: Int = 0,
    val bottomCenterDp: Int = 0,
)

internal data class NoticeSurfaceRoom(
    val widthDp: Float,
    val heightDp: Float,
    val reserveTopStart: Boolean = false,
    val reserveTopEnd: Boolean = false,
    val reserveBottomCenter: Boolean = false,
)

internal const val NOTICE_TOP_START_CLEARANCE_DP = 56
internal const val NOTICE_TOP_END_CLEARANCE_DP = 96
internal const val NOTICE_BOTTOM_CENTER_CLEARANCE_DP = 72
private const val NOTICE_HORIZONTAL_MARGIN_DP = 16f
private const val NOTICE_VERTICAL_MARGIN_DP = 16f
private const val COMPACT_WIDTH_DP = 360f
private const val COMPACT_HEIGHT_DP = 240f
private const val MIN_NOTICE_WIDTH_DP = 140f
private const val MIN_NOTICE_HEIGHT_DP = 56f

private val NoticeCandidateOrder: Comparator<NoticeCandidate> = compareBy(
    { it.admittedAtMs },
    { it.source.ordinal },
    { it.hostId },
    { it.id.value },
)

private val LiveChipOrder: Comparator<LiveChip> = compareBy(
    { it.source.ordinal },
    { it.hostId },
    { it.key },
)

/**
 * Selects the single oldest eligible receipt head across independent local queues.
 * Ties break deterministically by [NoticeSourceOrder], then [NoticeCandidate.hostId],
 * then globally unique [NoticeId].
 */
internal fun selectWinningNotice(candidates: List<NoticeCandidate>): NoticeCandidate? =
    candidates.minWithOrNull(NoticeCandidateOrder)

internal fun noticeClearance(room: NoticeSurfaceRoom): NoticeClearance = NoticeClearance(
    topStartDp = if (room.reserveTopStart) NOTICE_TOP_START_CLEARANCE_DP else 0,
    topEndDp = if (room.reserveTopEnd) NOTICE_TOP_END_CLEARANCE_DP else 0,
    bottomCenterDp = if (room.reserveBottomCenter) NOTICE_BOTTOM_CENTER_CLEARANCE_DP else 0,
)

internal fun isCompactNoticeRoom(room: NoticeSurfaceRoom): Boolean {
    val clearance = noticeClearance(room)
    val usableWidth = room.widthDp - clearance.topStartDp - clearance.topEndDp - NOTICE_HORIZONTAL_MARGIN_DP
    return usableWidth < COMPACT_WIDTH_DP || room.heightDp < COMPACT_HEIGHT_DP
}

/**
 * Returns `false` when the available space is too small to render a receipt chip without
 * obscuring reserved sidebar, draft, or dictation transcript zones. When `false`, no receipt
 * receives a presentation token so every local queue stays paused with full remaining time.
 */
internal fun canRenderNotice(room: NoticeSurfaceRoom): Boolean {
    val clearance = noticeClearance(room)
    val usableWidth = room.widthDp - clearance.topStartDp - clearance.topEndDp - NOTICE_HORIZONTAL_MARGIN_DP
    val usableHeight = room.heightDp - clearance.bottomCenterDp - NOTICE_VERTICAL_MARGIN_DP
    return usableWidth >= MIN_NOTICE_WIDTH_DP && usableHeight >= MIN_NOTICE_HEIGHT_DP
}

/**
 * Groups multiple concurrent transfer chips into one compact actionable host-list chip while
 * preserving non-transfer live chips (such as reconnect) independently and keeping recovery
 * and host-list actions reachable in compact layouts.
 */
internal fun groupLiveChips(
    chips: List<LiveChip>,
    compact: Boolean,
    onOpenTransfers: (() -> Unit)? = null,
): List<LiveChip> {
    if (chips.isEmpty()) return emptyList()
    val transfers = chips.filter { it.isTransfer }
    val others = chips.filterNot { it.isTransfer }
    val normalizedOthers = others.map { chip ->
        if (compact) chip.copy(detail = null) else chip
    }
    val groupedTransfers = when (transfers.size) {
        0 -> emptyList()
        1 -> {
            val single = transfers.single()
            val action = single.action ?: onOpenTransfers?.let { NoticeAction("Files", it) }
            listOf(if (compact) single.copy(detail = null, action = action) else single.copy(action = action))
        }
        else -> {
            val hostSummary = transfers
                .mapNotNull { it.hostId.ifBlank { null } }
                .distinct()
                .takeIf { it.isNotEmpty() }
                ?.joinToString(", ")
            val combinedProgress = if (transfers.all { it.progress != null }) {
                transfers.map { (it.progress ?: 0f).coerceIn(0f, 1f) }.average().toFloat()
            } else {
                null
            }
            val tone = when {
                transfers.any { it.tone == NoticeTone.Error } -> NoticeTone.Error
                transfers.any { it.tone == NoticeTone.Warning } -> NoticeTone.Warning
                transfers.any { it.tone == NoticeTone.Progress } -> NoticeTone.Progress
                transfers.any { it.tone == NoticeTone.Success } -> NoticeTone.Success
                else -> NoticeTone.Info
            }
            val actionLabel = if (compact) "Open" else "Files"
            listOf(
                LiveChip(
                    key = "transfers-summary",
                    text = if (compact) "${transfers.size} files" else "${transfers.size} transfers",
                    detail = if (compact) null else hostSummary,
                    progress = combinedProgress,
                    tone = tone,
                    action = onOpenTransfers?.let { NoticeAction(actionLabel, it) },
                    source = NoticeSourceOrder.TRANSFER,
                    isTransfer = true,
                ),
            )
        }
    }
    return (normalizedOthers + groupedTransfers).sortedWith(LiveChipOrder)
}

/**
 * Coordinates one presentation lease per UI surface without owning receipt state or timers.
 *
 * On swap or [release], invokes only the previous candidate's `hide(oldToken)`. During
 * configuration rotation, a new surface issues a fresh token directly to the surviving owner,
 * and a late [release] from the old slot sends only its invalidated token so the owner leaves
 * the new presentation untouched.
 */
internal class NoticePresentationSlot(
    private val nextToken: () -> PresentationToken = PresentationToken::next,
) {
    private class Active(
        val id: NoticeId,
        val token: PresentationToken,
        var hide: (PresentationToken) -> Unit,
    )

    private var active: Active? = null

    val activeId: NoticeId? get() = active?.id
    val activeToken: PresentationToken? get() = active?.token

    fun update(winner: NoticeCandidate?, eligible: Boolean): PresentationToken? {
        if (!eligible || winner == null) {
            release()
            return null
        }
        val current = active
        if (current != null && current.id == winner.id) {
            current.hide = winner.hide
            return current.token
        }
        if (current != null) {
            active = null
            current.hide(current.token)
        }
        val token = nextToken()
        return if (winner.present(winner.id, token)) {
            active = Active(winner.id, token, winner.hide)
            token
        } else {
            null
        }
    }

    fun release() {
        val current = active ?: return
        active = null
        current.hide(current.token)
    }
}
