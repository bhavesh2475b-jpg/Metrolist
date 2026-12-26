/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.automix

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.shared.automix.AutomixLiveState
import com.metrolist.shared.automix.AutomixTempoSource
import com.metrolist.shared.automix.AutomixTransitionPhase
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.automix_band_high
import com.metrolist.shared.generated.resources.automix_band_low
import com.metrolist.shared.generated.resources.automix_band_mid
import com.metrolist.shared.generated.resources.automix_bar_progress
import com.metrolist.shared.generated.resources.automix_bpm_pending
import com.metrolist.shared.generated.resources.automix_bpm_value
import com.metrolist.shared.generated.resources.automix_phase_analyzing
import com.metrolist.shared.generated.resources.automix_phase_bass_swap
import com.metrolist.shared.generated.resources.automix_phase_completed
import com.metrolist.shared.generated.resources.automix_phase_fallback
import com.metrolist.shared.generated.resources.automix_phase_pre_blend
import com.metrolist.shared.generated.resources.automix_phase_tempo_release
import com.metrolist.shared.generated.resources.automix_phase_vocal_handoff
import com.metrolist.shared.generated.resources.automix_rate_value
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * Compact live transition banner displayed on the Now Playing screen during an active Automix blend.
 * Tapping opens the detailed [AutomixAnalysisSheet].
 */
