package dev.local.ghostterm.ui.dictation

import dev.local.ghostterm.core.dictation.ReviewTail

internal const val DECODING_CUE_GRACE_MS = 180L

/**
 * Grace timer phase for a cue that shows the tail is still decoding: the dots in the review dock
 * header while the tail is `Decoding`, and the arc on the mic key while it is `ArmedInsert`. Each
 * owner waits on its own tail, so a tail that finishes inside the grace never shows a cue.
 *
 * ```text
 * Hidden <--[tail != waited]-- GraceWaiting --[180ms elapsed]--> Visible
 *    |                                                              |
 *    +------------------[tail == waited]---> GraceWaiting           +--[tail != waited]--> Hidden
 * ```
 */
internal enum class DecodingCuePhase { Hidden, GraceWaiting, Visible }

internal fun decodingCueOnTail(tail: ReviewTail, waited: ReviewTail = ReviewTail.Decoding): DecodingCuePhase =
    if (tail == waited) DecodingCuePhase.GraceWaiting else DecodingCuePhase.Hidden

internal fun decodingCueOnGraceElapsed(phase: DecodingCuePhase): DecodingCuePhase =
    if (phase == DecodingCuePhase.GraceWaiting) DecodingCuePhase.Visible else phase
