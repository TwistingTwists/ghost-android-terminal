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
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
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
 *
 * [Recording] is the red mic stop face. [RecordingCapsule] is the dark recording dock capsule:
 * dark glass with the silver rim and the moving rim glint, never the red face.
 */
internal enum class GlassRole { Panel, Raised, Selected, Recording, RecordingCapsule, Error }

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
private val RecordingCapsuleGlassFace = GlassFace(
    fillTop = CapsuleFillTop, fillBottom = CapsuleFillBottom,
    rimTop = GlassRimTop, rimDeep = GlassRimDeep, rimMid = GlassRimMid, rimBottom = GlassRimBottom,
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
    GlassRole.RecordingCapsule -> RecordingCapsuleGlassFace
    GlassRole.Error -> ErrorFace
}

internal object GlassDefaults {
    val Shape: Shape = RoundedCornerShape(16.dp)
    val RimWidth = 1.dp
    val ReflectionHeight = 6.dp
    val ShadowElevation = 4.dp
    val MinimumGlowDp = 24.dp
    val RimDeepStop = 0.24f
    val RimMidStop = 0.75f
    val SweepSeconds = 2.8f
    val GlowScale = 1.6f
    const val TWO_PI = 6.2831855f
}

/** True for the roles whose rim carries the moving AGSL glint. */
internal fun glassMovesRim(role: GlassRole): Boolean =
    role == GlassRole.Recording || role == GlassRole.RecordingCapsule

/**
 * Draws the cached glass material behind the receiver: a rounded fill, a thin silver rim or
 * selected inset ring, a soft top reflection and a restrained shadow. [role] picks the material;
 * [enabled] allows the moving rim reflection on [GlassRole.Recording] and
 * [GlassRole.RecordingCapsule] and never removes the static material, which stays legible when
 * the effect is disabled or unsupported. [elevation] defaults to [GlassDefaults.ShadowElevation];
 * pass 0.dp to skip the shadow layer on dense or tiny surfaces.
 *
 * The modifier adds no semantics and changes no measurement. Keep it on backgrounds and rims
 * only: not on text, icons, transcripts or the live terminal.
 */
@Composable
internal fun Modifier.glass(
    role: GlassRole = GlassRole.Panel,
    shape: Shape = GlassDefaults.Shape,
    enabled: Boolean = true,
    elevation: Dp = GlassDefaults.ShadowElevation,
): Modifier {
    val material = then(Modifier.glassMaterial(role, shape, elevation))
    if (!enabled || !glassMovesRim(role)) return material
    return material.then(Modifier.glassRimReflection(role, shape))
}

/** True when the GPU rim effect may be created for [role] in this environment. */
internal fun glassEffectSupported(
    role: GlassRole,
    enabled: Boolean,
    inspection: Boolean,
    hardwareAccelerated: Boolean,
): Boolean = glassMovesRim(role) && enabled && !inspection && hardwareAccelerated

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
): Boolean = glassMovesRim(role) &&
    started &&
    animationsEnabled &&
    glassEffectSupported(role, enabled, inspection, hardwareAccelerated)

/**
 * Advances the reflection phase by [deltaSeconds] over [periodSeconds], wrapped to 0..1.
 * Non-finite or non-positive periods return 0f; non-finite current or delta values leave a
 * finite phase in range. Negative deltas wrap backwards; exact multiples wrap to 0f.
 */
internal fun nextGlassPhase(current: Float, deltaSeconds: Float, periodSeconds: Float): Float {
    if (!periodSeconds.isFinite() || periodSeconds <= 0f) return 0f
    if (!current.isFinite()) return 0f
    fun wrap(value: Float): Float {
        if (!value.isFinite()) return 0f
        val wrapped = value - floor(value)
        return if (wrapped in 0f..<1f) wrapped else 0f
    }
    val wrappedCurrent = wrap(current)
    if (!deltaSeconds.isFinite()) return wrappedCurrent
    val delta = deltaSeconds / periodSeconds
    if (!delta.isFinite()) return wrappedCurrent
    val next = wrappedCurrent + delta
    if (!next.isFinite()) return wrappedCurrent
    return wrap(next)
}

