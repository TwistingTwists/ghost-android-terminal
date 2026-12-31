package dev.local.ghostterm.ui.terminal

import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.dictation.Dictation
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.ReviewTail
import dev.local.ghostterm.runtime.ModelInstallation
import dev.local.ghostterm.runtime.PermissionGrant
import dev.local.ghostterm.runtime.appPermissionSettings
import dev.local.ghostterm.runtime.dictation.DictationEngine
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.ui.dictation.DECODING_CUE_GRACE_MS
import dev.local.ghostterm.ui.dictation.DecodingCuePhase
import dev.local.ghostterm.ui.dictation.ModelProgress
import dev.local.ghostterm.ui.dictation.decodingCueOnGraceElapsed
import dev.local.ghostterm.ui.dictation.decodingCueOnTail
import dev.local.ghostterm.ui.dictation.DictationTap
import dev.local.ghostterm.ui.dictation.dictationStartAllowed
import dev.local.ghostterm.ui.dictation.dictationTap
import dev.local.ghostterm.ui.theme.Champagne
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass
import dev.local.ghostterm.ui.theme.glassMovesRim
import dev.local.ghostterm.ui.theme.rememberAnimationsEnabled
import java.text.BreakIterator
import kotlin.math.cos
import kotlinx.coroutines.delay

private const val LIVE_TRANSCRIPT_LIMIT = 140
private const val DOT_TICK_MS = 160L

internal const val DICTATION_MORPH_MS = 240
internal const val DICTATION_OVERFLOW_MS = 160
internal const val DICTATION_CIRCLE_DP = 50f
internal const val DICTATION_SHEET_RADIUS_DP = 22f
private const val PREVIEW_FADE_FRACTION = 0.09f
private const val MAX_PREVIEW_CLUSTER_CODE_UNITS = 256

private val PillStartPadding = 18.dp
private val PillEndPadding = 22.dp
private val PillVerticalPadding = 15.dp
private val WaveWidth = 22.dp
private val WaveGap = 12.dp
private val WaveHeights = floatArrayOf(5f, 13f, 20f, 10f, 16f, 6f)

/** Match Compose's independent pixel rounding for the padding, six bars and gap at full extension. */
internal fun Density.transcriptViewportPx(capsuleWidthPx: Int): Float =
    (capsuleWidthPx - PillStartPadding.roundToPx() - PillEndPadding.roundToPx() -
        WaveWidth.roundToPx() - WaveGap.roundToPx()).coerceAtLeast(0).toFloat()

/** Width and corner radius of the recording capsule at one morph fraction. */
internal data class DictationMorphGeometry(val widthDp: Float, val cornerRadiusDp: Float)

/** The circle diameter the dock opens from: 50 dp at normal text scale, growing with font metrics. */
internal fun dictationCircleDiameterDp(fontScale: Float): Float {
    val scale = if (fontScale.isFinite()) fontScale.coerceAtLeast(1f) else 1f
    val diameter = DICTATION_CIRCLE_DP * scale
    return if (diameter.isFinite()) diameter else DICTATION_CIRCLE_DP
}

/** Eases a linear 0..1 progress with a cubic ease-out, matching the reference capsule motion. */
internal fun dictationMorphEase(progress: Float): Float {
    val t = finiteUnitProgress(progress)
    val inverse = 1f - t
    return 1f - inverse * inverse * inverse
}

private fun finiteUnitProgress(value: Float): Float = when {
    value.isNaN() || value <= 0f -> 0f
    value >= 1f -> 1f
    else -> value
}

private fun finiteNonNegative(value: Float): Float =
    if (value.isFinite()) value.coerceAtLeast(0f) else 0f

/**
 * Interpolates the dock from a centered circle of [circleDiameterDp] (clamped to [maxWidthDp])
 * to the full [maxWidthDp] capsule whose ends have radius half the resolved [heightDp]. A
 * non-finite or smaller-than-start height falls back to the start diameter so the final shape
 * stays a true capsule at every text scale.
 */
internal fun dictationMorphGeometry(
    progress: Float,
    maxWidthDp: Float,
    circleDiameterDp: Float,
    heightDp: Float = circleDiameterDp,
): DictationMorphGeometry {
    val width = finiteNonNegative(maxWidthDp)
    val start = finiteNonNegative(circleDiameterDp).coerceAtMost(width)
    val height = finiteNonNegative(heightDp).coerceAtLeast(start)
    val endRadius = (height / 2f).coerceAtMost(width / 2f)
    val p = finiteUnitProgress(progress)
    return DictationMorphGeometry(
        widthDp = start + (width - start) * p,
        cornerRadiusDp = start / 2f + (endRadius - start / 2f) * p,
    )
}

/**
 * The last [limit] grapheme clusters of [transcript], scanned backwards once from the end so the
 * work is bounded and never rescans a growing prefix. Pure-ASCII tails run directly in O([limit])
 * without copying the full transcript or allocating a [BreakIterator]; Unicode tails normalize a
 * bounded suffix window and only expand if no guaranteed grapheme break precedes the window. Any
 * whitespace run becomes a single space (the preview stays single-line and trimmed), a truncated
 * leading partial word is dropped without splitting a cluster, and clusters longer than
 * [MAX_PREVIEW_CLUSTER_CODE_UNITS] are omitted so one pathological cluster cannot blow up the
 * single-line preview.
 */
internal fun dictationPreviewSnippet(transcript: String, limit: Int = LIVE_TRANSCRIPT_LIMIT): String {
    if (limit <= 0 || transcript.isEmpty()) return ""
    tryAsciiBackwardsPreview(transcript, limit)?.let { return it }
    val windowChars = (limit.toLong().coerceAtMost(4096L) * 12L + 512L)
        .coerceAtMost(transcript.length.toLong())
        .toInt()
    if (windowChars < transcript.length) {
        val tail = normalizeTail(transcript, windowChars)
        snippetFromNormalized(tail.text, limit, tail.reachedStart)?.let { return it }
    }
    val full = singleLinePreviewText(transcript)
    return snippetFromNormalized(full, limit, reachedStart = true) ?: ""
}

