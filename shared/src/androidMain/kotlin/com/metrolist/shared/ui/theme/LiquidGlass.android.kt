/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.theme

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp

internal actual val liquidGlassShaderAppliesTint: Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

@Composable
actual fun Modifier.liquidGlassBackdropEffect(
    blurRadius: Dp,
    tint: Color,
    saturation: Float,
    bodyShade: Float,
    fullMotion: Boolean,
    chromaticAberration: Float,
    cornerRadius: Dp,
    refractionDepth: Float,
    rimIntensity: Float,
): Modifier {
    val density = LocalDensity.current
    val radiusPx = with(density) { blurRadius.toPx().coerceAtLeast(0.5f) }
    val cornerRadiusPx = with(density) { cornerRadius.toPx().coerceAtLeast(0f) }
    return when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
            liquidGlassAgslTiramisu(
                radiusPx = radiusPx,
                tint = tint,
                saturation = saturation,
                bodyShade = bodyShade,
                chromaticAberration = if (fullMotion) chromaticAberration else chromaticAberration * 0.55f,
                cornerRadiusPx = cornerRadiusPx,
                refractionDepth = if (fullMotion) refractionDepth else refractionDepth * 0.65f,
                rimIntensity = rimIntensity,
            )
        }

        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            liquidGlassBlurSnowCone(radiusPx)
        }

        else -> {
            this
        }
    }
}

@RequiresApi(Build.VERSION_CODES.S)
@Composable
private fun Modifier.liquidGlassBlurSnowCone(radiusPx: Float): Modifier =
    this.graphicsLayer {
        renderEffect =
            RenderEffect
                .createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
                .asComposeRenderEffect()
    }

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun Modifier.liquidGlassAgslTiramisu(
    radiusPx: Float,
    tint: Color,
    saturation: Float,
    bodyShade: Float,
    chromaticAberration: Float,
    cornerRadiusPx: Float,
    refractionDepth: Float,
    rimIntensity: Float,
): Modifier {
    val shader = remember { runCatching { RuntimeShader(MORNYE_LIQUID_GLASS_AGSL) }.getOrNull() }
        ?: return liquidGlassBlurSnowCone(radiusPx)
    return this.graphicsLayer {
        val w = size.width
        val h = size.height
        if (w <= 1f || h <= 1f) return@graphicsLayer
        shader.setFloatUniform("uSize", w, h)
        shader.setFloatUniform("uTint", tint.red, tint.green, tint.blue, tint.alpha)
        shader.setFloatUniform("uSaturation", saturation)
        shader.setFloatUniform("uBodyShade", bodyShade)
        shader.setFloatUniform("uChromatic", chromaticAberration)
        shader.setFloatUniform("uCornerRadius", cornerRadiusPx.coerceAtMost(minOf(w, h) * 0.5f))
        shader.setFloatUniform("uRefractionDepth", refractionDepth)
        shader.setFloatUniform("uRimIntensity", rimIntensity)
        // Pass 1: smooth hardware Gaussian blur (eliminates sparse-tap ghosting/double images).
        val blurEffect = RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
        // Pass 2: convex squircle Snell refraction, edge dispersion, tint, luma shade, Fresnel rim.
        val refractEffect = RenderEffect.createRuntimeShaderEffect(shader, "uBackdrop")
        renderEffect =
            RenderEffect
                .createChainEffect(refractEffect, blurEffect)
                .asComposeRenderEffect()
    }
}

/**
 * 2-pass AGSL refraction shader (applied after a hardware Gaussian blur RenderEffect):
 * - Rounded-rect SDF convex lens profile: h = sqrt(1 - t^2) bevel height curve
 * - Smooth Snell's-law inward UV refraction along bevel normal + subtle center magnification
 * - Edge-only R/B chromatic dispersion weighted by bevel curvature
 * - Calibrated optical tint, saturation shaping, and quadratic luma-based body darkening
 * - Directional Fresnel specular catchlight & subtle bottom-right rim bounce/shade
 */