/** Converts the minimum glow floor from dp to px for [density], total for non-finite inputs. */
internal fun glassMinimumGlowPx(minimumGlowDp: Float, density: Float): Float {
    val dp = if (minimumGlowDp.isFinite()) minimumGlowDp.coerceAtLeast(0f) else 0f
    val resolvedDensity = if (density.isFinite()) density.coerceAtLeast(0f) else 0f
    val px = dp * resolvedDensity
    return if (px.isFinite()) px else 0f
}

/** The AGSL rim glint radius in px for a corner [radiusPx] floored at [minimumGlowPx]. */
internal fun glassGlowPx(radiusPx: Float, minimumGlowPx: Float): Float {
    val radius = if (radiusPx.isFinite()) radiusPx else 0f
    val minimum = if (minimumGlowPx.isFinite()) minimumGlowPx.coerceAtLeast(0f) else 0f
    val glow = radius.coerceAtLeast(minimum) * GlassDefaults.GlowScale
    return if (glow.isFinite()) glow else Float.MAX_VALUE
}

private fun Modifier.glassMaterial(role: GlassRole, shape: Shape, elevation: Dp): Modifier {
    val glass = GlassMaterialElement(role, shape)
    if (elevation <= 0.dp) return glass
    val face = glassFace(role)
    return Modifier.shadow(
        elevation = elevation,
        shape = shape,
        clip = false,
        ambientColor = face.shadow,
        spotColor = face.shadow,
    ).then(glass)
}

private data class GlassMaterialElement(
    val role: GlassRole,
    val shape: Shape,
) : ModifierNodeElement<GlassMaterialNode>() {
    override fun create(): GlassMaterialNode = GlassMaterialNode(role, shape)

    override fun update(node: GlassMaterialNode) {
        node.update(role, shape)
    }
}

private class GlassMaterialCache(
    val path: Path,
    val fill: Brush,
    val rim: Brush,
    val reflection: Brush,
    val reflectionHeight: Float,
    val rimStroke: Stroke,
)

/**
 * Draws one glass face behind content. The path, brushes and stroke are rebuilt only when the
 * role, shape, size or layout direction changes, not when a caller recomposes.
 */
private class GlassMaterialNode(
    role: GlassRole,
    shape: Shape,
) : Modifier.Node(), DrawModifierNode {
    private var role = role
    private var shape = shape
    private var face = glassFace(role)
    private var cachedSize: Size? = null
    private var cachedLayoutDirection: LayoutDirection? = null
    private var cache: GlassMaterialCache? = null

    fun update(role: GlassRole, shape: Shape) {
        if (this.role == role && this.shape == shape) return
        this.role = role
        this.shape = shape
        this.face = glassFace(role)
        cache = null
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        val material = ensureCache()
        drawPath(material.path, material.fill)
        clipPath(material.path) {
            if (material.reflectionHeight > 0f) {
                drawRect(material.reflection, Offset.Zero, Size(size.width, material.reflectionHeight))
            }
            val ring = face.insetRing
            if (ring != null) drawPath(material.path, ring, style = material.rimStroke)
            else drawPath(material.path, material.rim, style = material.rimStroke)
        }
        drawContent()
    }

    private fun ContentDrawScope.ensureCache(): GlassMaterialCache {
        val existing = cache
        if (existing != null && cachedSize == size && cachedLayoutDirection == layoutDirection) return existing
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
        return GlassMaterialCache(path, fill, rim, reflection, reflectionHeight, rimStroke).also {
            cachedSize = size
            cachedLayoutDirection = layoutDirection
            cache = it
        }
    }
}

@Composable
private fun Modifier.glassRimReflection(role: GlassRole, shape: Shape): Modifier {
    val inspection = LocalInspectionMode.current
    val hardware = LocalView.current.isHardwareAccelerated
    val supported = glassEffectSupported(role, enabled = true, inspection = inspection, hardwareAccelerated = hardware)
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
        role = role,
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
    val minimumGlowPx = glassMinimumGlowPx(GlassDefaults.MinimumGlowDp.value, LocalDensity.current.density)
    return then(Modifier.glassRimDraw(shape, effect, phase, minimumGlowPx))
}