private fun tryAsciiBackwardsPreview(transcript: String, limit: Int): String? {
    var i = transcript.length - 1
    while (i >= 0) {
        val c = transcript[i]
        if (c.code >= 0x80) return null
        if (!c.isWhitespace()) break
        i--
    }
    if (i < 0) return ""

    val capacity = minOf(limit, i + 1)
    val reversed = CharArray(capacity)
    var count = 0
    var pendingSpace = false

    while (i >= 0 && count < limit) {
        val c = transcript[i]
        if (c.code >= 0x80) return null
        if (c.isWhitespace()) {
            pendingSpace = true
            i--
        } else {
            if (pendingSpace) {
                reversed[count++] = ' '
                pendingSpace = false
                if (count == limit) break
            }
            reversed[count++] = c
            i--
        }
    }

    val truncated = when {
        count < limit || i < 0 -> false
        else -> {
            val prev = transcript[i]
            if (prev.code >= 0x80) return null
            if (!prev.isWhitespace()) {
                true
            } else {
                var j = i - 1
                while (j >= 0 && transcript[j].isWhitespace()) j--
                j >= 0
            }
        }
    }

    if (!truncated) {
        val out = CharArray(count)
        for (k in 0 until count) out[k] = reversed[count - 1 - k]
        return String(out)
    }
    var firstSpaceForward = -1
    for (k in count - 1 downTo 0) {
        if (reversed[k] == ' ') {
            firstSpaceForward = count - 1 - k
            break
        }
    }
    val startForward = if (firstSpaceForward < 0) 0 else firstSpaceForward + 1
    val outLen = count - startForward
    val out = CharArray(outLen)
    for (k in 0 until outLen) out[k] = reversed[count - 1 - startForward - k]
    return String(out)
}

private class NormalizedTail(val text: String, val reachedStart: Boolean)

private fun normalizeTail(transcript: String, maxChars: Int): NormalizedTail {
    var i = transcript.length - 1
    while (i >= 0 && transcript[i].isWhitespace()) i--
    if (i < 0) return NormalizedTail("", reachedStart = true)

    val capacity = minOf(maxChars, i + 1)
    val reversed = CharArray(capacity)
    var count = 0
    var pendingSpace = false

    while (i >= 0 && count < capacity) {
        val c = transcript[i]
        if (c.isWhitespace()) {
            pendingSpace = true
            i--
        } else {
            if (pendingSpace) {
                reversed[count++] = ' '
                pendingSpace = false
                if (count == capacity) break
            }
            reversed[count++] = c
            i--
        }
    }

    val reachedStart = if (i < 0) {
        true
    } else {
        var j = i
        while (j >= 0 && transcript[j].isWhitespace()) j--
        j < 0
    }

    val out = CharArray(count)
    for (k in 0 until count) out[k] = reversed[count - 1 - k]
    return NormalizedTail(String(out), reachedStart)
}

private fun snippetFromNormalized(
    normalized: String,
    limit: Int,
    reachedStart: Boolean,
): String? {
    if (normalized.isEmpty()) return ""
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(normalized)
    var cursor = iterator.last()
    var earliestStart = cursor
    var count = 0
    var truncated = false
    while (count < limit && cursor != BreakIterator.DONE) {
        val start = iterator.previous()
        if (start == BreakIterator.DONE) break
        if (cursor - start > MAX_PREVIEW_CLUSTER_CODE_UNITS) {
            truncated = true
            break
        }
        earliestStart = start
        count++
        cursor = start
    }
    if (!reachedStart && !truncated) {
        if (count < limit || !hasSafeGraphemeBarrier(normalized, earliestStart)) return null
    }
    if (count == 0) return ""
    if (!truncated && reachedStart && cursor == 0) return normalized
    return dropLeadingPreviewWord(normalized.substring(earliestStart))
}

private fun hasSafeGraphemeBarrier(text: String, beforeIndex: Int): Boolean {
    for (i in beforeIndex downTo 1) {
        val curr = text[i]
        if (curr.code >= 0x80) continue
        val prev = text[i - 1]
        if (prev.code < 0x0600) return true
        if (curr == ' ') {
            if (!Character.isSurrogate(prev)) {
                if (!isPrependCodePoint(prev.code)) return true
            } else if (prev.isLowSurrogate() && i >= 2 && text[i - 2].isHighSurrogate()) {
                val cp = Character.toCodePoint(text[i - 2], prev)
                if (!isPrependCodePoint(cp)) return true
            }
        }
    }
    return false
}

private fun isPrependCodePoint(cp: Int): Boolean =
    cp in 0x0600..0x0605 ||
        cp == 0x06DD ||
        cp == 0x070F ||
        cp in 0x0890..0x0891 ||
        cp == 0x08E2 ||
        cp == 0x0D4E ||
        cp == 0x110BD ||
        cp == 0x110CD ||
        cp in 0x111C2..0x111C3 ||
        cp == 0x1193F ||
        cp == 0x11941 ||
        cp == 0x11A3A ||
        cp in 0x11A84..0x11A89 ||
        cp == 0x11D46 ||
        cp == 0x11F02

private fun singleLinePreviewText(transcript: String): String {
    val builder = StringBuilder(transcript.length)
    var pendingSpace = false
    for (character in transcript) {
        if (character.isWhitespace()) {
            if (builder.isNotEmpty()) pendingSpace = true
        } else {
            if (pendingSpace) {
                builder.append(' ')
                pendingSpace = false
            }
            builder.append(character)
        }
    }
    return builder.toString()
}

private fun dropLeadingPreviewWord(bounded: String): String {
    val separator = bounded.indexOfFirst { it.isWhitespace() }
    if (separator < 0) return bounded
    return bounded.substring(separator + 1).trimStart()
}

/**
 * Resolves the preview paragraph direction from the first strong character of the transcript,
 * falling back to the app layout direction when the text has none (digits, punctuation, emoji).
 */
internal fun dictationTextIsRtl(text: String, fallbackRtl: Boolean): Boolean {
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        when (Character.getDirectionality(codePoint).toInt()) {
            Character.DIRECTIONALITY_LEFT_TO_RIGHT.toInt() -> return false
            Character.DIRECTIONALITY_RIGHT_TO_LEFT.toInt(),
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC.toInt(),
            -> return true
        }
        index += Character.charCount(codePoint)
    }
    return fallbackRtl
}

