package dev.local.ghostterm.ui.theme

import android.animation.ValueAnimator
import android.graphics.RuntimeShader
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * The single role vocabulary for glass surfaces. Call sites choose the role; this file only
 * draws it and never reads app state.
 */
internal enum class GlassRole { Panel, Raised, Selected, Recording, Error }

/** The cached fill, rim and ring of one [GlassRole]. */
internal data class GlassFace(
    val fillTop: Color,
    val fillBottom: Color,
    val rimTop: Color,
    val rimDeep: Color,
    val rimMid: Color,
    val rimBottom: Color,
    val insetRing: Color? = null,
    val shadow: Color = GlassShadow,
)

private val PanelFace = GlassFace(
    fillTop = GlassFillTop, fillBottom = GlassFillBottom,
    rimTop = GlassRimTop, rimDeep = GlassRimDeep, rimMid = GlassRimMid, rimBottom = GlassRimBottom,
)
private val RaisedFace = GlassFace(
    fillTop = GlassRaisedTop, fillBottom = GlassRaisedBottom,
    rimTop = GlassRimTop, rimDeep = GlassRimDeep, rimMid = GlassRimMid, rimBottom = GlassRimBottom,
)
private val SelectedFace = GlassFace(
    fillTop = SelectedFillTop, fillBottom = SelectedFillBottom,
    rimTop = SelectedRing, rimDeep = SelectedRing, rimMid = SelectedRing, rimBottom = SelectedRing,
    insetRing = SelectedRing,
)
private val RecordingGlassFace = GlassFace(
    fillTop = RecordingFaceTop, fillBottom = RecordingFace,
    rimTop = RecordingRim, rimDeep = RecordingRim, rimMid = RecordingRim, rimBottom = RecordingRim,
)
private val ErrorFace = GlassFace(
    fillTop = ErrorFillTop, fillBottom = ErrorFillBottom,
    rimTop = ErrorRim, rimDeep = ErrorRim, rimMid = ErrorRim, rimBottom = ErrorRim,
)

internal fun glassFace(role: GlassRole): GlassFace = when (role) {
    GlassRole.Panel -> PanelFace
    GlassRole.Raised -> RaisedFace
    GlassRole.Selected -> SelectedFace
    GlassRole.Recording -> RecordingGlassFace
    GlassRole.Error -> ErrorFace
}

internal object GlassDefaults {
    val Shape: Shape = RoundedCornerShape(16.dp)
    val RimWidth = 1.dp
    val ReflectionHeight = 6.dp
    val ShadowElevation = 4.dp
    val RimDeepStop = 0.24f
    val RimMidStop = 0.75f
    val SweepSeconds = 2.8f
    val GlowScale = 1.6f
    const val MinimumGlowPx = 24f
    const val TWO_PI = 6.2831855f
}

/**
 * Draws the cached glass material behind the receiver: a rounded fill, a thin silver rim or
 * selected inset ring, a soft top reflection and a restrained shadow. [role] picks the material;
 * [enabled] allows the moving rim reflection on [GlassRole.Recording] and never removes the
 * static material, which stays legible when the effect is disabled or unsupported.
 *
 * The modifier adds no semantics and changes no measurement. Keep it on backgrounds and rims
 * only: not on text, icons, transcripts or the live terminal.
 */
@Composable
internal fun Modifier.glass(
    role: GlassRole = GlassRole.Panel,
    shape: Shape = GlassDefaults.Shape,
    enabled: Boolean = true,
): Modifier {
    val material = then(Modifier.glassMaterial(role, shape))
    if (!enabled || role != GlassRole.Recording) return material
    return material.then(Modifier.glassRimReflection(shape))
}

/** True when the GPU rim effect may be created for this environment. */
internal fun glassEffectSupported(enabled: Boolean, inspection: Boolean, hardwareAccelerated: Boolean): Boolean =
    enabled && !inspection && hardwareAccelerated

/**
 * True only while the recording rim is active, visible and allowed to animate. Stationary roles
 * and reduced-motion sessions draw the static reflection and run no frame loop.
 */
internal fun glassMotionActive(
    role: GlassRole,
    enabled: Boolean,
    inspection: Boolean,
    started: Boolean,
    animationsEnabled: Boolean,
    hardwareAccelerated: Boolean,
): Boolean = role == GlassRole.Recording &&
    started &&
    animationsEnabled &&
    glassEffectSupported(enabled, inspection, hardwareAccelerated)

/** Advances the reflection phase by [deltaSeconds] over [periodSeconds], wrapped to 0..1. */
internal fun nextGlassPhase(current: Float, deltaSeconds: Float, periodSeconds: Float): Float {
    if (periodSeconds <= 0f) return 0f
    val next = current + deltaSeconds / periodSeconds
    return next - floor(next)
}