private fun Modifier.glassRimDraw(
    shape: Shape,
    effect: GlassRimEffect,
    phase: State<Float>,
    minimumGlowPx: Float,
): Modifier = GlassRimDrawElement(shape, effect, phase, minimumGlowPx)

private data class GlassRimDrawElement(
    val shape: Shape,
    val effect: GlassRimEffect,
    val phase: State<Float>,
    val minimumGlowPx: Float,
) : ModifierNodeElement<GlassRimDrawNode>() {
    override fun create(): GlassRimDrawNode = GlassRimDrawNode(shape, effect, phase, minimumGlowPx)

    override fun update(node: GlassRimDrawNode) {
        node.update(shape, effect, phase, minimumGlowPx)
    }
}

private class GlassRimCache(
    val path: Path,
    val radius: Float,
    val stroke: Stroke,
)

/**
 * Draws the moving rim glint. The clipped path, corner radius and stroke are cached until the
 * shape, size or layout direction changes; only the shader uniforms update per frame.
 */
private class GlassRimDrawNode(
    shape: Shape,
    effect: GlassRimEffect,
    phase: State<Float>,
    minimumGlowPx: Float,
) : Modifier.Node(), DrawModifierNode {
    private var shape = shape
    private var effect = effect
    private var phase = phase
    private var minimumGlowPx = minimumGlowPx
    private var cachedSize: Size? = null
    private var cachedLayoutDirection: LayoutDirection? = null
    private var cache: GlassRimCache? = null

    fun update(shape: Shape, effect: GlassRimEffect, phase: State<Float>, minimumGlowPx: Float) {
        if (this.shape != shape) {
            this.shape = shape
            cache = null
        }
        this.effect = effect
        this.phase = phase
        this.minimumGlowPx = minimumGlowPx
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        val rim = ensureCache()
        effect.position(size.width, size.height, rim.radius, phase.value, minimumGlowPx)
        clipPath(rim.path) {
            drawPath(rim.path, effect.brush, style = rim.stroke)
        }
        drawContent()
    }

    private fun ContentDrawScope.ensureCache(): GlassRimCache {
        val existing = cache
        if (existing != null && cachedSize == size && cachedLayoutDirection == layoutDirection) return existing
        val outline = shape.createOutline(size, layoutDirection, this)
        val path = Path().apply { addOutline(outline) }
        val radius = (outline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x
            ?: (size.minDimension * 0.25f)
        val stroke = Stroke(width = GlassDefaults.RimWidth.toPx() * 2f)
        return GlassRimCache(path, radius, stroke).also {
            cachedSize = size
            cachedLayoutDirection = layoutDirection
            cache = it
        }
    }
}

private class GlassRimEffect private constructor(private val shader: RuntimeShader) {
    val brush: ShaderBrush = RimShaderBrush(shader)
    private val light = FloatArray(2)

    init {
        shader.setFloatUniform("uTint", GlassGlint.red, GlassGlint.green, GlassGlint.blue, GlassGlint.alpha)
    }

    fun position(width: Float, height: Float, radius: Float, phase: Float, minimumGlowPx: Float) {
        val safePhase = if (phase.isFinite()) phase else 0f
        val angle = safePhase * GlassDefaults.TWO_PI
        val centerX = width * 0.5f
        val centerY = height * 0.5f
        val reachX = (width * 0.5f - radius).coerceAtLeast(0f)
        val reachY = (height * 0.5f - radius).coerceAtLeast(0f)
        light[0] = centerX + cos(angle) * reachX
        light[1] = centerY + sin(angle) * reachY
        shader.setFloatUniform("uLight", light)
        shader.setFloatUniform("uGlow", glassGlowPx(radius, minimumGlowPx))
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

internal const val RIM_SHADER = """
uniform float2 uLight;
uniform float uGlow;
uniform float4 uTint;

half4 main(float2 coord) {
    float d = distance(coord, uLight);
    float a = clamp(1.0 - smoothstep(0.0, uGlow, d), 0.0, 1.0);
    half alpha = half(uTint.a * a);
    return half4(half3(uTint.r, uTint.g, uTint.b) * alpha, alpha);
}
"""