/** Horizontal overflow of the single preview line beyond the space left for it. Non-finite widths yield no overflow. */
internal fun dictationPreviewOverflowPx(textWidthPx: Float, availableWidthPx: Float): Float {
    if (!textWidthPx.isFinite() || !availableWidthPx.isFinite()) return 0f
    val text = textWidthPx.coerceAtLeast(0f)
    val available = availableWidthPx.coerceAtLeast(0f)
    return (text - available).coerceAtLeast(0f)
}

/** Signed translation that keeps the newest words on the trailing edge; RTL mirrors it. */
internal fun dictationPreviewOffsetPx(overflowPx: Float, rtl: Boolean): Float {
    val overflow = finiteNonNegative(overflowPx)
    if (overflow == 0f) return 0f
    return if (rtl) overflow else -overflow
}

internal fun dictationPreviewTargetOffsetPx(textWidthPx: Float, availableWidthPx: Float, rtl: Boolean): Float =
    dictationPreviewOffsetPx(dictationPreviewOverflowPx(textWidthPx, availableWidthPx), rtl)

/** True when [openKey] advanced past [seenOpenKey], so a new recording resets the slide offset. */
internal fun dictationSlideResets(openKey: Int, seenOpenKey: Int): Boolean = openKey != seenOpenKey

/** How the transcript preview should move toward a new overflow target. */
internal enum class DictationSlideMode { Animate, Snap, Hold }

/**
 * Active docks animate on a new target, snap under reduced motion, and hold the current
 * offset on exit or in a frozen slot so the leaving card stops moving.
 */
internal fun dictationSlideMode(active: Boolean, motionEnabled: Boolean): DictationSlideMode = when {
    !active -> DictationSlideMode.Hold
    !motionEnabled -> DictationSlideMode.Snap
    else -> DictationSlideMode.Animate
}

/**
 * Explicit lifecycle for the model setup modal and archive picker.
 *
 * ```text
 * Closed --[Open(id)]--> Offered(id) --[StartImport]--> PickingArchive(id)
 *   ^                        |                                |
 *   |                        +--[Dismiss / Installed(id) /    +--[ArchiveResult(activeId)]:
 *   |                            ActiveEngineChanged(!=id)]---+    if id == activeId -> Offered(id)
 *   +---------------------------------------------------------+    else -> Closed
 * ```
 */
internal sealed interface SetupPromptState {
    data object Closed : SetupPromptState
    data class Offered(val engineId: String) : SetupPromptState
    data class PickingArchive(val engineId: String) : SetupPromptState
}

internal sealed interface SetupPromptEvent {
    data class Open(val engineId: String) : SetupPromptEvent
    data object StartImport : SetupPromptEvent
    data class ArchiveResult(val activeEngineId: String) : SetupPromptEvent
    data object Dismiss : SetupPromptEvent
    data class Installed(val engineId: String) : SetupPromptEvent
    data class ActiveEngineChanged(val activeEngineId: String) : SetupPromptEvent
}

internal fun reduceSetupPrompt(
    state: SetupPromptState,
    event: SetupPromptEvent,
): SetupPromptState = when (event) {
    is SetupPromptEvent.Open -> when (state) {
        SetupPromptState.Closed, is SetupPromptState.Offered -> SetupPromptState.Offered(event.engineId)
        is SetupPromptState.PickingArchive -> state
    }
    SetupPromptEvent.StartImport -> when (state) {
        is SetupPromptState.Offered -> SetupPromptState.PickingArchive(state.engineId)
        SetupPromptState.Closed, is SetupPromptState.PickingArchive -> state
    }
    is SetupPromptEvent.ArchiveResult -> when (state) {
        is SetupPromptState.PickingArchive ->
            if (state.engineId == event.activeEngineId) SetupPromptState.Offered(state.engineId)
            else SetupPromptState.Closed
        SetupPromptState.Closed, is SetupPromptState.Offered -> state
    }
    SetupPromptEvent.Dismiss -> when (state) {
        is SetupPromptState.Offered -> SetupPromptState.Closed
        SetupPromptState.Closed, is SetupPromptState.PickingArchive -> state
    }
    is SetupPromptEvent.Installed -> when (state) {
        is SetupPromptState.Offered ->
            if (state.engineId == event.engineId) SetupPromptState.Closed else state
        SetupPromptState.Closed, is SetupPromptState.PickingArchive -> state
    }
    is SetupPromptEvent.ActiveEngineChanged -> when (state) {
        is SetupPromptState.Offered ->
            if (state.engineId != event.activeEngineId) SetupPromptState.Closed else state
        SetupPromptState.Closed, is SetupPromptState.PickingArchive -> state
    }
}

internal fun encodeSetupPrompt(state: SetupPromptState): List<String> = when (state) {
    SetupPromptState.Closed -> emptyList()
    is SetupPromptState.Offered -> listOf("o", state.engineId)
    is SetupPromptState.PickingArchive -> listOf("p", state.engineId)
}

internal fun decodeSetupPrompt(saved: List<String>): SetupPromptState = when {
    saved.size == 2 && saved[0] == "o" && saved[1].isNotEmpty() -> SetupPromptState.Offered(saved[1])
    saved.size == 2 && saved[0] == "p" && saved[1].isNotEmpty() -> SetupPromptState.PickingArchive(saved[1])
    else -> SetupPromptState.Closed
}

private val SetupPromptSaver = listSaver<SetupPromptState, String>(
    save = { encodeSetupPrompt(it) },
    restore = ::decodeSetupPrompt,
)

/**
 * Explicit visibility and frozen-exit lifecycle for the dictation dock card.
 *
 * ```text
 * Hidden --[visible state]--> Active(state) --[invisible state]--> Exiting(frozen) --[exit complete]--> Hidden
 *                                 ^   |                                |
 *                                 +---+ [visible update]               +--[visible state]--> Active(state)
 * ```
 */
internal sealed interface DockSlot {
    data object Hidden : DockSlot
    data class Active(val state: DictationState) : DockSlot
    data class Exiting(val frozen: DictationState) : DockSlot
}

internal fun advanceDockSlot(current: DockSlot, next: DictationState): DockSlot = when {
    isDictationDockVisible(next) -> DockSlot.Active(next)
    current is DockSlot.Active -> DockSlot.Exiting(current.state)
    current is DockSlot.Exiting -> current
    else -> DockSlot.Hidden
}

internal fun finishDockExit(current: DockSlot): DockSlot = when (current) {
    is DockSlot.Exiting -> DockSlot.Hidden
    DockSlot.Hidden, is DockSlot.Active -> current
}

