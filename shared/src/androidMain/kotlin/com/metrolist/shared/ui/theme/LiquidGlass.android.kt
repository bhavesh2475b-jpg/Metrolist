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
): Modifier {
    val radiusPx = with(LocalDensity.current) { blurRadius.toPx().coerceAtLeast(0.5f) }
    return when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
            liquidGlassAgslTiramisu(
                radiusPx = radiusPx,
                tint = tint,
                saturation = saturation,
                bodyShade = bodyShade,
                chromaticAberration = if (fullMotion) chromaticAberration else 0f,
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
        renderEffect =
            RenderEffect
                .createRuntimeShaderEffect(shader, "uBackdrop")
                .asComposeRenderEffect()
    }
}

/**
 * AGSL port of Mornye's `mornye_motion_glass.frag`:
 * - 9-tap staggered two-axis blur to soften high-contrast edges
 * - Subtle edge chromatic dispersion when Full Liquid Glass is enabled
 * - Tint alpha compositing, saturation shaping, and quadratic luma-based body darkening
 */
private const val MORNYE_LIQUID_GLASS_AGSL = """
uniform shader uBackdrop;
uniform float2 uSize;
uniform float uRadius;
uniform float4 uTint;
uniform float uSaturation;
uniform float uBodyShade;
uniform float uChromatic;

half4 sampleClamped(float2 p) {
    return uBackdrop.eval(clamp(p, float2(0.0), max(uSize - float2(1.0), float2(0.0))));
}

half4 main(float2 fragCoord) {
    float2 across = uRadius * float2(0.92388, 0.38268);
    float2 down = uRadius * float2(-0.38268, 0.92388);
    half4 blurred = 0.20 * sampleClamped(fragCoord)
        + 0.12 * (sampleClamped(fragCoord + across) + sampleClamped(fragCoord - across)
            + sampleClamped(fragCoord + down) + sampleClamped(fragCoord - down))
        + 0.08 * (sampleClamped(fragCoord + across + down)
            + sampleClamped(fragCoord - across - down)
            + sampleClamped(fragCoord + across - down)
            + sampleClamped(fragCoord - across + down));

    if (uChromatic > 0.001) {
        float2 uv = fragCoord / max(uSize, float2(1.0));
        float2 edge = (uv - float2(0.5)) * 2.0;
        float edgeWeight = dot(edge, edge);
        float2 shift = edge * uChromatic * edgeWeight * 3.5;
        half rSample = sampleClamped(fragCoord + shift).r;
        half bSample = sampleClamped(fragCoord - shift).b;
        blurred.r = mix(blurred.r, rSample, 0.32);
        blurred.b = mix(blurred.b, bSample, 0.32);
    }

    float alpha = uTint.a + float(blurred.a) * (1.0 - uTint.a);
    float3 body = (uTint.rgb * uTint.a + float3(blurred.rgb) * (1.0 - uTint.a))
        / max(alpha, 0.0001);
    const float3 lumaWeights = float3(0.2126, 0.7152, 0.0722);
    float luma = dot(body, lumaWeights);
    body = clamp(mix(float3(luma), body, uSaturation), 0.0, 1.0);
    luma = dot(body, lumaWeights);
    body *= 1.0 - uBodyShade * luma * luma;
    return half4(half3(body * alpha), half(alpha));
}
"""
