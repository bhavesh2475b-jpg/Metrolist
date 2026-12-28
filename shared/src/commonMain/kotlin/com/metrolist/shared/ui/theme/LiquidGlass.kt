/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.highlight.HighlightStyle
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.metrolist.shared.settings.AppThemeStyle
import com.metrolist.shared.settings.LiquidGlassAccent
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Snapshot of the user's optional Mornye-style Liquid Glass configuration.
 * When [enabled] is false (the default Material mode), glass modifiers act as no-ops.
 */
@Immutable
data class LiquidGlassConfig(
    val enabled: Boolean = false,
    val accent: LiquidGlassAccent = LiquidGlassAccent.BLUE,
    val clarity: Float = DEFAULT_CLARITY,
    val outlines: Boolean = true,
    val fullLiquidGlass: Boolean = false,
    val playerEnabled: Boolean = true,
    val pureBlack: Boolean = false,
    val lyricsBlur: Float = DEFAULT_LYRICS_BLUR,
) {
    val isPlayerGlassActive: Boolean
        get() = enabled && playerEnabled

    val clarityFraction: Float
        get() = clarity.coerceIn(0f, 1f)

    /** Blur radius calibrated from [clarity] (clearer glass stays crisp with subtle optical softening). */
    val blurRadiusDp: Dp
        get() = (20f - clarityFraction * 12f).coerceIn(6f, 22f).dp

    /** Resting bevel refraction depth (0..1) scaled gently by clarity. */
    val restingRefractionDepth: Float
        get() = (0.18f + clarityFraction * 0.24f).coerceIn(0.14f, 0.48f)

    /** Body tint alpha scaled inversely with [clarity] so glass stays translucent yet legible over busy content. */
    fun bodyTintAlpha(darkTheme: Boolean): Float =
        if (darkTheme) {
            (0.66f - clarityFraction * 0.28f).coerceIn(0.36f, 0.72f)
        } else {
            (0.84f - clarityFraction * 0.24f).coerceIn(0.56f, 0.88f)
        }

    fun bodyTintColor(darkTheme: Boolean): Color {
        val base =
            if (darkTheme) {
                if (pureBlack) Color(0xFF0A0A0D) else Color(0xFF1A1A20)
            } else {
                Color(0xFFFCFCFE)
            }
        return base.copy(alpha = bodyTintAlpha(darkTheme))
    }

    /** Quadratic luma-based body darkening matching Mornye's mornye_motion_glass.frag. */
    fun bodyShade(darkTheme: Boolean): Float = if (darkTheme) 0.62f else 0.12f

    companion object {
        const val DEFAULT_CLARITY = 0.75f
        const val DEFAULT_LYRICS_BLUR = 1.0f
    }
}

/**
 * Shared Kyant0 [LayerBackdrop] holder so floating glass chrome (nav bar, mini-player, snackbars,
 * player buttons, 3-dot menu, Automix sheet) can refract live pixels underneath with full inverse
 * transform support and zero recursion.
 */
@Stable
class LiquidGlassBackdropHost(
    val backdrop: LayerBackdrop,
) {
    val layer: GraphicsLayer
        get() = backdrop.graphicsLayer
}

val LocalLiquidGlassConfig = compositionLocalOf { LiquidGlassConfig() }

val LocalLiquidGlassBackdropHost = compositionLocalOf<LiquidGlassBackdropHost?> { null }

@Composable
fun rememberLiquidGlassBackdropHost(): LiquidGlassBackdropHost {
    val backdrop = rememberLayerBackdrop()
    return remember(backdrop) { LiquidGlassBackdropHost(backdrop) }
}

/**
 * Records this node's content into [host]'s Kyant0 [LayerBackdrop] while still drawing normally.
 * Must be placed on a sibling behind floating glass surfaces (never as an ancestor of the glass surface).
 */
fun Modifier.liquidGlassBackdropSource(
    host: LiquidGlassBackdropHost?,
    enabled: Boolean,
): Modifier {
    if (host == null || !enabled) return this
    return this.layerBackdrop(host.backdrop)
}