/** The dock is the listening capsule from the tap that starts a take until capture stops. */
internal fun isDictationListening(state: DictationState): Boolean =
    state == DictationState.Starting || state is DictationState.Recording

/** The capsule is a circle until it has words to show, then it is wide. */
internal fun isDictationCapsuleExpanded(state: DictationState): Boolean =
    state is DictationState.Recording && state.transcript.isNotBlank()

/**
 * True only on the update that gives the capsule its first words: the next slot shows a wide
 * capsule and the previous one did not. Later transcript updates, the listening circle and
 * review sheets never open it again.
 */
internal fun dictationDockOpensCapsule(previous: DockSlot, next: DockSlot): Boolean {
    val active = next as? DockSlot.Active ?: return false
    if (!isDictationCapsuleExpanded(active.state)) return false
    val before = previous as? DockSlot.Active ?: return true
    return !isDictationCapsuleExpanded(before.state)
}

/** How the capsule width should move for one combination of dock inputs. */
internal enum class DictationMorphStep { Hold, SnapOpen, SnapClosed, AnimateOpen }

/**
 * Only the first words animate the capsule open. A sheet is always full width, a leaving card
 * holds its shape, a capsule without words snaps back to the circle, and reduced motion snaps.
 */
internal fun dictationMorphStep(
    listening: Boolean,
    expanded: Boolean,
    active: Boolean,
    motionEnabled: Boolean,
): DictationMorphStep = when {
    !listening -> DictationMorphStep.SnapOpen
    !active -> DictationMorphStep.Hold
    !expanded -> DictationMorphStep.SnapClosed
    !motionEnabled -> DictationMorphStep.SnapOpen
    else -> DictationMorphStep.AnimateOpen
}

/**
 * Start padding that centres the waveform in the listening circle and reaches the capsule's
 * resting padding once it is fully open.
 */
internal fun dictationPillStartPaddingDp(progress: Float, circleDiameterDp: Float): Float {
    val centred = ((finiteNonNegative(circleDiameterDp) - WaveWidth.value) / 2f).coerceAtLeast(0f)
    return centred + (PillStartPadding.value - centred) * finiteUnitProgress(progress)
}

internal fun dictationDockRole(state: DictationState): GlassRole = when {
    isDictationListening(state) -> GlassRole.RecordingCapsule
    isDictationDockError(state) -> GlassRole.Error
    else -> GlassRole.Panel
}

private fun isDictationDockError(state: DictationState): Boolean = when (state) {
    is DictationState.Review -> state.error != null
    is DictationState.Failure -> true
    is DictationState.Saving -> state.failed
    else -> false
}

internal sealed interface InsertButtonUi {
    val enabled: Boolean

    data class Retry(override val enabled: Boolean) : InsertButtonUi
    data class Insert(override val enabled: Boolean) : InsertButtonUi
}

internal fun insertButtonUi(
    state: DictationState.Review,
    interactive: Boolean = true,
): InsertButtonUi = when {
    state.error != null -> InsertButtonUi.Retry(interactive && state.text.isNotBlank())
    // An armed take has left the sheet; a leaving sheet must not offer the insert a second time.
    state.tail == ReviewTail.ArmedInsert -> InsertButtonUi.Insert(enabled = false)
    else -> InsertButtonUi.Insert(interactive && (state.text.isNotBlank() || state.tail == ReviewTail.Decoding))
}

internal data class DictationAction(
    val trigger: () -> Unit,
    val covered: Boolean,
    val fallbackEngineLabel: String,
    val fallbackEngineOptional: Boolean,
    val phononInstalled: Boolean,
    val onUsePhonon: () -> Unit,
)

internal data class DockEngineDisplay(
    val label: String,
    val canFallBackToPhonon: Boolean,
)

internal fun resolveDockEngine(
    state: DictationState,
    fallbackLabel: String,
    fallbackOptional: Boolean,
    phononInstalled: Boolean,
): DockEngineDisplay {
    val tag = state.engine
    val label = tag.label.ifBlank { fallbackLabel }
    val optional = if (tag.label.isNotBlank()) tag.optional else fallbackOptional
    return DockEngineDisplay(label, optional && phononInstalled)
}

internal fun isDictationModalOpen(
    state: DictationState,
    installation: ModelInstallation,
    setupPrompt: SetupPromptState,
    activeEngineId: String,
): Boolean = when {
    setupPrompt is SetupPromptState.PickingArchive -> true
    state == DictationState.PermissionDenied -> true
    state == DictationState.Idle || state is DictationState.Inserted ->
        setupPrompt is SetupPromptState.Offered &&
            setupPrompt.engineId == activeEngineId &&
            installation != ModelInstallation.Installed
    else -> false
}

/**
 * The dock shows a take that still needs the user: the listening capsule, a review sheet, and
 * failures. An armed insert and a finished one leave the terminal clear and report on the mic key.
 */
internal fun isDictationDockVisible(state: DictationState): Boolean = when (state) {
    DictationState.Starting,
    is DictationState.Recording,
    is DictationState.Failure,
    -> true
    is DictationState.Review -> state.tail != ReviewTail.ArmedInsert
    is DictationState.Saving -> state.failed
    DictationState.Idle,
    DictationState.PermissionDenied,
    is DictationState.Inserted,
    -> false
}

/**
 * The mic key's tap and the setup dialogs. [state] is only read inside the dialogs and a derived
 * boolean, so the caller is redrawn when a dialog opens or closes and not on every transcript.
 */