private fun Modifier.glassMaterial(role: GlassRole, shape: Shape): Modifier {
    val face = glassFace(role)
    return shadow(
        elevation = GlassDefaults.ShadowElevation,
        shape = shape,
        clip = false,
        ambientColor = face.shadow,
        spotColor = face.shadow,
    ).drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val path = Path().apply { addOutline(outline) }
        val fill = Brush.verticalGradient(
            colors = listOf(face.fillTop, face.fillBottom),
            startY = 0f,
            endY = size.height.coerceAtLeast(1f),
        )
        val rim = Brush.linearGradient(
            colorStops = arrayOf(
                0f to face.rimTop,
                GlassDefaults.RimDeepStop to face.rimDeep,
                GlassDefaults.RimMidStop to face.rimMid,
                1f to face.rimBottom,
            ),
            start = Offset.Zero,
            end = Offset(size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f)),
        )
        val reflectionHeight = size.height.coerceAtMost(GlassDefaults.ReflectionHeight.toPx())
        val reflection = Brush.verticalGradient(
            colors = listOf(GlassReflection, Color.Transparent),
            startY = 0f,
            endY = reflectionHeight.coerceAtLeast(1f),
        )
        val rimStroke = Stroke(width = GlassDefaults.RimWidth.toPx() * 2f)
        onDrawBehind {
            drawPath(path, fill)
            clipPath(path) {
                if (reflectionHeight > 0f) {
                    drawRect(reflection, Offset.Zero, Size(size.width, reflectionHeight))
                }
                val ring = face.insetRing
                if (ring != null) drawPath(path, ring, style = rimStroke)
                else drawPath(path, rim, style = rimStroke)
            }
        }
    }
}

@Composable
private fun Modifier.glassRimReflection(shape: Shape): Modifier {
    val inspection = LocalInspectionMode.current
    val hardware = LocalView.current.isHardwareAccelerated
    val supported = glassEffectSupported(enabled = true, inspection = inspection, hardwareAccelerated = hardware)
    val scale = remember { mutableFloatStateOf(if (ValueAnimator.getDurationScale() > 0f) 1f else 0f) }
    if (!supported) return this
    DisposableEffect(Unit) {
        val listener = ValueAnimator.DurationScaleChangeListener { value ->
            scale.floatValue = if (value > 0f) 1f else 0f
        }
        val registered = ValueAnimator.registerDurationScaleChangeListener(listener)
        onDispose { if (registered) ValueAnimator.unregisterDurationScaleChangeListener(listener) }
    }
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = state.isAtLeast(Lifecycle.State.STARTED)
    val effect = remember(supported) { GlassRimEffect.create() }
    if (effect == null) return this
    val active = glassMotionActive(
        role = GlassRole.Recording,
        enabled = true,
        inspection = inspection,
        started = started,
        animationsEnabled = scale.floatValue > 0f,
        hardwareAccelerated = hardware,
    )
    val phase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(active, effect) {
        if (!active) return@LaunchedEffect
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                if (last != 0L) {
                    val delta = (now - last) / 1_000_000_000f
                    phase.floatValue = nextGlassPhase(phase.floatValue, delta, GlassDefaults.SweepSeconds)
                }
                last = now
            }
        }
    }
    return then(Modifier.glassRimDraw(shape, effect, phase))
}

private fun Modifier.glassRimDraw(shape: Shape, effect: GlassRimEffect, phase: State<Float>): Modifier =
    drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val path = Path().apply { addOutline(outline) }
        val radius = (outline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x
            ?: (size.minDimension * 0.25f)
        val stroke = Stroke(width = GlassDefaults.RimWidth.toPx() * 2f)
        onDrawBehind {
            effect.position(size.width, size.height, radius, phase.value)
            clipPath(path) {
                drawPath(path, effect.brush, style = stroke)
            }
        }
    }

private class GlassRimEffect private constructor(private val shader: RuntimeShader) {
    val brush: ShaderBrush = RimShaderBrush(shader)
    private val light = FloatArray(2)

    init {
        shader.setFloatUniform("uTint", GlassGlint.red, GlassGlint.green, GlassGlint.blue, GlassGlint.alpha)
    }

    fun position(width: Float, height: Float, radius: Float, phase: Float) {
        val angle = phase * GlassDefaults.TWO_PI
        val centerX = width * 0.5f
        val centerY = height * 0.5f
        val reachX = (width * 0.5f - radius).coerceAtLeast(0f)
        val reachY = (height * 0.5f - radius).coerceAtLeast(0f)
        light[0] = centerX + cos(angle) * reachX
        light[1] = centerY + sin(angle) * reachY
        shader.setFloatUniform("uLight", light)
        shader.setFloatUniform("uGlow", radius.coerceAtLeast(GlassDefaults.MinimumGlowPx) * GlassDefaults.GlowScale)
    }

    companion object {
        fun create(): GlassRimEffect? = try {
            GlassRimEffect(RuntimeShader(RIM_SHADER))
        } catch (error: IllegalArgumentException) {
            null
        }
    }
}

private class RimShaderBrush(private val shader: Shader) : ShaderBrush() {
    override fun createShader(size: Size): Shader = shader
}

private const val RIM_SHADER = """
uniform float2 uLight;
uniform float uGlow;
uniform float4 uTint;

half4 main(float2 coord) {
    float d = distance(coord, uLight);
    float a = 1.0 - smoothstep(0.0, uGlow, d);
    return half4(half3(uTint.r, uTint.g, uTint.b), half(uTint.a * a));
}
"""