@Composable
fun rememberLiquidGlassConfig(settings: Settings = Settings.shared): LiquidGlassConfig {
    val enabled = settings.appThemeStyle == AppThemeStyle.LIQUID_GLASS
    val accent = settings.liquidGlassAccent
    val clarity = settings.liquidGlassClarity.coerceIn(0f, 1f)
    val outlines = settings.liquidGlassOutlines
    val fullLiquidGlass = settings.liquidGlassFull
    val playerEnabled = settings.liquidGlassPlayer
    val pureBlack = settings.liquidGlassPureBlack
    val lyricsBlur = settings.liquidGlassLyricsBlur.coerceIn(0f, 1.5f)
    return remember(enabled, accent, clarity, outlines, fullLiquidGlass, playerEnabled, pureBlack, lyricsBlur) {
        LiquidGlassConfig(
            enabled = enabled,
            accent = accent,
            clarity = clarity,
            outlines = outlines,
            fullLiquidGlass = fullLiquidGlass,
            playerEnabled = playerEnabled,
            pureBlack = pureBlack,
            lyricsBlur = lyricsBlur,
        )
    }
}

/** Smoothstep easing matching Mornye's `mornyeEase` to prevent gradient banding. */
fun mornyeEase(t: Float): Float {
    val x = t.coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}

/** 12-stop smoothstep gradient from [from] to [to] between [start] and [end]. */
fun mornyeEasedGradientStops(
    from: Color,
    to: Color,
    start: Float = 0f,
    end: Float = 1f,
    steps: Int = 12,
): Array<Pair<Float, Color>> =
    Array(steps + 1) { index ->
        val frac = index.toFloat() / steps
        val stop = start + (end - start) * frac
        stop to lerp(from, to, mornyeEase(frac))
    }

/**
 * Derives Mornye's muted two-tone HSL player gradient from album artwork color.
 * Dark/black covers smoothly scale depth down toward near-black instead of gray.
 */
fun mornyePlayerGradientColors(
    sourceColor: Color?,
    fullBleed: Boolean = true,
): Pair<Color, Color> {
    val base = sourceColor ?: Color(0xFF808080)
    val hsl = rgbToHsl(base)
    val lightness = hsl[2]
    val depth = 0.1f + (1f - 0.1f) * (lightness / 0.35f).coerceIn(0f, 1f)
    val mutedSat = hsl[1].coerceIn(0f, 0.34f)
    val topLight = ((0.28f + lightness * 0.24f) * depth).coerceIn(0.02f, 0.65f)
    val bottomLight = ((0.14f + lightness * 0.20f) * depth).coerceIn(0.01f, 0.45f)
    val topColor = hslToColor(hsl[0], mutedSat, topLight)
    val bottomColor = hslToColor(hsl[0], mutedSat, bottomLight)
    return if (fullBleed) topColor to bottomColor else topColor to bottomColor
}

/** Specular rim border matching Mornye's `rimLight` / `rimShade` glass edge treatment. */
fun Modifier.liquidGlassRim(
    shape: Shape,
    config: LiquidGlassConfig,
    darkTheme: Boolean,
    intensity: Float = 1f,
): Modifier {
    if (!config.enabled || !config.outlines || intensity <= 0f) return this
    val rimLight =
        if (darkTheme) {
            Color.White.copy(alpha = (0.38f * intensity).coerceIn(0f, 0.65f))
        } else {
            Color.White.copy(alpha = (0.84f * intensity).coerceIn(0f, 0.94f))
        }
    val rimMid =
        if (darkTheme) {
            Color.White.copy(alpha = (0.10f * intensity).coerceIn(0f, 0.35f))
        } else {
            Color.Black.copy(alpha = (0.05f * intensity).coerceIn(0f, 0.22f))
        }
    val rimShade =
        if (darkTheme) {
            Color.Black.copy(alpha = (0.30f * intensity).coerceIn(0f, 0.55f))
        } else {
            Color.Black.copy(alpha = (0.14f * intensity).coerceIn(0f, 0.35f))
        }
    val borderWidth = if (darkTheme) 0.9.dp else 1.dp
    return this.border(
        width = borderWidth,
        brush = Brush.linearGradient(colors = listOf(rimLight, rimMid, rimShade)),
        shape = shape,
    )
}

/**
 * Platform-specific glass shader/blur applied strictly to a backdrop layer (never foreground text/icons).
 * On Android API 33+, runs Mornye-inspired AGSL fragment shader with optional rounded-rect bezel
 * refraction, chromatic edge dispersion, saturation shaping, quadratic luma body shade, and specular rim.
 */
@Composable
expect fun Modifier.liquidGlassBackdropEffect(
    blurRadius: Dp,
    tint: Color,
    saturation: Float,
    bodyShade: Float,
    fullMotion: Boolean,
    chromaticAberration: Float,
    cornerRadius: Dp = 28.dp,
    refractionDepth: Float = 0.30f,
    rimIntensity: Float = 0f,
): Modifier

