/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.liquid_glass_clarity_perf_note
import com.metrolist.shared.generated.resources.liquid_glass_preview_label
import com.metrolist.shared.settings.AppThemeStyle
import com.metrolist.shared.settings.LiquidGlassAccent
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.theme.LiquidGlassConfig
import com.metrolist.shared.ui.theme.liquidGlassBackdropEffect
import com.metrolist.shared.ui.theme.liquidGlassRim
import org.jetbrains.compose.resources.stringResource

/**
 * Live swatch preview for the Material vs Liquid Glass theme-style picker.
 */
@Composable
internal fun ThemeStylePreview(style: AppThemeStyle) {
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val shape = RoundedCornerShape(10.dp)
    if (style == AppThemeStyle.MATERIAL) {
        Box(
            modifier =
                Modifier
                    .size(width = 48.dp, height = 32.dp)
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(width = 28.dp, height = 14.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
            )
        }
    } else {
        val accent = MaterialTheme.colorScheme.primary
        Box(
            modifier =
                Modifier
                    .size(width = 48.dp, height = 32.dp)
                    .clip(shape)
                    .background(
                        Brush.linearGradient(
                            colors = listOf(accent, Color(0xFF277F94), Color(0xFFC69756)),
                        ),
                    ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(width = 32.dp, height = 16.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (darkTheme) Color.Black.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.55f),
                        ).border(
                            width = 0.8.dp,
                            brush =
                                Brush.linearGradient(
                                    colors = listOf(Color.White.copy(alpha = 0.7f), Color.White.copy(alpha = 0.1f)),
                                ),
                            shape = RoundedCornerShape(8.dp),
                        ),
            )
        }
    }
}

/**
 * Compact circular swatch preview for the Liquid Glass accent color picker.
 */
@Composable
internal fun LiquidGlassAccentPreview(accent: LiquidGlassAccent) {
    Box(
        modifier =
            Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(Color(accent.seedColor))
                .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape),
    )
}

/**
 * Live sample card mirroring Mornye's Appearance Glass Clarity preview,
 * running the platform AGSL shader/blur over a multi-stop backdrop gradient.
 */
@Composable
internal fun LiquidGlassSettingsPreview(
    config: LiquidGlassConfig,
    modifier: Modifier = Modifier,
) {
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val accentColor = Color(config.accent.seedColor)
    val rawColors = listOf(accentColor, Color(0xFF277F94), Color(0xFFC69756))
    val backdropColors =
        if (darkTheme) {
            rawColors
        } else {
            rawColors.map { lerp(Color.White, it, 0.4f) }
        }
    val backdropBrush = Brush.horizontalGradient(colors = backdropColors)
    val outerShape = RoundedCornerShape(20.dp)
    val pillShape = RoundedCornerShape(22.dp)
    val tint = config.bodyTintColor(darkTheme)
    val contentColor = if (darkTheme) Color.White else Color(0xFF121214)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(88.dp)
                    .clip(outerShape)
                    .background(backdropBrush),
            contentAlignment = Alignment.Center,
        ) {
            // Pill sits over the real backdrop; only the duplicate background layer receives the shader.
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp)
                        .height(52.dp)
                        .clip(pillShape)
                        .liquidGlassRim(
                            shape = pillShape,
                            config = config,
                            darkTheme = darkTheme,
                        ),
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .liquidGlassBackdropEffect(
                                blurRadius = config.blurRadiusDp,
                                tint = tint,
                                saturation = if (darkTheme) 1.28f else 1.12f,
                                bodyShade = config.bodyShade(darkTheme),
                                fullMotion = config.fullLiquidGlass,
                                chromaticAberration = if (config.fullLiquidGlass) 0.35f else 0.08f,
                                cornerRadius = 22.dp,
                                refractionDepth = config.restingRefractionDepth,
                                rimIntensity = if (config.outlines) 1f else 0f,
                            ).background(backdropBrush),
                )
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .background(tint),
                )
                Row(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = MetrolistIcons.Rounded.MusicNote,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = stringResource(Res.string.liquid_glass_preview_label),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = MetrolistIcons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
        if (config.enabled && config.clarityFraction >= 0.9f) {
            Text(
                text = stringResource(Res.string.liquid_glass_clarity_perf_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