@Composable
internal fun terminalDictationAction(
    dictation: Dictation,
    engines: DictationEngines,
    state: State<DictationState>,
): DictationAction {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), dictation::start)
    val active by engines.active.collectAsStateWithLifecycle()
    val installation by active.model.installation.collectAsStateWithLifecycle()
    val phononInstallation by engines.phonon.model.installation.collectAsStateWithLifecycle()
    var setupPrompt by rememberSaveable(stateSaver = SetupPromptSaver) {
        mutableStateOf<SetupPromptState>(SetupPromptState.Closed)
    }
    LaunchedEffect(active.info.id, installation) {
        setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.ActiveEngineChanged(active.info.id))
        if (installation == ModelInstallation.Installed) {
            setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Installed(active.info.id))
        }
    }
    val pickArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { archive ->
        val target = (setupPrompt as? SetupPromptState.PickingArchive)?.engineId
        setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.ArchiveResult(active.info.id))
        if (archive != null && target != null) {
            engines.install(target, archive)
        }
    }

    DictationDialogs(state, dictation) {
        ModelSetupDialog(
            engine = active,
            installation = installation,
            offerSetup = (setupPrompt as? SetupPromptState.Offered)?.engineId == active.info.id,
            onDownload = { engines.install(active.info.id) },
            onImport = {
                setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.StartImport)
                try {
                    pickArchive.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.ArchiveResult(active.info.id))
                }
            },
            onDismiss = {
                setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Dismiss)
                engines.dismissFailure(active.info.id)
            },
            onCancel = {
                setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Dismiss)
                engines.cancelInstall(active.info.id)
            },
            onUseDefault = {
                setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Dismiss)
                engines.useDefault()
            },
        )
    }
    val covered by remember(state) {
        derivedStateOf { isDictationModalOpen(state.value, installation, setupPrompt, active.info.id) }
    }
    val lastInsertTap = remember { arrayOfNulls<Long>(1) }

    return DictationAction(
        trigger = {
            // Read at the tap, so a tap never acts on the state of an earlier frame.
            val current = dictation.state.value
            val now = SystemClock.uptimeMillis()
            val tap = dictationTap(
                state = current,
                startAllowed = dictationStartAllowed(now, lastInsertTap[0]),
                installed = installation == ModelInstallation.Installed,
            )
            when (tap) {
                DictationTap.Insert -> {
                    lastInsertTap[0] = now
                    dictation.confirm()
                }
                DictationTap.Ignore -> Unit
                DictationTap.OfferSetup ->
                    setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Open(active.info.id))
                DictationTap.Start ->
                    if (PermissionGrant.Microphone.granted(context)) {
                        dictation.start(granted = true)
                    } else {
                        PermissionGrant.Microphone.launch({ permission.launch(it.single()) }, context::startActivity)
                    }
            }
        },
        covered = covered,
        fallbackEngineLabel = active.info.shortLabel,
        fallbackEngineOptional = active.info.optional,
        phononInstalled = phononInstallation is ModelInstallation.Installed,
        onUsePhonon = {
            dictation.cancel()
            engines.useDefault()
        },
    )
}

/** The dialogs that a tap on the mic key can open, in their own scope so only they follow [state]. */
@Composable
private fun DictationDialogs(
    state: State<DictationState>,
    dictation: Dictation,
    modelSetup: @Composable () -> Unit,
) {
    val context = LocalContext.current
    when (state.value) {
        DictationState.Idle, is DictationState.Inserted -> modelSetup()
        DictationState.PermissionDenied -> AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Microphone access") },
            text = { Text("Allow microphone access for Ghost Terminal in Android settings to dictate.") },
            confirmButton = {
                TextButton(onClick = {
                    dictation.cancel()
                    context.startActivity(appPermissionSettings(context))
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = dictation::cancel) { Text("Cancel") } },
        )
        else -> Unit
    }
}

@Composable
internal fun DictationDock(
    dictation: Dictation,
    dictationState: State<DictationState>,
    action: DictationAction,
    backEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val state = dictationState.value
    DictationSideEffects(state)
    var slot by remember { mutableStateOf<DockSlot>(DockSlot.Hidden) }
    var openTicks by remember { mutableIntStateOf(0) }
    val resolved = advanceDockSlot(slot, state)
    val opensCapsule = dictationDockOpensCapsule(slot, resolved)
    // Present the new trigger on the same composition that opens the card; the SideEffect only
    // commits it afterwards, so the card never sees the trigger change a frame later and restart.
    val pendingOpenTicks = openTicks + if (opensCapsule) 1 else 0
    SideEffect {
        if (slot != resolved) {
            if (opensCapsule) openTicks += 1
            slot = resolved
        }
    }
    val visible = resolved is DockSlot.Active
    val dismissible = state is DictationState.Review ||
        state is DictationState.Failure ||
        (state is DictationState.Saving && state.failed)
    BackHandler(enabled = backEnabled && dismissible) { dictation.cancel() }

    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(90)) + slideInVertically(tween(110)) { it / 4 },
        exit = fadeOut(tween(90)) + slideOutVertically(tween(90)) { it / 4 },
    ) {
        DisposableEffect(Unit) {
            onDispose { slot = finishDockExit(slot) }
        }
        val shown = when (resolved) {
            is DockSlot.Active -> resolved.state
            is DockSlot.Exiting -> resolved.frozen
            DockSlot.Hidden -> return@AnimatedVisibility
        }
        DictationDockCard(
            dictation = dictation,
            state = shown,
            action = action,
            interactive = visible,
            active = visible,
            openKey = pendingOpenTicks,
        )
    }
}

/**
 * What a take does outside the card, hosted once beside the dock so it runs exactly once however
 * many mic keys the bar draws: the screen stays on while recording, and a finished insert is
 * confirmed by touch and announced, because no card reports it any more.
 */
