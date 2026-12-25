package dev.local.ghostterm.ui.notices

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.local.ghostterm.async.NoticeId

private val WarningAccent = Color(0xffffcb83)
private val ChipShape = RoundedCornerShape(8.dp)
private val MinTouchTarget = 40.dp
private val MaxChipWidth = 420.dp

private data class TonePalette(
    val container: Color,
    val content: Color,
    val secondary: Color,
    val accent: Color,
    val border: Color,
)

@Composable
private fun tonePalette(tone: NoticeTone): TonePalette {
    val scheme = MaterialTheme.colorScheme
    return when (tone) {
        NoticeTone.Info -> TonePalette(
            container = scheme.surfaceContainerHigh,
            content = scheme.onSurface,
            secondary = scheme.onSurfaceVariant,
            accent = scheme.onSurfaceVariant,
            border = scheme.surfaceVariant,
        )
        NoticeTone.Progress -> TonePalette(
            container = scheme.surfaceContainerHigh,
            content = scheme.onSurface,
            secondary = scheme.onSurfaceVariant,
            accent = scheme.primary,
            border = scheme.surfaceVariant,
        )
        NoticeTone.Success -> TonePalette(
            container = scheme.primaryContainer,
            content = scheme.onPrimaryContainer,
            secondary = scheme.onPrimaryContainer.copy(alpha = 0.8f),
            accent = scheme.primary,
            border = scheme.primary.copy(alpha = 0.35f),
        )
        NoticeTone.Warning -> TonePalette(
            container = scheme.surfaceContainerHigh,
            content = scheme.onSurface,
            secondary = scheme.onSurfaceVariant,
            accent = WarningAccent,
            border = WarningAccent.copy(alpha = 0.4f),
        )
        NoticeTone.Error -> TonePalette(
            container = scheme.errorContainer,
            content = scheme.onErrorContainer,
            secondary = scheme.onErrorContainer.copy(alpha = 0.85f),
            accent = scheme.error,
            border = scheme.error.copy(alpha = 0.45f),
        )
    }
}

/**
 * Shared receipt chip for one winning [NoticeCandidate].
 *
 * Announces politely once per [NoticeCandidate.id] without taking hardware keyboard focus.
 */
@Composable
internal fun NoticeReceiptChip(
    candidate: NoticeCandidate,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val palette = tonePalette(candidate.tone)
    val label = if (candidate.omitted > 0) {
        "${candidate.text} (+${candidate.omitted} omitted)"
    } else {
        candidate.text
    }
    key(candidate.id) {
        Surface(
            modifier = modifier
                .widthIn(max = MaxChipWidth)
                .focusProperties { canFocus = false },
            shape = ChipShape,
            color = palette.container,
            contentColor = palette.content,
            tonalElevation = 2.dp,
            shadowElevation = 2.dp,
            border = BorderStroke(1.dp, palette.border),
        ) {
            Row(
                modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(palette.accent),
                )
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(vertical = 6.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.content,
                        maxLines = if (compact) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val detail = candidate.detail
                    if (!compact && !detail.isNullOrBlank()) {
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.secondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                candidate.action?.let { action ->
                    ChipActionButton(action = action, color = palette.accent)
                }
                TextButton(
                    onClick = candidate.dismiss,
                    modifier = Modifier
                        .sizeIn(minWidth = MinTouchTarget, minHeight = MinTouchTarget)
                        .focusProperties { canFocus = false }
                        .semantics { contentDescription = "Dismiss notice" },
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Text(
                        text = "×",
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.secondary,
                    )
                }
            }
        }
    }
}

/**
 * Shared live condition chip for ongoing work (reconnect, transfers).
 * Never sets a live region so frequent byte updates stay silent for screen readers.
 */
@Composable
internal fun LiveStatusChip(
    chip: LiveChip,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val palette = tonePalette(chip.tone)
    Surface(
        modifier = modifier
            .widthIn(max = MaxChipWidth)
            .focusProperties { canFocus = false },
        shape = ChipShape,
        color = palette.container,
        contentColor = palette.content,
        tonalElevation = 2.dp,
        shadowElevation = 2.dp,
        border = BorderStroke(1.dp, palette.border),
    ) {
        Column(modifier = Modifier.padding(start = 10.dp, end = if (chip.action != null || chip.dismiss != null) 4.dp else 10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (chip.tone == NoticeTone.Progress && chip.progress == null) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 1.5.dp,
                        color = palette.accent,
                    )
                } else {
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(palette.accent),
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(vertical = 3.dp),
                ) {
                    Text(
                        text = chip.text,
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.content,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val detail = chip.detail
                    if (!compact && !detail.isNullOrBlank()) {
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                chip.action?.let { action ->
                    ChipActionButton(action = action, color = palette.accent)
                }
                chip.dismiss?.let { onDismiss ->
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .sizeIn(minWidth = MinTouchTarget, minHeight = MinTouchTarget)
                            .focusProperties { canFocus = false }
                            .semantics { contentDescription = chip.dismissDescription },
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Text(
                            text = "×",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.secondary,
                        )
                    }
                }
            }
            chip.progress?.let { progress ->
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 3.dp)
                        .height(2.dp),
                    color = palette.accent,
                    trackColor = palette.content.copy(alpha = 0.16f),
                )
            }
        }
    }
}