private const val MORNYE_LIQUID_GLASS_AGSL = """
uniform shader uBackdrop;
uniform float2 uSize;
uniform float4 uTint;
uniform float uSaturation;
uniform float uBodyShade;
uniform float uChromatic;
uniform float uCornerRadius;
uniform float uRefractionDepth;
uniform float uRimIntensity;

float roundedRectSdf(float2 p, float2 halfSize, float r) {
    float2 q = abs(p) - (halfSize - float2(r));
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}

float2 roundedRectNormal(float2 p, float2 halfSize, float r) {
    const float eps = 1.5;
    float dx = roundedRectSdf(p + float2(eps, 0.0), halfSize, r)
        - roundedRectSdf(p - float2(eps, 0.0), halfSize, r);
    float dy = roundedRectSdf(p + float2(0.0, eps), halfSize, r)
        - roundedRectSdf(p - float2(0.0, eps), halfSize, r);
    float len = max(length(float2(dx, dy)), 0.0001);
    return float2(dx, dy) / len;
}

half4 sampleClamped(float2 p) {
    return uBackdrop.eval(clamp(p, float2(0.0), max(uSize - float2(1.0), float2(0.0))));
}

half4 main(float2 fragCoord) {
    float2 halfSize = max(uSize * 0.5, float2(1.0));
    float2 p = fragCoord - halfSize;
    float sdf = roundedRectSdf(p, halfSize, uCornerRadius);

    // Bevel width scales with the shorter edge so pills, orbs, and sheets all look thick & optical.
    float bevelWidth = clamp(min(halfSize.x, halfSize.y) * 0.62, 16.0, 56.0);
    float t = clamp(1.0 - max(-sdf, 0.0) / bevelWidth, 0.0, 1.0);
    // Circular convex lens slope: gentle inside the flat body, sharply curved near the rim.
    float h = sqrt(max(0.0, 1.0 - t * t));
    float lensSlope = clamp(t / max(h, 0.28), 0.0, 2.8);
    float bevelCurve = t * t * (0.45 + 0.55 * lensSlope * 0.45);

    float2 normal = roundedRectNormal(p, halfSize, uCornerRadius);
    // Inward Snell-style displacement + subtle optical magnification across the glass center.
    float2 refractOffset = -normal * bevelCurve * uRefractionDepth * 34.0;
    float2 magnifyOffset = -p * (0.018 * uRefractionDepth);
    float2 sampleCoord = fragCoord + refractOffset + magnifyOffset;

    half4 backdrop = sampleClamped(sampleCoord);

    // Subtle R/B chromatic dispersion strictly along the curved bevel rim.
    if (uChromatic > 0.001 && t > 0.05) {
        float edgeWeight = smoothstep(0.05, 1.0, t);
        float2 shift = normal * uChromatic * edgeWeight * 6.5;
        half rSample = sampleClamped(sampleCoord + shift).r;
        half bSample = sampleClamped(sampleCoord - shift).b;
        backdrop.r = mix(backdrop.r, rSample, 0.55);
        backdrop.b = mix(backdrop.b, bSample, 0.55);
    }

    // Subtle internal light bloom near the curved bevel edge.
    float internalGlow = smoothstep(0.45, 1.0, t) * (1.0 - smoothstep(0.96, 1.0, t)) * 0.06;

    float alpha = uTint.a + float(backdrop.a) * (1.0 - uTint.a);
    float3 body = (uTint.rgb * uTint.a + float3(backdrop.rgb) * (1.0 - uTint.a))
        / max(alpha, 0.0001);

    const float3 lumaWeights = float3(0.2126, 0.7152, 0.0722);
    float luma = dot(body, lumaWeights);
    body = clamp(mix(float3(luma), body, uSaturation), 0.0, 1.0);
    luma = dot(body, lumaWeights);
    body *= 1.0 - uBodyShade * luma * luma;
    body += float3(internalGlow);

    // Directional Fresnel specular highlight (key top-left, soft bounce bottom-right).
    if (uRimIntensity > 0.001) {
        float rimBand = smoothstep(3.0, 0.0, abs(sdf + 1.0));
        float keyLight = clamp(dot(normal, float2(-0.7071, -0.7071)), 0.0, 1.0);
        float bounceLight = clamp(dot(normal, float2(0.7071, 0.7071)), 0.0, 1.0);
        float edgeFresnel = (t * t * t) * 0.08 * uRimIntensity;
        body += float3(1.0) * (rimBand * keyLight * 0.30 * uRimIntensity + edgeFresnel * keyLight);
        body += float3(1.0) * (rimBand * bounceLight * 0.11 * uRimIntensity);
        body -= float3(0.10) * rimBand * (1.0 - max(keyLight, bounceLight)) * uRimIntensity;
    }

    body = clamp(body, 0.0, 1.0);
    return half4(half3(body * alpha), half(alpha));
}
"""