/** Whether [liquidGlassBackdropEffect] already composites the optical tint in-shader (avoids double-tinting). */
internal expect val liquidGlassShaderAppliesTint: Boolean

/**
 * Applies Kyant0 AndroidLiquidGlass (`com.kyant.backdrop.drawBackdrop`) optics to any same-window
 * surface over [backdrop]: vibrancy, color controls, Gaussian blur, analytical rounded-rect lens
 * refraction (with optional chromatic dispersion), directional specular highlight, soft drop shadow,
 * and subtle inner luminous edge.
 *
 * Do NOT chain `.clip(shape)` before this modifier so the outer [Shadow] is not clipped.
 */
@Composable
fun Modifier.kyantLiquidGlass(
    backdrop: Backdrop,
    shape: Shape,
    config: LiquidGlassConfig = LocalLiquidGlassConfig.current,
    darkTheme: Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.5f,
    tintOverride: Color? = null,
    blurRadiusOverride: Dp? = null,
    refractionHeight: Dp = 14.dp,
    refractionAmount: Dp = 26.dp,
    depthEffect: Boolean = true,
    chromaticAberration: Boolean = config.fullLiquidGlass,
    highlightIntensity: Float = if (config.outlines) 1f else 0f,
    shadowElevation: Dp = 0.dp,
    exportedBackdrop: LayerBackdrop? = null,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
): Modifier {
    val tint = tintOverride ?: config.bodyTintColor(darkTheme)
    val effectiveBlur = blurRadiusOverride ?: (config.blurRadiusDp * 0.90f).coerceIn(8.dp, 22.dp)
    val supportsLens = shape is CornerBasedShape || shape is AbsoluteRoundedCornerShape
    val rimLightTop =
        if (darkTheme) {
            Color.White.copy(alpha = 0.12f * (0.4f + 0.6f * config.clarityFraction))
        } else {
            Color.White.copy(alpha = 0.30f * (0.4f + 0.6f * config.clarityFraction))
        }
    return this.drawBackdrop(
        backdrop = backdrop,
        shape = { shape },
        effects = {
            vibrancy()
            colorControls(
                brightness = if (darkTheme) -0.07f else 0.05f,
                saturation = if (darkTheme) 1.28f else 1.16f,
            )
            blur(effectiveBlur.toPx())
            if (supportsLens && refractionHeight > 0.dp && refractionAmount > 0.dp) {
                val depthScale = (0.65f + 0.55f * config.clarityFraction).coerceIn(0.65f, 1.25f)
                lens(
                    refractionHeight = (refractionHeight * depthScale).toPx(),
                    refractionAmount = (refractionAmount * depthScale).toPx(),
                    depthEffect = depthEffect,
                    chromaticAberration = chromaticAberration,
                )
            }
        },
        highlight = {
            if (config.outlines && highlightIntensity > 0.01f) {
                Highlight(
                    width = if (darkTheme) 0.75.dp else 1.dp,
                    alpha = (highlightIntensity * if (darkTheme) 0.85f else 0.95f).coerceIn(0f, 1f),
                    style =
                        HighlightStyle.Default(
                            color = Color.White.copy(alpha = if (darkTheme) 0.58f else 0.82f),
                            blendMode = BlendMode.Plus,
                            angle = 45f,
                            falloff = 1.2f,
                        ),
                )
            } else {
                null
            }
        },
        shadow = {
            if (shadowElevation > 0.dp) {
                Shadow(
                    radius = shadowElevation * 1.8f,
                    offset = DpOffset(0.dp, shadowElevation * 0.35f),
                    color = Color.Black.copy(alpha = if (darkTheme) 0.32f else 0.14f),
                )
            } else {
                null
            }
        },
        innerShadow = {
            if (config.outlines && highlightIntensity > 0.01f) {
                InnerShadow(
                    radius = 12.dp,
                    offset = DpOffset(0.dp, 2.dp),
                    color = Color.White,
                    alpha = (if (darkTheme) 0.14f else 0.22f) * highlightIntensity,
                )
            } else {
                null
            }
        },
        layerBlock = layerBlock,
        exportedBackdrop = exportedBackdrop,
        onDrawSurface = {
            drawRect(tint)
            drawRect(
                brush =
                    Brush.verticalGradient(
                        0f to rimLightTop,
                        0.40f to Color.Transparent,
                        1f to Color.Transparent,
                    ),
            )
        },
    )
}