@Composable
private fun DictationSideEffects(state: DictationState) {
    if (state is DictationState.Recording) Spacer(Modifier.keepScreenOn())
    val insertedId = (state as? DictationState.Inserted)?.recordingId ?: return
    val view = LocalView.current
    LaunchedEffect(insertedId) { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
    // One dp, not zero: Compose drops nodes with empty bounds from the accessibility tree.
    Box(
        Modifier.size(1.dp).semantics {
            liveRegion = LiveRegionMode.Polite
            contentDescription = "Transcript inserted"
        },
    )
}

@Composable
private fun DictationDockCard(
    dictation: Dictation,
    state: DictationState,
    action: DictationAction,
    interactive: Boolean,
    active: Boolean,
    openKey: Int,
) {
    val engine = resolveDockEngine(
        state = state,
        fallbackLabel = action.fallbackEngineLabel,
        fallbackOptional = action.fallbackEngineOptional,
        phononInstalled = action.phononInstalled,
    )
    val listening = isDictationListening(state)
    val expanded = isDictationCapsuleExpanded(state)
    val role = dictationDockRole(state)
    val motionEnabled = rememberAnimationsEnabled()
    val density = LocalDensity.current
    val fontScale = density.fontScale
    val circleDiameterDp = remember(fontScale) { dictationCircleDiameterDp(fontScale) }
    val morph = remember { Animatable(if (listening && !expanded) 0f else 1f) }
    // The step is a function of the inputs alone, so a motion toggle or a transcript update that
    // leaves the capsule open settles on the value it already has and never replays the opening.
    val morphStep = dictationMorphStep(listening, expanded, active, motionEnabled)
    LaunchedEffect(morphStep) {
        when (morphStep) {
            DictationMorphStep.Hold -> morph.stop()
            DictationMorphStep.SnapOpen -> morph.snapTo(1f)
            DictationMorphStep.SnapClosed -> morph.snapTo(0f)
            DictationMorphStep.AnimateOpen -> morph.animateTo(1f, tween(DICTATION_MORPH_MS, easing = LinearEasing))
        }
    }
    val borderColor by animateColorAsState(
        targetValue = dockBorderColor(state) ?: Color.Transparent,
        animationSpec = tween(140),
        label = "dictation-dock-border-color",
    )
    val borderWidth by animateDpAsState(
        targetValue = dockBorderWidth(state),
        animationSpec = tween(140),
        label = "dictation-dock-border-width",
    )
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 520.dp)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        val maxWidthDp = maxWidth.value
        val minHeightDp = if (listening) minOf(circleDiameterDp, maxWidthDp) else 0f
        val measuredHeight = remember(listening) { mutableIntStateOf(0) }
        val measuredHeightDp = with(density) { measuredHeight.intValue.toDp().value }
        val dockHeightDp = if (listening && measuredHeight.intValue > 0 && measuredHeightDp.isFinite()) {
            maxOf(minHeightDp, measuredHeightDp)
        } else {
            minHeightDp
        }
        val eased = dictationMorphEase(morph.value)
        val geometry = if (listening) {
            dictationMorphGeometry(
                progress = eased,
                maxWidthDp = maxWidthDp,
                circleDiameterDp = circleDiameterDp,
                heightDp = dockHeightDp,
            )
        } else {
            DictationMorphGeometry(maxWidthDp, DICTATION_SHEET_RADIUS_DP)
        }
        val shape = RoundedCornerShape(geometry.cornerRadiusDp.dp)
        val borderModifier = if (borderWidth > 0.dp) Modifier.border(borderWidth, borderColor, shape) else Modifier
        val morphing = listening && morph.value < 1f
        val reviewable = interactive && state is DictationState.Recording
        val previewWidthPx = density.transcriptViewportPx(constraints.maxWidth)
        Box(
            modifier = Modifier
                .width(geometry.widthDp.dp)
                .heightIn(min = minHeightDp.dp)
                .then(if (morphing) Modifier else Modifier.animateContentSize(tween(110)))
                .glass(role = role, shape = shape, enabled = active || !glassMovesRim(role))
                .clip(shape)
                .then(borderModifier)
                .consumeDockPointerEvents()
                .then(
                    // After the consumer, so the tap reaches this node first. The mic key inserts;
                    // the capsule is the way to stop and read the take before it reaches the shell.
                    if (reviewable) {
                        Modifier.clickable(
                            onClickLabel = "Review before inserting",
                            role = Role.Button,
                            onClick = dictation::stop,
                        )
                    } else {
                        Modifier
                    },
                )
                .then(
                    if (listening) Modifier.onSizeChanged { measuredHeight.intValue = it.height }
                    else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            when (state) {
                DictationState.Starting, is DictationState.Recording -> RecordingPill(
                    transcript = (state as? DictationState.Recording)?.transcript.orEmpty(),
                    active = active,
                    openKey = openKey,
                    fullWidth = maxWidthDp.dp,
                    startPadding = dictationPillStartPaddingDp(eased, minHeightDp).dp,
                    availableWidthPx = previewWidthPx,
                    motionEnabled = motionEnabled,
                )
                is DictationState.Review -> ReviewDockContent(dictation, state, engine.label, interactive)
                is DictationState.Failure -> FailureDockContent(
                    dictation = dictation,
                    state = state,
                    engineLabel = engine.label,
                    onUsePhonon = action.onUsePhonon.takeIf { engine.canFallBackToPhonon },
                    interactive = interactive,
                )
                is DictationState.Saving -> if (state.failed) SaveRetryDockContent(dictation, interactive)
                else -> Unit
            }
        }
    }
}

@Composable
private fun dockBorderColor(state: DictationState): Color? =
    if (isDictationDockError(state)) MaterialTheme.colorScheme.error else null

private fun dockBorderWidth(state: DictationState): Dp =
    if (isDictationDockError(state)) 1.5.dp else 0.dp

/** A press that has travelled this far from where it landed is a drag, not a tap. */
internal fun dockPressIsDrag(travelPx: Float, touchSlopPx: Float): Boolean =
    !travelPx.isFinite() || travelPx > touchSlopPx

/**
 * Keeps touches on the dock away from the terminal behind it. Presses, releases and drags are
 * consumed; the small moves of a finger that is only tapping are left alone, because a consumed
 * move cancels the tap of every button inside the dock and of the capsule itself.
 */
private fun Modifier.consumeDockPointerEvents(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        val landed = HashMap<PointerId, Offset>()
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            event.changes.forEach { change ->
                when {
                    change.changedToDownIgnoreConsumed() -> {
                        landed[change.id] = change.position
                        change.consume()
                    }
                    change.changedToUpIgnoreConsumed() -> {
                        landed.remove(change.id)
                        change.consume()
                    }
                    else -> {
                        val origin = landed[change.id]
                        val travel = if (origin == null) Float.POSITIVE_INFINITY else (change.position - origin).getDistance()
                        if (dockPressIsDrag(travel, viewConfiguration.touchSlop)) change.consume()
                    }
                }
            }
        }
    }
}

private data class DictationPreviewLayout(val textWidthPx: Float, val rtl: Boolean)

/** Decorative recording indicator. The microphone action already announces the recording state. */
@Composable
private fun RecordingWave(animate: Boolean) {
    val cycle = if (animate) {
        rememberInfiniteTransition(label = "recording-wave").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing)),
            label = "recording-wave-phase",
        )
    } else null
    Canvas(Modifier.size(WaveWidth, 20.dp)) {
        val unit = size.width / 22f
        val phase = cycle?.value
        WaveHeights.forEachIndexed { index, height ->
            val amplitude = if (phase == null) 1f else 0.66f + 0.34f * cos((phase + index * 0.15f) * 6.2831855f)
            val x = (index * 4f + 1f) * unit
            val half = (height * amplitude / 2f - 1f).coerceAtLeast(0f) * unit
            drawLine(Champagne, Offset(x, center.y - half), Offset(x, center.y + half), 2f * unit, StrokeCap.Round)
        }
    }
}

