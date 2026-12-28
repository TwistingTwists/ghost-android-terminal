package dev.local.ghostterm.ui.dictation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.local.ghostterm.R
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.ReviewTail
import dev.local.ghostterm.ui.theme.Champagne
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.RecordingInk
import dev.local.ghostterm.ui.theme.glass
import dev.local.ghostterm.ui.theme.rememberAnimationsEnabled
import kotlinx.coroutines.delay

private val DictationDoneGreen = Color(0xff5fc987)

internal const val DICTATION_DISABLED_FACE_ALPHA = 0.55f
internal const val DICTATION_DISABLED_INK_ALPHA = 0.38f
internal const val DICTATION_RESTART_GUARD_MS = 400L
private const val DONE_FADE_MS = 420
private const val DONE_WASH_ALPHA = 0.14f
private const val PENDING_LAP_MS = 1_100
private const val PENDING_ARC_FRACTION = 0.3f
private const val PENDING_STILL_ALPHA = 0.5f

private val KeyCellWidth = 42.dp
private val KeyCellHeight = 40.dp
private val KeyFaceInset = 1.5.dp
private val KeyFaceRadius = 8.dp
private val KeyFaceShape = RoundedCornerShape(KeyFaceRadius)
private val KeyRingStroke = 1.5.dp

/**
 * What the mic key shows for a dictation state. A take that inserts straight from the key has no
 * card, so the key carries the whole report: red while it listens, an arc while the last words
 * decode, a green rim when the text has landed.
 */
internal enum class DictationKeyFace { Ready, Listening, Inserting, Inserted, Unavailable }

internal fun dictationKeyFace(state: DictationState): DictationKeyFace = when (state) {
    DictationState.Idle -> DictationKeyFace.Ready
    // The key turns red on the tap itself; the microphone opening is not worth a separate face.
    DictationState.Starting, is DictationState.Recording -> DictationKeyFace.Listening
    is DictationState.Review ->
        if (state.tail == ReviewTail.ArmedInsert) DictationKeyFace.Inserting else DictationKeyFace.Unavailable
    is DictationState.Inserted -> DictationKeyFace.Inserted
    DictationState.PermissionDenied,
    is DictationState.Failure,
    is DictationState.Saving,
    -> DictationKeyFace.Unavailable
}

/** A tap starts a take, or inserts the one being recorded. Every other state ignores the key. */
internal fun isDictationButtonEnabled(state: DictationState): Boolean =
    state == DictationState.Idle || state is DictationState.Inserted || state is DictationState.Recording

/**
 * The second tap of a double tap can land after a short take has already been inserted, where it
 * would start a new recording. A start this soon after the tap that inserted is that second tap.
 */
internal fun dictationStartAllowed(nowMs: Long, lastInsertTapMs: Long?): Boolean {
    if (lastInsertTapMs == null) return true
    val elapsed = nowMs - lastInsertTapMs
    return elapsed < 0 || elapsed >= DICTATION_RESTART_GUARD_MS
}

/** What one tap on the mic key does. */
internal enum class DictationTap { Insert, Ignore, OfferSetup, Start }

/**
 * A tap while recording inserts the take. A tap at rest starts one, after the speech model is
 * installed and outside the double-tap guard. Every state in between ignores the key, so a tap
 * can never discard, re-insert or interrupt a take that is already on its way to the terminal.
 */
internal fun dictationTap(state: DictationState, startAllowed: Boolean, installed: Boolean): DictationTap = when {
    state is DictationState.Recording -> DictationTap.Insert
    state != DictationState.Idle && state !is DictationState.Inserted -> DictationTap.Ignore
    !startAllowed -> DictationTap.Ignore
    !installed -> DictationTap.OfferSetup
    else -> DictationTap.Start
}

/** The mic key dims its glass face when it has nothing to offer, matching the shortcut upload key. */
internal fun dictationButtonFaceAlpha(available: Boolean): Float =
    if (available) 1f else DICTATION_DISABLED_FACE_ALPHA

/** The mic key dims its label or icon ink when it has nothing to offer, matching the shortcut upload key. */
internal fun dictationButtonInkAlpha(available: Boolean): Float =
    if (available) 1f else DICTATION_DISABLED_INK_ALPHA

/**
 * The accessible name of the dictation button: the file's `description` when it set one, otherwise
 * the shipped words for what the next tap does.
 */
internal fun dictationDescription(description: String?, recording: Boolean): String =
    description ?: if (recording) "Insert dictation" else "Dictate"

/** The spoken state beside the key's name, for the faces a sighted user reads from colour. */
internal fun dictationKeyStateDescription(face: DictationKeyFace): String? = when (face) {
    DictationKeyFace.Listening -> "Recording"
    DictationKeyFace.Inserting -> "Inserting"
    DictationKeyFace.Inserted -> "Inserted"
    DictationKeyFace.Ready, DictationKeyFace.Unavailable -> null
}

/** The take whose insert is waiting on its last words, or null when no insert is pending. */
internal fun dictationPendingInsertId(state: DictationState): String? =
    (state as? DictationState.Review)?.takeIf { it.tail == ReviewTail.ArmedInsert }?.draft?.id