/**
 * Renders the live recorded backdrop from [LocalLiquidGlassBackdropHost] through Kyant0's
 * `drawBackdrop` optical pipeline (vibrancy + blur + lens refraction + highlight + inner shadow).
 * Falls back cleanly to [fallbackContent] with the platform shader when no live backdrop host exists.
 */
@Composable
fun LiquidGlassSampledBackdrop(
    shape: Shape,
    cornerRadius: Dp,
    config: LiquidGlassConfig,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
    backdropHost: LiquidGlassBackdropHost? = LocalLiquidGlassBackdropHost.current,
    tintOverride: Color? = null,
    refractionDepth: Float = config.restingRefractionDepth,
    chromaticAberration: Float = if (config.fullLiquidGlass) 0.34f else 0.14f,
    rimIntensity: Float = if (config.outlines) 1f else 0f,
    exportedBackdrop: LayerBackdrop? = null,
    fallbackContent: (@Composable BoxScope.() -> Unit)? = null,
) {
    val tint = tintOverride ?: config.bodyTintColor(darkTheme)
    if (backdropHost != null) {
        val refractScale = (refractionDepth / 0.42f).coerceIn(0.45f, 1.65f)
        Box(
            modifier =
                modifier.kyantLiquidGlass(
                    backdrop = backdropHost.backdrop,
                    shape = shape,
                    config = config,
                    darkTheme = darkTheme,
                    tintOverride = tint,
                    refractionHeight = (12.dp * refractScale).coerceIn(6.dp, 26.dp),
                    refractionAmount = (22.dp * refractScale).coerceIn(10.dp, 46.dp),
                    depthEffect = true,
                    chromaticAberration = chromaticAberration >= 0.18f || config.fullLiquidGlass,
                    highlightIntensity = rimIntensity,
                    exportedBackdrop = exportedBackdrop,
                ),
        )
        return
    }

    val shaderRuns = fallbackContent != null && liquidGlassShaderAppliesTint
    val rimLightTop =
        if (darkTheme) {
            Color.White.copy(alpha = 0.14f * (0.4f + 0.6f * config.clarityFraction))
        } else {
            Color.White.copy(alpha = 0.38f * (0.4f + 0.6f * config.clarityFraction))
        }
    Box(modifier = modifier.clip(shape)) {
        if (fallbackContent != null) {
            Box(
                modifier =
                    Modifier
                        .matchParentSize()
                        .liquidGlassBackdropEffect(
                            blurRadius = config.blurRadiusDp,
                            tint = tint,
                            saturation = if (darkTheme) 1.28f else 1.12f,
                            bodyShade = config.bodyShade(darkTheme),
                            fullMotion = config.fullLiquidGlass,
                            chromaticAberration = chromaticAberration,
                            cornerRadius = cornerRadius,
                            refractionDepth = refractionDepth,
                            rimIntensity = rimIntensity,
                        ),
                content = fallbackContent,
            )
        }
        Box(
            modifier =
                Modifier
                    .matchParentSize()
                    .then(if (!shaderRuns) Modifier.background(tint) else Modifier)
                    .drawBehind {
                        drawRect(
                            brush =
                                Brush.verticalGradient(
                                    0f to rimLightTop,
                                    0.42f to Color.Transparent,
                                    1f to Color.Transparent,
                                ),
                        )
                    },
        )
    }
}

/**
 * Reusable Liquid Glass panel powered by Kyant0's `drawBackdrop` optical lens pipeline.
 * Renders a refracted/blurred glass body behind crisp, unblurred foreground [content].
 */
