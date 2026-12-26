/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.metrolist.shared.settings.AppThemeStyle
import com.metrolist.shared.settings.LiquidGlassAccent
import com.metrolist.shared.settings.Settings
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

    /** Blur radius calibrated from [clarity] (clearer glass uses sharper refraction). */
    val blurRadiusDp: Dp
        get() = (18f - clarityFraction * 10f).coerceIn(6f, 20f).dp

    /** Body tint alpha scaled inversely with [clarity] so tinted glass stays legible. */
    fun bodyTintAlpha(darkTheme: Boolean): Float =
        if (darkTheme) {
            (0.46f - clarityFraction * 0.30f).coerceIn(0.14f, 0.52f)
        } else {
            (0.72f - clarityFraction * 0.36f).coerceIn(0.32f, 0.78f)
        }

    fun bodyTintColor(darkTheme: Boolean): Color {
        val base =
            if (darkTheme) {
                if (pureBlack) Color(0xFF0A0A0C) else Color(0xFF1C1C1E)
            } else {
                Color(0xFFFFFFFF)
            }
        return base.copy(alpha = bodyTintAlpha(darkTheme))
    }

    /** Quadratic luma-based body darkening matching Mornye's mornye_motion_glass.frag. */
    fun bodyShade(darkTheme: Boolean): Float = if (darkTheme) 0.55f else 0.08f

    companion object {
        const val DEFAULT_CLARITY = 0.75f
        const val DEFAULT_LYRICS_BLUR = 1.0f
    }
}

val LocalLiquidGlassConfig = compositionLocalOf { LiquidGlassConfig() }

/** Optional cached backdrop layer recorded behind floating glass controls (keeps foreground crisp). */
val LocalLiquidGlassBackdropLayer = compositionLocalOf<GraphicsLayer?> { null }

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

/**
 * 12-stop smoothstep gradient from [from] to [to] between [start] and [end].
 */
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

/**
 * Specular rim border matching Mornye's `rimLight` / `rimShade` glass edge treatment.
 */
fun Modifier.liquidGlassRim(
    shape: Shape,
    config: LiquidGlassConfig,
    darkTheme: Boolean,
    intensity: Float = 1f,
): Modifier {
    if (!config.enabled || !config.outlines || intensity <= 0f) return this
    val rimLight =
        if (darkTheme) {
            Color.White.copy(alpha = (0.34f * intensity).coerceIn(0f, 0.6f))
        } else {
            Color.White.copy(alpha = (0.78f * intensity).coerceIn(0f, 0.9f))
        }
    val rimMid =
        if (darkTheme) {
            Color.White.copy(alpha = (0.08f * intensity).coerceIn(0f, 0.3f))
        } else {
            Color.Black.copy(alpha = (0.06f * intensity).coerceIn(0f, 0.25f))
        }
    val rimShade =
        if (darkTheme) {
            Color.Black.copy(alpha = (0.28f * intensity).coerceIn(0f, 0.5f))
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
 * On Android API 33+, runs Mornye-inspired AGSL fragment shader (9-tap staggered blur, saturation,
 * quadratic luma body shade, and optional chromatic rim dispersion when [fullMotion] is true).
 */
@Composable
expect fun Modifier.liquidGlassBackdropEffect(
    blurRadius: Dp,
    tint: Color,
    saturation: Float,
    bodyShade: Float,
    fullMotion: Boolean,
    chromaticAberration: Float,
): Modifier

/**
 * Reusable Mornye-style Liquid Glass panel. Renders a blurred tinted glass body (and specular rim
 * when enabled) behind crisp, unblurred foreground [content].
 */
@Composable
fun LiquidGlassPanel(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(22.dp),
    config: LiquidGlassConfig = LocalLiquidGlassConfig.current,
    darkTheme: Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.5f,
    tintOverride: Color? = null,
    highlightIntensity: Float = 1f,
    content: @Composable BoxScope.() -> Unit,
) {
    val tint = tintOverride ?: config.bodyTintColor(darkTheme)
    val rimLightTop =
        if (darkTheme) {
            Color.White.copy(alpha = 0.10f * (0.5f + 0.5f * config.clarityFraction))
        } else {
            Color.White.copy(alpha = 0.32f * (0.5f + 0.5f * config.clarityFraction))
        }
    Box(
        modifier =
            modifier
                .clip(shape)
                .liquidGlassRim(
                    shape = shape,
                    config = config,
                    darkTheme = darkTheme,
                    intensity = highlightIntensity,
                ),
    ) {
        Box(
            modifier =
                Modifier
                    .matchParentSize()
                    .background(tint)
                    .drawBehind {
                        drawRect(
                            brush =
                                Brush.verticalGradient(
                                    colors = listOf(rimLightTop, Color.Transparent),
                                ),
                        )
                    },
        )
        content()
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
    val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
    val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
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
