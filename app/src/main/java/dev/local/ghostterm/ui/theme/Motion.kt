package dev.local.ghostterm.ui.theme

import android.animation.ValueAnimator
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember

/** False while the system animator scale is zero, so a surface can show its still form instead. */
@Composable
internal fun rememberAnimationsEnabled(): Boolean {
    if (Build.VERSION.SDK_INT < 33) return ValueAnimator.areAnimatorsEnabled()
    val scale = remember { mutableFloatStateOf(if (ValueAnimator.getDurationScale() > 0f) 1f else 0f) }
    DisposableEffect(Unit) {
        val listener = ValueAnimator.DurationScaleChangeListener { value ->
            scale.floatValue = if (value > 0f) 1f else 0f
        }
        val registered = ValueAnimator.registerDurationScaleChangeListener(listener)
        onDispose { if (registered) ValueAnimator.unregisterDurationScaleChangeListener(listener) }
    }
    return scale.floatValue > 0f
}