@Composable
fun LiquidGlassPanel(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(22.dp),
    cornerRadius: Dp = 22.dp,
    config: LiquidGlassConfig = LocalLiquidGlassConfig.current,
    darkTheme: Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.5f,
    tintOverride: Color? = null,
    refractionDepth: Float = config.restingRefractionDepth,
    highlightIntensity: Float = 1f,
    backdropContent: (@Composable BoxScope.() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val backdropHost = LocalLiquidGlassBackdropHost.current
    Box(
        modifier =
            if (backdropHost != null) {
                val refractScale = (refractionDepth / 0.42f).coerceIn(0.45f, 1.65f)
                modifier.kyantLiquidGlass(
                    backdrop = backdropHost.backdrop,
                    shape = shape,
                    config = config,
                    darkTheme = darkTheme,
                    tintOverride = tintOverride,
                    refractionHeight = (12.dp * refractScale).coerceIn(6.dp, 26.dp),
                    refractionAmount = (22.dp * refractScale).coerceIn(10.dp, 46.dp),
                    depthEffect = true,
                    chromaticAberration = config.fullLiquidGlass,
                    highlightIntensity = if (config.outlines) highlightIntensity else 0f,
                )
            } else {
                modifier
                    .clip(shape)
                    .liquidGlassRim(
                        shape = shape,
                        config = config,
                        darkTheme = darkTheme,
                        intensity = highlightIntensity,
                    )
            },
    ) {
        if (backdropHost == null) {
            LiquidGlassSampledBackdrop(
                shape = shape,
                cornerRadius = cornerRadius,
                config = config,
                darkTheme = darkTheme,
                backdropHost = null,
                tintOverride = tintOverride,
                refractionDepth = refractionDepth,
                rimIntensity = if (config.outlines) highlightIntensity else 0f,
                modifier = Modifier.matchParentSize(),
                fallbackContent = backdropContent,
            )
        }
        content()
    }
}

/**
 * Calibrated translucent surface tint for separate-window overlays (native dialogs, dropdown popups,
 * modal bottom sheets) that cannot share the main window's [LayerBackdrop] directly.
 */
fun LiquidGlassConfig.overlayGlassColor(darkTheme: Boolean): Color =
    if (darkTheme) {
        val base = if (pureBlack) Color(0xFF0A0A0E) else Color(0xFF16161C)
        base.copy(alpha = (0.86f - clarityFraction * 0.14f).coerceIn(0.70f, 0.90f))
    } else {
        Color(0xFFFAFAFC).copy(alpha = (0.92f - clarityFraction * 0.10f).coerceIn(0.80f, 0.95f))
    }

/**
 * Mornye-inspired paint-only press & drag deformation (`mornye_glass_press.dart`):
 * - Fixed subtle swell (`min(shortestSide * 0.08, 4.dp)`) under pointer
 * - Anisotropic stretch along drag vector and orthogonal thinning
 * - Soft radial white specular light following pointer position
 * - Underdamped spring settle on release
 *
 * Uses [PointerEventPass.Initial] purely observationally so clicks, drags, and scrolls pass through.
 */
fun Modifier.liquidGlassPress(
    enabled: Boolean = true,
    maxSwellDp: Dp = 4.dp,
    maxLeanDp: Dp = 3.dp,
    highlightAlpha: Float = 0.18f,
    highlightShape: Shape? = null,
): Modifier {
    if (!enabled) return this
    return composed {
        val density = LocalDensity.current
        val scope = rememberCoroutineScope()
        val pressAnim = remember { Animatable(0f) }
        val dragXAnim = remember { Animatable(0f) }
        val dragYAnim = remember { Animatable(0f) }
        var pointerPos by remember { mutableStateOf(Offset.Unspecified) }
        var downPos by remember { mutableStateOf(Offset.Unspecified) }

        val maxSwellPx = with(density) { maxSwellDp.toPx() }
        val maxLeanPx = with(density) { maxLeanDp.toPx() }
        val dragNormPx = with(density) { 40.dp.toPx() }

        this
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val primary = event.changes.firstOrNull() ?: continue
                        if (primary.pressed && !primary.previousPressed) {
                            downPos = primary.position
                            pointerPos = primary.position
                            scope.launch {
                                pressAnim.animateTo(
                                    1f,
                                    animationSpec = spring(dampingRatio = 0.62f, stiffness = 520f),
                                )
                            }
                        } else if (primary.pressed && downPos != Offset.Unspecified) {
                            pointerPos = primary.position
                            val dx = ((primary.position.x - downPos.x) / dragNormPx).coerceIn(-1f, 1f)
                            val dy = ((primary.position.y - downPos.y) / dragNormPx).coerceIn(-1f, 1f)
                            scope.launch { dragXAnim.snapTo(dx) }
                            scope.launch { dragYAnim.snapTo(dy) }
                        } else if (!primary.pressed && primary.previousPressed) {
                            downPos = Offset.Unspecified
                            scope.launch {
                                pressAnim.animateTo(
                                    0f,
                                    animationSpec = spring(dampingRatio = 0.56f, stiffness = 380f),
                                )
                            }
                            scope.launch {
                                dragXAnim.animateTo(
                                    0f,
                                    animationSpec = spring(dampingRatio = 0.58f, stiffness = 360f),
                                )
                            }
                            scope.launch {
                                dragYAnim.animateTo(
                                    0f,
                                    animationSpec = spring(dampingRatio = 0.58f, stiffness = 360f),
                                )
                            }
                        }
                    }
                }
            }.graphicsLayer {
                val p = pressAnim.value
                if (p > 0.001f && size.width > 1f && size.height > 1f) {
                    val shortest = min(size.width, size.height)
                    val swell = min(shortest * 0.08f, maxSwellPx) * p
                    val leanX = dragXAnim.value
                    val leanY = dragYAnim.value
                    val baseScaleX = 1f + swell / size.width
                    val baseScaleY = 1f + swell / size.height
                    scaleX = baseScaleX + (abs(leanX) * 0.045f - abs(leanY) * 0.022f) * p
                    scaleY = baseScaleY + (abs(leanY) * 0.045f - abs(leanX) * 0.022f) * p
                    translationX = leanX * maxLeanPx * p
                    translationY = leanY * maxLeanPx * p
                }
            }.drawWithContent {
                drawContent()
                val p = pressAnim.value
                if (p > 0.01f && pointerPos != Offset.Unspecified) {
                    val radius = max(size.width, size.height) * 0.52f
                    val brush =
                        Brush.radialGradient(
                            colors =
                                listOf(
                                    Color.White.copy(alpha = highlightAlpha * p),
                                    Color.Transparent,
                                ),
                            center = pointerPos,
                            radius = radius.coerceAtLeast(1f),
                        )
                    if (highlightShape != null) {
                        val outline = highlightShape.createOutline(size, layoutDirection, this)
                        drawOutline(outline = outline, brush = brush)
                    } else {
                        drawRect(brush = brush)
                    }
                }
            }
    }
}

