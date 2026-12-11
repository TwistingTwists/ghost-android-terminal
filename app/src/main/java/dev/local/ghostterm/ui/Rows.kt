package dev.local.ghostterm.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/**
 * Shared row primitives for the navigation surfaces (Distros and Connections).
 *
 * One vocabulary and one geometry for every list row: a status dot, a single-line name that
 * ellipsizes instead of pushing its neighbours, and a subtitle that names the state.
 */

/** The only status vocabulary the app shows on a row. */
internal enum class RowStatus { Ready, Running, Active, Installing, Failed, Stopped, Off, Exited, Reconnecting }

/** The word the row prints next to the dot. */
internal fun RowStatus.label(): String = when (this) {
    RowStatus.Ready -> "Ready"
    RowStatus.Running -> "Running"
    RowStatus.Active -> "Active"
    RowStatus.Installing -> "Installing"
    RowStatus.Failed -> "Failed"
    RowStatus.Stopped -> "Stopped"
    RowStatus.Off -> "Off"
    RowStatus.Exited -> "Exited"
    RowStatus.Reconnecting -> "Reconnecting"
}

/** True for the states that earn the mint dot; every other state is warm or a hollow ring. */
internal fun RowStatus.isHealthy(): Boolean =
    this == RowStatus.Ready || this == RowStatus.Running || this == RowStatus.Active

/** True for the states that earn the warm, filled dot: work under way, a link being restored, or a failure. */
internal fun RowStatus.isWarm(): Boolean =
    this == RowStatus.Installing || this == RowStatus.Failed || this == RowStatus.Reconnecting

private const val BYTES_PER_GB = 1_000_000_000.0

/**
 * "1.2 GB of 1.9 GB · 62%" while the total is known, or just "1.2 GB" when it is not: without a
 * denominator there is no percentage to print, so the amount is the whole label.
 *
 * Sizes are decimal gigabytes with one decimal. The percentage is truncated and clamped to 0..100,
 * so a transfer that overshoots its total never reads above 100% and never shows 100% early.
 */
internal fun progressLabel(bytes: Long, total: Long?): String {
    val amount = gigabyteLabel(bytes)
    if (total == null || total <= 0L) return amount
    val percent = (bytes.coerceAtLeast(0L) * 100 / total).toInt().coerceIn(0, 100)
    return "$amount of ${gigabyteLabel(total)} · $percent%"
}

private fun gigabyteLabel(bytes: Long): String =
    String.format(Locale.US, "%.1f GB", bytes.coerceAtLeast(0L) / BYTES_PER_GB)

/** The amber of "in progress" and "failed". The theme has no warm slot, so the row owns it. */
private val WarmDot = Color(0xffe0b062)

private val DotSize = 8.dp
private val SessionShape = RoundedCornerShape(14.dp)
private val DistroShape = RoundedCornerShape(16.dp)
private const val MIN_TARGET_DP = 48

/**
 * The status dot: mint when healthy, warm while a link is being restored, installing or after a
 * failure, and a hollow ring when the row is stopped, off or exited.
 * Decorative — the row always prints the same state as a word.
 */
@Composable
internal fun StatusDot(status: RowStatus, modifier: Modifier = Modifier) {
    val tint = when {
        status.isHealthy() -> MaterialTheme.colorScheme.primary
        status.isWarm() -> WarmDot
        else -> MaterialTheme.colorScheme.outline
    }
    if (status.isHealthy() || status.isWarm()) {
        Box(modifier.size(DotSize).background(tint, CircleShape))
    } else {
        Box(modifier.size(DotSize).border(1.5.dp, tint, CircleShape))
    }
}

/**
 * One connection: a 56 dp tappable row followed by a 6 dp gap, so a list of them needs no spacing
 * of its own. [detail] is the context after the state, for example "Alpine · This phone".
 *
 * [statusText] replaces the leading word for a state the row must spell out: pass `"Exited (0)"`
 * on a stopped shell so the line reads `Exited (0) · Ubuntu LTS` instead of naming the state
 * twice. Leave it null to print [RowStatus.label] as usual.
 */
@Composable
internal fun SessionRow(
    name: String,
    detail: String,
    status: RowStatus,
    selected: Boolean,
    onClick: () -> Unit,
    statusText: String? = null,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().padding(bottom = 6.dp).heightIn(min = 56.dp),
        shape = SessionShape,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Row(
            Modifier.padding(start = 10.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.size(28.dp).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f), RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center,
            ) {
                RowGlyphIcon(RowGlyph.Terminal, MaterialTheme.colorScheme.primary, 16.dp)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    StatusDot(status)
                    Text(
                        statusLine(status, statusText, detail),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (selected) {
                RowGlyphIcon(RowGlyph.Check, MaterialTheme.colorScheme.primary, 18.dp)
            } else {
                RowGlyphIcon(RowGlyph.Chevron, MaterialTheme.colorScheme.onSurfaceVariant, 18.dp)
            }
        }
    }
}

