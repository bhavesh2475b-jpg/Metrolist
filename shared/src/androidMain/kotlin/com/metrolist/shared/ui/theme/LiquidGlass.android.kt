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
                chromaticAberration = if (fullMotion) chromaticAberration else chromaticAberration * 0.35f,
                cornerRadiusPx = cornerRadiusPx,
                refractionDepth = if (fullMotion) refractionDepth else refractionDepth * 0.35f,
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
        shader.setFloatUniform("uRadius", radiusPx)
        shader.setFloatUniform("uTint", tint.red, tint.green, tint.blue, tint.alpha)
        shader.setFloatUniform("uSaturation", saturation)
        shader.setFloatUniform("uBodyShade", bodyShade)
        shader.setFloatUniform("uChromatic", chromaticAberration)
        shader.setFloatUniform("uCornerRadius", cornerRadiusPx.coerceAtMost(minOf(w, h) * 0.5f))
        shader.setFloatUniform("uRefractionDepth", refractionDepth)
        shader.setFloatUniform("uRimIntensity", rimIntensity)
        renderEffect =
            RenderEffect
                .createRuntimeShaderEffect(shader, "uBackdrop")
                .asComposeRenderEffect()
    }
}

/**
 * AGSL shader matching Mornye's `mornye_motion_glass.frag` + `liquid_glass_widgets` lens optics:
 * - Rounded-rect SDF bevel normal & inward UV refraction near the rim (IOR ~ 1.24 feel)
 * - 9-tap staggered two-axis blur to soften artwork & text edges behind the glass
 * - Chromatic R/B dispersion weighted by bevel curvature
 * - Saturation shaping & quadratic luma-based body darkening (keeps white labels crisp)
 * - Directional Fresnel-like specular rim catchlight / shade
 */
private const val MORNYE_LIQUID_GLASS_AGSL = """
uniform shader uBackdrop;
uniform float2 uSize;
uniform float uRadius;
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

half4 blurTap(float2 coord, float radius) {
    float2 across = radius * float2(0.92388, 0.38268);
    float2 down = radius * float2(-0.38268, 0.92388);
    return 0.20 * sampleClamped(coord)
        + 0.12 * (sampleClamped(coord + across) + sampleClamped(coord - across)
            + sampleClamped(coord + down) + sampleClamped(coord - down))
        + 0.08 * (sampleClamped(coord + across + down)
            + sampleClamped(coord - across - down)
            + sampleClamped(coord + across - down)
            + sampleClamped(coord - across + down));
}

half4 main(float2 fragCoord) {
    float2 halfSize = max(uSize * 0.5, float2(1.0));
    float2 p = fragCoord - halfSize;
    float sdf = roundedRectSdf(p, halfSize, uCornerRadius);
    float bevelWidth = clamp(min(halfSize.x, halfSize.y) * 0.55, 14.0, 44.0);
    float bevelFactor = clamp(1.0 - max(-sdf, 0.0) / bevelWidth, 0.0, 1.0);
    float bevelCurve = bevelFactor * bevelFactor;

    float2 normal = roundedRectNormal(p, halfSize, uCornerRadius);
    float2 refractOffset = -normal * bevelCurve * uRefractionDepth * 26.0;
    float2 sampleCoord = fragCoord + refractOffset;

    half4 blurred = blurTap(sampleCoord, uRadius);

    if (uChromatic > 0.001 && bevelCurve > 0.01) {
        float2 shift = normal * uChromatic * bevelCurve * 5.0;
        half rSample = sampleClamped(sampleCoord + shift).r;
        half bSample = sampleClamped(sampleCoord - shift).b;
        blurred.r = mix(blurred.r, rSample, 0.42);
        blurred.b = mix(blurred.b, bSample, 0.42);
    }

    float alpha = uTint.a + float(blurred.a) * (1.0 - uTint.a);
    float3 body = (uTint.rgb * uTint.a + float3(blurred.rgb) * (1.0 - uTint.a))
        / max(alpha, 0.0001);
    const float3 lumaWeights = float3(0.2126, 0.7152, 0.0722);
    float luma = dot(body, lumaWeights);
    body = clamp(mix(float3(luma), body, uSaturation), 0.0, 1.0);
    luma = dot(body, lumaWeights);
    body *= 1.0 - uBodyShade * luma * luma;

    if (uRimIntensity > 0.001) {
        float rimBand = smoothstep(3.2, 0.0, abs(sdf + 1.0));
        float lightDir = clamp(dot(normal, float2(-0.7071, -0.7071)), 0.0, 1.0);
        float shadeDir = clamp(dot(normal, float2(0.7071, 0.7071)), 0.0, 1.0);
        body += float3(1.0) * rimBand * lightDir * 0.24 * uRimIntensity;
        body -= float3(0.18) * rimBand * shadeDir * uRimIntensity;
    }

    body = clamp(body, 0.0, 1.0);
    return half4(half3(body * alpha), half(alpha));
}
"""