@Composable
internal fun DictationButton(
    state: State<DictationState>,
    label: String?,
    description: String?,
    onClick: () -> Unit,
) {
    // Derived, so a transcript update that leaves the face unchanged does not redraw the key.
    val face by remember(state) { derivedStateOf { dictationKeyFace(state.value) } }
    val enabled by remember(state) { derivedStateOf { isDictationButtonEnabled(state.value) } }
    val pendingId by remember(state) { derivedStateOf { dictationPendingInsertId(state.value) } }
    var cue by remember(pendingId) {
        mutableStateOf(decodingCueOnTail(pendingTail(pendingId), waited = ReviewTail.ArmedInsert))
    }
    LaunchedEffect(pendingId) {
        if (cue == DecodingCuePhase.GraceWaiting) {
            delay(DECODING_CUE_GRACE_MS)
            cue = decodingCueOnGraceElapsed(cue)
        }
    }
    val listening = face == DictationKeyFace.Listening
    val available = face != DictationKeyFace.Unavailable
    val faceAlpha = dictationButtonFaceAlpha(available)
    val inkAlpha = dictationButtonInkAlpha(available)
    val spokenState = dictationKeyStateDescription(face)
    Box(
        modifier = Modifier
            .size(width = KeyCellWidth, height = KeyCellHeight)
            .dictationKeyRing(face = face, pending = cue == DecodingCuePhase.Visible),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .padding(KeyFaceInset)
                .graphicsLayer { alpha = faceAlpha }
                .glass(
                    role = if (listening) GlassRole.Recording else GlassRole.Panel,
                    shape = KeyFaceShape,
                    elevation = 0.dp,
                ),
        )
        IconButton(
            onClick = onClick,
            modifier = Modifier.matchParentSize(),
            enabled = enabled,
        ) {
            when {
                label != null -> Text(
                    // The file gave this key a label, so it is the key; the shipped icon is the default.
                    label,
                    modifier = Modifier.semantics {
                        if (description != null) contentDescription = description
                        if (spokenState != null) stateDescription = spokenState
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    color = (if (listening) RecordingInk else MaterialTheme.colorScheme.onSurface)
                        .copy(alpha = inkAlpha),
                )
                listening -> Box(
                    Modifier.size(10.dp)
                        .background(RecordingInk.copy(alpha = inkAlpha), RoundedCornerShape(3.dp))
                        .semantics {
                            contentDescription = dictationDescription(description, recording = true)
                            if (spokenState != null) stateDescription = spokenState
                        },
                )
                else -> Icon(
                    painterResource(R.drawable.ic_dictation_mic),
                    contentDescription = dictationDescription(description, recording = false),
                    modifier = Modifier.size(18.dp).semantics {
                        if (spokenState != null) stateDescription = spokenState
                    },
                    tint = Champagne.copy(alpha = inkAlpha),
                )
            }
        }
    }
}

private fun pendingTail(pendingId: String?): ReviewTail =
    if (pendingId != null) ReviewTail.ArmedInsert else ReviewTail.Ready

/**
 * Draws the key's report on its rim: a champagne arc that laps the face while an insert waits on
 * its last words, and a green rim that holds while the take is `Inserted` and then fades. Both
 * animated values are read in the draw phase only, so neither recomposes or relays out the bar.
 */
@Composable
private fun Modifier.dictationKeyRing(face: DictationKeyFace, pending: Boolean): Modifier {
    val motionEnabled = rememberAnimationsEnabled()
    val done = remember { Animatable(0f) }
    LaunchedEffect(face) {
        when (face) {
            DictationKeyFace.Inserted -> done.snapTo(1f)
            // A new take paints the red face at once; a fading green rim over it would read as an error.
            DictationKeyFace.Listening -> done.snapTo(0f)
            else -> done.animateTo(0f, tween(DONE_FADE_MS))
        }
    }
    val lap = if (pending && motionEnabled) {
        rememberInfiniteTransition(label = "dictation-key-pending").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(PENDING_LAP_MS, easing = LinearEasing)),
            label = "dictation-key-pending-lap",
        )
    } else null
    return drawWithCache {
        val stroke = KeyRingStroke.toPx()
        val inset = KeyFaceInset.toPx() + stroke / 2f
        val radius = (KeyFaceRadius.toPx() - stroke / 2f).coerceAtLeast(0f)
        val outline = Path().apply {
            addRoundRect(RoundRect(inset, inset, size.width - inset, size.height - inset, CornerRadius(radius)))
        }
        val measure = PathMeasure().apply { setPath(outline, forceClosed = true) }
        val length = measure.length
        val arc = Path()
        val rim = Stroke(width = stroke)
        val sweep = Stroke(width = stroke, cap = StrokeCap.Round)
        onDrawWithContent {
            drawContent()
            val doneAlpha = done.value
            if (doneAlpha > 0f) {
                drawPath(outline, DictationDoneGreen, alpha = doneAlpha * DONE_WASH_ALPHA)
                drawPath(outline, DictationDoneGreen, alpha = doneAlpha, style = rim)
            }
            if (pending) {
                val phase = lap?.value
                if (phase == null) {
                    drawPath(outline, Champagne, alpha = PENDING_STILL_ALPHA, style = rim)
                } else {
                    arc.rewind()
                    val start = phase * length
                    val end = start + length * PENDING_ARC_FRACTION
                    measure.getSegment(start, minOf(end, length), arc, true)
                    if (end > length) measure.getSegment(0f, end - length, arc, true)
                    drawPath(arc, Champagne, style = sweep)
                }
            }
        }
    }
}