@Composable
fun AutomixTransitionOverlay(
    state: AutomixLiveState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = state.isActive && state.report != null,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        val report = state.report ?: return@AnimatedVisibility
        val phaseColor =
            when (state.phase) {
                AutomixTransitionPhase.FALLBACK -> MaterialTheme.colorScheme.error
                AutomixTransitionPhase.BASS_SWAP -> MaterialTheme.colorScheme.tertiary
                AutomixTransitionPhase.VOCAL_HANDOFF -> MaterialTheme.colorScheme.secondary
                AutomixTransitionPhase.TEMPO_RELEASE -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.primary
            }
        val outgoingColor = MaterialTheme.colorScheme.primary
        val incomingColor = MaterialTheme.colorScheme.tertiary
        val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)

        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .clickable(onClick = onClick),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f),
            tonalElevation = 4.dp,
            shape = RoundedCornerShape(18.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(phaseColor),
                        )
                        Text(
                            text = automixPhaseLabel(state.phase),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = phaseColor,
                            maxLines = 1,
                        )
                        val barText =
                            stringResource(
                                Res.string.automix_bar_progress,
                                formatTenths(state.currentBar.toDouble()),
                                state.totalBars,
                            )
                        Text(
                            text = barText,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text =
                                stringResource(
                                    Res.string.automix_rate_value,
                                    formatHundredths(state.currentPlaybackRate.toDouble()),
                                ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Icon(
                            imageVector = MetrolistIcons.Outlined.AutoAwesome,
                            contentDescription = null,
                            tint = phaseColor,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                // Track handoff + BPM line.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val outTitle = state.outgoingSong?.title ?: report.outgoingTitle
                    val inTitle = state.incomingSong?.title ?: report.incomingTitle
                    Text(
                        text = "$outTitle  →  $inTitle",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    val outBpmText =
                        if (report.outgoingTempoSource != AutomixTempoSource.PENDING && report.outgoingEstimatedBpm > 0.0) {
                            stringResource(Res.string.automix_bpm_value, formatWhole(report.outgoingEstimatedBpm))
                        } else {
                            stringResource(Res.string.automix_bpm_pending)
                        }
                    val inBpmText =
                        if (report.incomingTempoSource != AutomixTempoSource.PENDING && report.incomingEstimatedBpm > 0.0) {
                            stringResource(Res.string.automix_bpm_value, formatWhole(report.incomingEstimatedBpm))
                        } else {
                            stringResource(Res.string.automix_bpm_pending)
                        }
                    val keySuffix =
                        if (report.keyAnalysisEnabled &&
                            report.outgoingKeyCamelot.isNotBlank() &&
                            report.incomingKeyCamelot.isNotBlank()
                        ) {
                            " · ${report.outgoingKeyCamelot} → ${report.incomingKeyCamelot}"
                        } else {
                            ""
                        }
                    Text(
                        text = "$outBpmText → $inBpmText$keySuffix",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }

                // Bar progress rail with cue marker tick.
                val cueFraction = (report.incomingCueBar / state.totalBars.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                Canvas(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp),
                ) {
                    drawRoundRect(
                        color = trackColor,
                        size = size,
                        cornerRadius = CornerRadius(size.height / 2f),
                    )
                    val filledW = size.width * state.progress.coerceIn(0f, 1f)
                    if (filledW > 0f) {
                        drawRoundRect(
                            color = phaseColor,
                            size = Size(filledW, size.height),
                            cornerRadius = CornerRadius(size.height / 2f),
                        )
                    }
                    val cueX = size.width * cueFraction
                    drawLine(
                        color = Color.White.copy(alpha = 0.85f),
                        start = Offset(cueX, -1.dp.toPx()),
                        end = Offset(cueX, size.height + 1.dp.toPx()),
                        strokeWidth = 2.dp.toPx(),
                    )
                }

                // Compact 3-band outgoing vs incoming stem meters.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MiniBandMeter(
                        label = stringResource(Res.string.automix_band_low),
                        outgoing = state.bandGains.outgoingLow,
                        incoming = state.bandGains.incomingLow,
                        outgoingColor = outgoingColor,
                        incomingColor = incomingColor,
                        trackColor = trackColor,
                        modifier = Modifier.weight(1f),
                    )
                    MiniBandMeter(
                        label = stringResource(Res.string.automix_band_mid),
                        outgoing = state.bandGains.outgoingMid,
                        incoming = state.bandGains.incomingMid,
                        outgoingColor = outgoingColor,
                        incomingColor = incomingColor,
                        trackColor = trackColor,
                        modifier = Modifier.weight(1f),
                    )
                    MiniBandMeter(
                        label = stringResource(Res.string.automix_band_high),
                        outgoing = state.bandGains.outgoingHigh,
                        incoming = state.bandGains.incomingHigh,
                        outgoingColor = outgoingColor,
                        incomingColor = incomingColor,
                        trackColor = trackColor,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniBandMeter(
    label: String,
    outgoing: Float,
    incoming: Float,
    outgoingColor: Color,
    incomingColor: Color,
    trackColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Canvas(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(6.dp),
        ) {
            val halfH = (size.height - 1.dp.toPx()) / 2f
            drawRoundRect(color = trackColor, size = Size(size.width, halfH), cornerRadius = CornerRadius(halfH))
            drawRoundRect(
                color = outgoingColor,
                size = Size(size.width * outgoing.coerceIn(0f, 1f), halfH),
                cornerRadius = CornerRadius(halfH),
            )
            val secondY = halfH + 1.dp.toPx()
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(0f, secondY),
                size = Size(size.width, halfH),
                cornerRadius = CornerRadius(halfH),
            )
            drawRoundRect(
                color = incomingColor,
                topLeft = Offset(0f, secondY),
                size = Size(size.width * incoming.coerceIn(0f, 1f), halfH),
                cornerRadius = CornerRadius(halfH),
            )
        }
    }
}

@Composable
internal fun automixPhaseLabel(phase: AutomixTransitionPhase): String =
    when (phase) {
        AutomixTransitionPhase.IDLE, AutomixTransitionPhase.ANALYZING -> stringResource(Res.string.automix_phase_analyzing)
        AutomixTransitionPhase.PRE_BLEND -> stringResource(Res.string.automix_phase_pre_blend)
        AutomixTransitionPhase.BASS_SWAP -> stringResource(Res.string.automix_phase_bass_swap)
        AutomixTransitionPhase.VOCAL_HANDOFF -> stringResource(Res.string.automix_phase_vocal_handoff)
        AutomixTransitionPhase.TEMPO_RELEASE -> stringResource(Res.string.automix_phase_tempo_release)
        AutomixTransitionPhase.COMPLETED -> stringResource(Res.string.automix_phase_completed)
        AutomixTransitionPhase.FALLBACK -> stringResource(Res.string.automix_phase_fallback)
    }

internal fun formatWhole(value: Double): String = if (value.isFinite()) value.roundToInt().toString() else "0"

internal fun formatTenths(value: Double): String {
    if (!value.isFinite()) return "0.0"
    val scaled = (value * 10.0).roundToInt()
    val sign = if (scaled < 0) "-" else ""
    val absVal = if (scaled < 0) -scaled else scaled
    return "$sign${absVal / 10}.${absVal % 10}"
}

internal fun formatHundredths(value: Double): String {
    if (!value.isFinite()) return "0.00"
    val scaled = (value * 100.0).roundToInt()
    val sign = if (scaled < 0) "-" else ""
    val absVal = if (scaled < 0) -scaled else scaled
    val frac = (absVal % 100).toString().padStart(2, '0')
    return "$sign${absVal / 100}.$frac"
}