@Composable
private fun RecordingPill(
    transcript: String,
    active: Boolean,
    openKey: Int,
    fullWidth: Dp,
    startPadding: Dp,
    availableWidthPx: Float,
    motionEnabled: Boolean,
) {
    val snippet = remember(transcript) { dictationPreviewSnippet(transcript) }
    val style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 20.sp, letterSpacing = 0.sp)
    val measurer = rememberTextMeasurer()
    val appLayoutDirection = LocalLayoutDirection.current
    val preview = remember(snippet, style, appLayoutDirection, measurer) {
        val fallbackRtl = appLayoutDirection == LayoutDirection.Rtl
        val initialRtl = dictationTextIsRtl(snippet, fallbackRtl = fallbackRtl)
        val measured = measurer.measure(
            text = AnnotatedString(snippet),
            style = style,
            overflow = TextOverflow.Clip,
            softWrap = false,
            maxLines = 1,
            constraints = Constraints(),
            layoutDirection = if (initialRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        )
        DictationPreviewLayout(
            textWidthPx = measured.size.width.toFloat(),
            rtl = if (snippet.isEmpty()) {
                initialRtl
            } else {
                measured.getParagraphDirection(0) == ResolvedTextDirection.Rtl
            },
        )
    }
    val rtl = preview.rtl
    val textWidthPx = preview.textWidthPx
    val offset = remember { Animatable(0f) }
    val targetOffsetPx = dictationPreviewTargetOffsetPx(textWidthPx, availableWidthPx, rtl)
    val slideMode = dictationSlideMode(active = active, motionEnabled = motionEnabled)
    var seenOpenKey by remember { mutableIntStateOf(openKey) }
    LaunchedEffect(openKey, targetOffsetPx, slideMode) {
        if (dictationSlideResets(openKey, seenOpenKey)) {
            seenOpenKey = openKey
            offset.snapTo(0f)
        }
        when (slideMode) {
            DictationSlideMode.Hold -> offset.stop()
            DictationSlideMode.Snap -> offset.snapTo(targetOffsetPx)
            DictationSlideMode.Animate -> offset.animateTo(
                targetValue = targetOffsetPx,
                animationSpec = tween(DICTATION_OVERFLOW_MS),
            )
        }
    }
    val fadeWidthPx = availableWidthPx * PREVIEW_FADE_FRACTION
    val fadeModifier = if (fadeWidthPx > 0f) {
        Modifier.leadingOverflowFade(rtl = rtl, fadeWidthPx = fadeWidthPx) { offset.value }
    } else {
        Modifier
    }
    CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
        // Laid out at the open capsule's width from the first frame and pinned to the start edge,
        // so the opening capsule uncovers the words instead of squeezing them into the circle.
        Row(
            modifier = Modifier
                .wrapContentWidth(align = Alignment.Start, unbounded = true)
                .width(fullWidth)
                .padding(
                    start = startPadding,
                    top = PillVerticalPadding,
                    end = PillEndPadding,
                    bottom = PillVerticalPadding,
                )
                .clipToBounds()
                // The circle has no words yet; without a name the capsule is a silent button. The
                // name sits on the row because an empty text has no bounds for a screen reader.
                .semantics { if (snippet.isEmpty()) contentDescription = "Listening" },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RecordingWave(animate = active && motionEnabled)
            Spacer(Modifier.width(WaveGap))
            Box(
                modifier = Modifier.weight(1f).clipToBounds().then(fadeModifier),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = snippet,
                    modifier = Modifier
                        .wrapContentWidth(align = Alignment.Start, unbounded = true)
                        .graphicsLayer { translationX = offset.value }
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    style = style,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                )
            }
        }
    }
}

private class LeadingFadeBrushCache {
    private var key: LeadingFadeKey? = null
    private var cached: Brush? = null

    fun brush(rtl: Boolean, fadeWidthPx: Float, widthPx: Float): Brush? {
        if (!fadeWidthPx.isFinite() || fadeWidthPx <= 0f) return null
        val width = widthPx.coerceAtLeast(1f)
        val fade = fadeWidthPx.coerceIn(0f, width)
        if (fade <= 0f) return null
        // The fade mask depends on the container width only on the RTL edge.
        val nextKey = LeadingFadeKey(rtl, if (rtl) width else 0f, fade)
        val existing = cached
        if (existing != null && key == nextKey) return existing
        val created = if (rtl) {
            Brush.horizontalGradient(
                colors = listOf(Color.Black, Color.Transparent),
                startX = width - fade,
                endX = width,
            )
        } else {
            Brush.horizontalGradient(
                colors = listOf(Color.Transparent, Color.Black),
                startX = 0f,
                endX = fade,
            )
        }
        key = nextKey
        cached = created
        return created
    }

    private data class LeadingFadeKey(val rtl: Boolean, val widthPx: Float, val fadeWidthPx: Float)
}

@Composable
private fun Modifier.leadingOverflowFade(
    rtl: Boolean,
    fadeWidthPx: Float,
    currentOffsetPx: () -> Float,
): Modifier {
    val cache = remember { LeadingFadeBrushCache() }
    return this
        .graphicsLayer {
            val moving = currentOffsetPx()
            compositingStrategy = if (moving.isFinite() && moving != 0f) {
                CompositingStrategy.Offscreen
            } else {
                CompositingStrategy.Auto
            }
        }
        .drawWithContent {
            drawContent()
            val offsetPx = currentOffsetPx()
            if (!offsetPx.isFinite() || offsetPx == 0f) return@drawWithContent
            val brush = cache.brush(rtl, fadeWidthPx, size.width) ?: return@drawWithContent
            drawRect(brush = brush, blendMode = BlendMode.DstIn)
        }
}