/**
 * Applies Mornye's `_MenuFlight` "pour-open" animation to a Liquid Glass menu or sheet:
 * height leads immediately while width trails slightly, settling with an underdamped spring
 * from [transformOrigin].
 */
@Composable
fun Modifier.liquidGlassPourMotion(
    progress: Float,
    transformOrigin: TransformOrigin = TransformOrigin(0.5f, 1f),
    verticalOffsetPx: Float = 44f,
): Modifier {
    val clamped = progress.coerceIn(0f, 1f)
    // Height leads; width trails by 0.08 fraction matching Mornye's _widthDelay.
    val widthTarget = ((clamped - 0.08f) / 0.92f).coerceIn(0f, 1f)
    val smoothWidth by animateFloatAsState(
        targetValue = widthTarget,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 460f),
        label = "liquidGlassPourWidth",
    )
    return this.graphicsLayer {
        this.transformOrigin = transformOrigin
        val sy = 0.24f + 0.76f * mornyeEase(clamped)
        val sx = 0.52f + 0.48f * mornyeEase(smoothWidth)
        scaleY = sy
        scaleX = sx
        translationY = (1f - mornyeEase(clamped)) * verticalOffsetPx
        alpha = (clamped * 1.45f).coerceIn(0f, 1f)
    }
}

private fun rgbToHsl(color: Color): FloatArray {
    val r = color.red.coerceIn(0f, 1f)
    val g = color.green.coerceIn(0f, 1f)
    val b = color.blue.coerceIn(0f, 1f)
    val maxC = max(r, max(g, b))
    val minC = min(r, min(g, b))
    val delta = maxC - minC
    val l = (maxC + minC) * 0.5f
    if (delta <= 1e-5f) return floatArrayOf(0f, 0f, l)
    val s = if (l > 0.5f) delta / (2f - maxC - minC) else delta / (maxC + minC)
    val h =
        when (maxC) {
            r -> ((g - b) / delta + (if (g < b) 6f else 0f)) * 60f
            g -> ((b - r) / delta + 2f) * 60f
            else -> ((r - g) / delta + 4f) * 60f
        }
    return floatArrayOf(h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
}

private fun hslToColor(
    hDeg: Float,
    s: Float,
    l: Float,
): Color {
    val h = ((hDeg % 360f) + 360f) % 360f
    val c = (1f - abs(2f * l - 1f)) * s
    val x = c * (1f - abs((h / 60f) % 2f - 1f))
    val m = l - c * 0.5f
    val (r1, g1, b1) =
        when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
    return Color(
        red = (r1 + m).coerceIn(0f, 1f),
        green = (g1 + m).coerceIn(0f, 1f),
        blue = (b1 + m).coerceIn(0f, 1f),
        alpha = 1f,
    )
}