@Composable
private fun ChipActionButton(action: NoticeAction, color: Color) {
    TextButton(
        onClick = action.onClick,
        modifier = Modifier
            .sizeIn(minHeight = MinTouchTarget)
            .focusProperties { canFocus = false },
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            text = action.label,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            maxLines = 1,
        )
    }
}

@Composable
private fun bindWinningReceipt(
    receipts: List<NoticeCandidate>,
    eligible: Boolean,
    started: Boolean,
): NoticeCandidate? {
    val winner = remember(receipts) { selectWinningNotice(receipts) }
    val target = winner?.takeIf { eligible && started }
    val slot = remember { NoticePresentationSlot() }
    var acceptedId by remember(slot) { mutableStateOf<NoticeId?>(null) }

    DisposableEffect(slot, target?.id) {
        acceptedId = if (target != null) {
            target.id.takeIf { slot.update(target, eligible = true) != null }
        } else {
            slot.release()
            null
        }
        onDispose {
            slot.release()
            acceptedId = null
        }
    }
    return target?.takeIf { acceptedId == it.id }
}

/**
 * Terminal overlay rendered as a sibling of `AndroidView` inside the weighted terminal box.
 *
 * - Non-chip space passes every touch gesture straight through to the terminal.
 * - Grants a presentation token only when [eligible], lifecycle is at least `STARTED`, and
 *   [canRenderNotice] returns `true` for the cleared surface room.
 * - Respects remaining `WindowInsets.displayCutout` without double padding in normal mode
 *   (where `safeDrawing` already consumed those insets).
 */
@Composable
internal fun TerminalNoticeOverlay(
    liveChips: List<LiveChip>,
    receipts: List<NoticeCandidate>,
    eligible: Boolean,
    reserveTopStart: Boolean = false,
    reserveTopEnd: Boolean = false,
    reserveBottomCenter: Boolean = false,
    respectBottomCutout: Boolean = false,
    onOpenTransfers: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val cutoutSides = if (respectBottomCutout) {
        WindowInsetsSides.Horizontal + WindowInsetsSides.Top + WindowInsetsSides.Bottom
    } else {
        WindowInsetsSides.Horizontal + WindowInsetsSides.Top
    }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.displayCutout.only(cutoutSides)),
    ) {
        val room = NoticeSurfaceRoom(
            widthDp = maxWidth.value,
            heightDp = maxHeight.value,
            reserveTopStart = reserveTopStart,
            reserveTopEnd = reserveTopEnd,
            reserveBottomCenter = reserveBottomCenter,
        )
        val compact = isCompactNoticeRoom(room)
        val clearance = noticeClearance(room)
        val roomAllowsReceipt = canRenderNotice(room)
        val presented = bindWinningReceipt(
            receipts = receipts,
            eligible = eligible && roomAllowsReceipt,
            started = started,
        )
        val visibleLive = remember(liveChips, compact, onOpenTransfers) {
            groupLiveChips(liveChips, compact = compact, onOpenTransfers = onOpenTransfers)
        }
        if ((eligible && started && visibleLive.isNotEmpty()) || presented != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(
                        start = clearance.topStartDp.dp + 8.dp,
                        end = clearance.topEndDp.dp + 8.dp,
                        top = 4.dp,
                        bottom = clearance.bottomCenterDp.dp + 8.dp,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (eligible && started) {
                    visibleLive.forEach { chip ->
                        key(chip.key) {
                            LiveStatusChip(chip = chip, compact = compact)
                        }
                    }
                }
                presented?.let { candidate ->
                    NoticeReceiptChip(candidate = candidate, compact = compact)
                }
            }
        }
    }
}

/**
 * Inline notice host bar for non-terminal surfaces (`Hub`, empty `WorkspaceScreen`, and
 * `WorkspaceSettings` branches). Reuses the exact same presentation-token and grouping rules.
 */
@Composable
internal fun NoticeHostBar(
    liveChips: List<LiveChip> = emptyList(),
    receipts: List<NoticeCandidate>,
    eligible: Boolean,
    compact: Boolean = false,
    onOpenTransfers: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    liveChipsProvider: (() -> List<LiveChip>)? = null,
) {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val presented = bindWinningReceipt(
        receipts = receipts,
        eligible = eligible,
        started = started,
    )
    val resolvedLiveChips = liveChipsProvider?.invoke() ?: liveChips
    val visibleLive = remember(resolvedLiveChips, compact, onOpenTransfers) {
        groupLiveChips(resolvedLiveChips, compact = compact, onOpenTransfers = onOpenTransfers)
    }
    if ((!eligible || !started || visibleLive.isEmpty()) && presented == null) return
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (eligible && started) {
            visibleLive.forEach { chip ->
                key(chip.key) {
                    LiveStatusChip(chip = chip, compact = compact)
                }
            }
        }
        presented?.let { candidate ->
            NoticeReceiptChip(candidate = candidate, compact = compact)
        }
    }
}