@Composable
private fun ReviewDockContent(
    dictation: Dictation,
    state: DictationState.Review,
    engineLabel: String,
    interactive: Boolean,
) {
    var cuePhase by remember(state.draft.id, state.tail) {
        mutableStateOf(decodingCueOnTail(state.tail))
    }
    LaunchedEffect(state.draft.id, state.tail) {
        if (cuePhase == DecodingCuePhase.GraceWaiting) {
            delay(DECODING_CUE_GRACE_MS)
            cuePhase = decodingCueOnGraceElapsed(cuePhase)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = engineLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (cuePhase == DecodingCuePhase.Visible) {
                DottedWave(color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        OutlinedTextField(
            value = state.text,
            onValueChange = { if (interactive) dictation.edit(it) },
            readOnly = !interactive,
            modifier = Modifier.fillMaxWidth(),
            minLines = 1,
            maxLines = 3,
            isError = state.error != null,
            textStyle = MaterialTheme.typography.bodyMedium,
            placeholder = if (state.text.isEmpty() && state.tail == ReviewTail.Decoding) {
                { Text("···", color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)) }
            } else null,
        )
        state.error?.let { failure ->
            Text(
                text = failure.message ?: "Could not insert the transcript.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = dictation::cancel,
                enabled = interactive,
                modifier = Modifier.sizeIn(minHeight = 44.dp),
            ) {
                Text("Discard", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(4.dp))
            InsertActionButton(state = state, interactive = interactive, onConfirm = dictation::confirm)
        }
    }
}

@Composable
private fun InsertActionButton(
    state: DictationState.Review,
    interactive: Boolean,
    onConfirm: () -> Unit,
) {
    val ui = insertButtonUi(state, interactive)
    AnimatedContent(
        targetState = ui,
        contentKey = { it::class },
        transitionSpec = {
            (fadeIn(tween(100)) + scaleIn(tween(100), initialScale = 0.92f)) togetherWith
                (fadeOut(tween(90)) + scaleOut(tween(90), targetScale = 0.92f))
        },
        label = "dictation-insert-action",
    ) { current ->
        InsertActionButtonFace(ui = current, onConfirm = onConfirm)
    }
}

/** Each crossfading action paints its own container and ink together, so contrast never pairs states. */
@Composable
private fun InsertActionButtonFace(ui: InsertButtonUi, onConfirm: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    val insertEnabled = ui is InsertButtonUi.Insert && ui.enabled
    val container = if (insertEnabled) palette.primary else Color.Transparent
    val ink = when {
        ui is InsertButtonUi.Retry -> if (ui.enabled) palette.error else palette.error.copy(alpha = 0.38f)
        insertEnabled -> palette.onPrimary
        else -> palette.onSurfaceVariant.copy(alpha = 0.4f)
    }
    TextButton(
        onClick = onConfirm,
        enabled = ui.enabled,
        modifier = Modifier.sizeIn(minWidth = 68.dp, minHeight = 44.dp),
        shape = RoundedCornerShape(22.dp),
        colors = ButtonDefaults.textButtonColors(
            containerColor = container,
            contentColor = ink,
            disabledContainerColor = container,
            disabledContentColor = ink,
        ),
    ) {
        when (ui) {
            is InsertButtonUi.Retry -> Text("Retry", color = ink)
            is InsertButtonUi.Insert -> Text("Insert", color = ink)
        }
    }
}

@Composable
private fun DottedWave(color: Color) {
    var step by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(DOT_TICK_MS)
            step = (step + 1) % 3
        }
    }
    Row(
        modifier = Modifier.widthIn(min = 36.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(3) { index ->
            val alpha by animateFloatAsState(
                targetValue = if (index == step) 1f else 0.3f,
                animationSpec = tween(140),
                label = "dictation-dot-$index",
            )
            Box(
                Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(color.copy(alpha = alpha)),
            )
        }
    }
}

@Composable
private fun FailureDockContent(
    dictation: Dictation,
    state: DictationState.Failure,
    engineLabel: String,
    onUsePhonon: (() -> Unit)?,
    interactive: Boolean,
) {
    val message = when (state) {
        is DictationState.Failure.NoSpeech -> "No speech detected."
        is DictationState.Failure.Transcription -> state.message ?: "Could not transcribe the recording."
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(engineLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Failed", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        if (onUsePhonon != null) {
            Text(
                "Phonon 2.5 is installed and can take the next recording.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (onUsePhonon != null) {
                TextButton(
                    onClick = onUsePhonon,
                    enabled = interactive,
                    modifier = Modifier.sizeIn(minHeight = 44.dp),
                ) {
                    Text("Use Phonon 2.5", color = MaterialTheme.colorScheme.primary)
                }
            }
            TextButton(
                onClick = dictation::cancel,
                enabled = interactive,
                modifier = Modifier.sizeIn(minHeight = 44.dp),
            ) {
                Text("OK", color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
private fun SaveRetryDockContent(dictation: Dictation, interactive: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            "Correction not saved",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
        )
        Text(
            "The transcript was inserted. Retry to save the correction.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(
                onClick = dictation::cancel,
                enabled = interactive,
                modifier = Modifier.sizeIn(minHeight = 44.dp),
            ) {
                Text("Close", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(
                onClick = dictation::confirm,
                enabled = interactive,
                modifier = Modifier.sizeIn(minHeight = 44.dp),
            ) {
                Text("Retry", color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun ModelSetupDialog(
    engine: DictationEngine,
    installation: ModelInstallation,
    offerSetup: Boolean,
    onDownload: () -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
    onUseDefault: () -> Unit,
) {
    if (!offerSetup) return
    when (installation) {
        ModelInstallation.Installed -> Unit
        is ModelInstallation.Installing -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(installation.stage) },
            text = {
                Column {
                    ModelProgress(installation)
                    Text("Tap Dictate to check progress later.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("Hide") } },
            dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
        )
        ModelInstallation.Absent, is ModelInstallation.Failed -> {
            val failure = installation as? ModelInstallation.Failed
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(if (failure == null) engine.info.setupTitle else engine.info.installFailedTitle) },
                text = {
                    Column {
                        Text(failure?.message ?: engine.info.setupMessage)
                        if (engine.info.supportsLocalFile) {
                            TextButton(onClick = onImport) { Text("Install from file") }
                        }
                        if (engine.info.optional) {
                            TextButton(onClick = onUseDefault) { Text("Use Phonon 2.5") }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = onDownload) {
                        Text(if (failure == null) engine.info.downloadAction else engine.info.retryAction)
                    }
                },
                dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
            )
        }
    }
}
