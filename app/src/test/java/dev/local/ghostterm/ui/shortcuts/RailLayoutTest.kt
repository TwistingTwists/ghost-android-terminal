package dev.local.ghostterm.ui.shortcuts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shipped bar's counts: three modifiers pinned, and dictation plus the keyboard plus Exit in
 * fullscreen. The bar already pads 4 dp a side, so a screen of `widthDp` hands [railLayout]
 * `widthDp - 8`.
 */
private fun railAt(widthDp: Float, keyWidthDp: Float, fullscreen: Boolean): RailLayout =
    railLayout(
        contentWidthDp = widthDp - 8f,
        keyWidthDp = keyWidthDp,
        pinnedModifiers = 3,
        trailingKeys = if (fullscreen) 3 else 2,
    )

class RailLayoutTest {
    private val keyWidthDp = 48f

    @Test
    fun unpinsTheModifiersOnAThreeHundredAndTwentyDpFullscreenScreen() {
        // Rail would be 24 dp: the shipped rule does not pin here either.
        assertEquals(RailLayout.Scrolling, railAt(320f, keyWidthDp, fullscreen = true))
    }

    @Test
    fun unpinsTheModifiersOnAThreeHundredAndSixtyDpFullscreenScreen() {
        // Rail would be 64 dp, enough for ^C and a sliver, so the arrows stay out of reach.
        assertEquals(RailLayout.Scrolling, railAt(360f, keyWidthDp, fullscreen = true))
    }

    @Test
    fun keepsTheModifiersPinnedOnAThreeHundredAndEightyFourDpFullscreenScreen() {
        // Rail of exactly MIN_RAIL_DP, so this is the inclusive boundary.
        assertEquals(RailLayout.Pinned, railAt(384f, keyWidthDp, fullscreen = true))
    }

    @Test
    fun keepsTheModifiersPinnedOnAFourHundredAndElevenDpFullscreenScreen() {
        // Rail of 115 dp: one key, a gap and a real peek.
        assertEquals(RailLayout.Pinned, railAt(411f, keyWidthDp, fullscreen = true))
    }

    @Test
    fun unpinsTheModifiersOnAThreeHundredAndTwentyDpScreenWithTheKeyboardDown() {
        // Rail would be 72 dp, one key and nothing else, so unpin instead of leaving a sliver.
        assertEquals(RailLayout.Scrolling, railAt(320f, keyWidthDp, fullscreen = false))
    }

    @Test
    fun keepsTheModifiersPinnedOnAFourHundredAndElevenDpScreenWithTheKeyboardDown() {
        // Rail of 163 dp.
        assertEquals(RailLayout.Pinned, railAt(411f, keyWidthDp, fullscreen = false))
    }

    @Test
    fun unpinsTheModifiersWhenAFontScaleCaseWidensTheKeys() {
        // 32.dp * fontScale at 2.0 makes every key 64 dp, leaving a 19 dp rail at 411 dp wide.
        assertEquals(RailLayout.Scrolling, railAt(411f, 64f, fullscreen = true))
    }

    @Test
    fun pinsOnlyOnceTheRailKeepsTheMinimum() {
        assertTrue(MIN_RAIL_DP == 88f)
        // Fullscreen, 48 dp keys: the rail is contentWidth - 288, so 376 dp of content is the edge.
        assertEquals(RailLayout.Pinned, railLayout(376f, keyWidthDp, pinnedModifiers = 3, trailingKeys = 3))
        assertEquals(RailLayout.Scrolling, railLayout(375.9f, keyWidthDp, pinnedModifiers = 3, trailingKeys = 3))
    }

    @Test
    fun followsTheCountsTheConfiguredBarHandsIt() {
        // One pinned modifier and two trailing keys leave room on a screen the shipped bar unpins.
        assertEquals(RailLayout.Pinned, railLayout(312f, keyWidthDp, pinnedModifiers = 1, trailingKeys = 2))
        assertEquals(RailLayout.Scrolling, railLayout(312f, keyWidthDp, pinnedModifiers = 3, trailingKeys = 3))
    }

    @Test
    fun compactKeysFitTheUploadTrailingSlotOnStandardPhonesAndUnpinWhenTight() {
        val compactKeyWidthDp = 42f
        // 360 dp phone (352 dp content): 3 pinned + 3 trailing (upload, dictation, keyboard) = 252 dp, rail = 100 dp.
        assertEquals(RailLayout.Pinned, railLayout(352f, compactKeyWidthDp, pinnedModifiers = 3, trailingKeys = 3))
        // 320 dp phone (312 dp content): rail = 60 dp < MIN_RAIL_DP, so modifiers scroll with the rail.
        assertEquals(RailLayout.Scrolling, railLayout(312f, compactKeyWidthDp, pinnedModifiers = 3, trailingKeys = 3))
        // Fullscreen 360 dp phone with 48 dp sidebar (304 dp content) and 4 trailing keys (upload, dictation, keyboard, Exit): unpins.
        assertEquals(RailLayout.Scrolling, railLayout(304f, compactKeyWidthDp, pinnedModifiers = 3, trailingKeys = 4))
    }
}