/**
 * One distro: 76 dp for a row with an action, 92 dp once a progress bar or a footer is shown.
 *
 * [detail] is the rest of the state line after the word: the failure message, or the stage while a
 * download runs. [actionLabel] and [onAction] are the single trailing action (Install, Open shell,
 * Retry); leave them null when the row has no action left to offer.
 *
 * Progress, and which argument wins:
 * - [indeterminate] wins over [progress]. Pass `indeterminate = true` when a download is running
 *   but its total is unknown: the row draws a moving bar with no fraction. A known [progress] is
 *   ignored in that case, rather than showing a bar that pretends to know the total.
 * - [progress] alone draws a determinate bar and, in the footer, the percentage computed from it.
 * - With neither set, no bar is drawn at all.
 *
 * [footerLabel] wins over that computed percentage: pass the result of [progressLabel] (for
 * example "1.2 GB of 1.9 GB · 62%") so the amount and the percentage appear once, in the footer
 * next to Cancel, instead of being split across the detail line and the footer.
 */
@Composable
internal fun DistroRow(
    name: String,
    status: RowStatus,
    detail: String,
    progress: Float? = null,
    indeterminate: Boolean = false,
    footerLabel: String? = null,
    onCancel: (() -> Unit)? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val fraction = progress?.coerceIn(0f, 1f)
    val bar = showsProgressBar(progress, indeterminate)
    val footer = progressFooter(progress, footerLabel)
    // No gap of its own: the distro list spaces its rows with the surrounding column.
    Surface(
        modifier = modifier.fillMaxWidth()
            .heightIn(min = if (bar || footer != null) 92.dp else 76.dp),
        shape = DistroShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    StatusDot(status)
                    Text(
                        statusLine(status, null, detail),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (bar) {
                    // Material's default track is secondaryContainer, which this partial colour
                    // scheme leaves at the baseline purple. Use the app's own slate and mint.
                    val track = MaterialTheme.colorScheme.surfaceVariant
                    val fill = MaterialTheme.colorScheme.primary
                    val barModifier = Modifier.fillMaxWidth().padding(top = 2.dp)
                    if (indeterminate) {
                        LinearProgressIndicator(modifier = barModifier, color = fill, trackColor = track)
                    } else {
                        LinearProgressIndicator(
                            progress = { fraction ?: 0f },
                            modifier = barModifier,
                            color = fill,
                            trackColor = track,
                        )
                    }
                }
                if (footer != null || onCancel != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (onCancel != null) {
                            TextButton(
                                onClick = onCancel,
                                modifier = Modifier.heightIn(min = MIN_TARGET_DP.dp),
                            ) { Text("Cancel") }
                        }
                        Spacer(Modifier.weight(1f))
                        if (footer != null) {
                            Text(
                                footer,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (actionLabel != null && onAction != null) {
                Button(onClick = onAction, modifier = Modifier.heightIn(min = MIN_TARGET_DP.dp)) {
                    Text(actionLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** "Installing · 1.2 GB of 1.9 GB", or the bare word when the row has nothing to add. */
/**
 * The status line inside a row: [statusText] when given, else [RowStatus.label], then " · detail".
 * A blank [detail] leaves the status word alone, with no trailing separator.
 */
internal fun statusLine(status: RowStatus, statusText: String?, detail: String): String {
    val word = statusText?.takeIf { it.isNotBlank() } ?: status.label()
    return if (detail.isBlank()) word else "$word · $detail"
}

/**
 * The stage string without a leading duplicate of the status word, so "Installing mise" does not
 * read "Installing · Installing mise". Only a whole leading word is dropped, case-insensitively:
 * a stage that merely begins with the same letters ("Installer ready") and a stage that says
 * something else entirely both come back untouched, and an empty stage stays empty.
 */
internal fun stageDetail(status: RowStatus, stage: String): String {
    if (stage.isEmpty()) return ""
    val word = status.label()
    if (!stage.startsWith(word, ignoreCase = true)) return stage
    val rest = stage.substring(word.length)
    if (rest.isNotEmpty() && !rest.first().isWhitespace()) return stage
    return rest.trimStart()
}

/** A bar is drawn for a known [progress], or for [indeterminate] when the total is unknown. */
internal fun showsProgressBar(progress: Float?, indeterminate: Boolean): Boolean =
    indeterminate || progress != null

/**
 * The footer text at the right of Cancel: [footerLabel] when the caller supplies one, otherwise
 * the percentage derived from [progress] (truncated, clamped to 0..100), otherwise nothing.
 */
internal fun progressFooter(progress: Float?, footerLabel: String?): String? {
    if (footerLabel != null) return footerLabel
    val fraction = progress?.coerceIn(0f, 1f) ?: return null
    return "${(fraction * 100).toInt()}%"
}

private enum class RowGlyph { Terminal, Chevron, Check }

@Composable
private fun RowGlyphIcon(glyph: RowGlyph, tint: Color, glyphSize: Dp) {
    Canvas(Modifier.size(glyphSize)) {
        val unit = this.size.width / 20f
        val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (glyph) {
            RowGlyph.Terminal -> drawPath(Path().apply {
                moveTo(unit * 3, unit * 6)
                lineTo(unit * 7, unit * 10)
                lineTo(unit * 3, unit * 14)
                moveTo(unit * 10, unit * 14)
                lineTo(unit * 16, unit * 14)
            }, tint, style = stroke)
            RowGlyph.Chevron -> drawPath(Path().apply {
                moveTo(unit * 7, unit * 5)
                lineTo(unit * 12, unit * 10)
                lineTo(unit * 7, unit * 15)
            }, tint, style = stroke)
            RowGlyph.Check -> drawPath(Path().apply {
                moveTo(unit * 4, unit * 10)
                lineTo(unit * 8, unit * 14)
                lineTo(unit * 16, unit * 6)
            }, tint, style = stroke)
        }
    }
}
