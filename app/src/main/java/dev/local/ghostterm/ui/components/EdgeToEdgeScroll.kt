package dev.local.ghostterm.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Scroll before applying safe-area insets so content glides behind transparent system bars
 * instead of clipping sharply above the navigation bar or display cutout.
 */
@Composable
internal fun Modifier.edgeToEdgeScroll(
    sides: WindowInsetsSides = WindowInsetsSides.Vertical + WindowInsetsSides.Horizontal,
    ime: Boolean = false,
    state: ScrollState = rememberScrollState(),
): Modifier = verticalScroll(state)
    .windowInsetsPadding(WindowInsets.safeDrawing.only(sides))
    .let { if (ime) it.imePadding() else it }
