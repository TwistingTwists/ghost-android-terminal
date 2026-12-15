package dev.local.ghostterm.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Scroll before applying [WindowInsets.safeDrawing] insets (system bars, display cutouts, and IME)
 * so content glides behind transparent bars instead of clipping sharply above them.
 */
@Composable
internal fun Modifier.edgeToEdgeScroll(
    sides: WindowInsetsSides = WindowInsetsSides.Vertical + WindowInsetsSides.Horizontal,
    state: ScrollState = rememberScrollState(),
): Modifier = verticalScroll(state)
    .windowInsetsPadding(WindowInsets.safeDrawing.only(sides))
