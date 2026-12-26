/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.automix

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.shared.automix.AutomixAnalysisReport
import com.metrolist.shared.automix.AutomixAnalysisStatus
import com.metrolist.shared.automix.AutomixCueSource
import com.metrolist.shared.automix.AutomixDrumGridQa
import com.metrolist.shared.automix.AutomixEngine
import com.metrolist.shared.automix.AutomixKeyCompatibility
import com.metrolist.shared.automix.AutomixLiveState
import com.metrolist.shared.automix.AutomixReportJson
import com.metrolist.shared.automix.AutomixTempoSource
import com.metrolist.shared.automix.AutomixTransitionMode
import com.metrolist.shared.automix.automixPreviewGainAt
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.automix_analysis_title
import com.metrolist.shared.generated.resources.automix_bars_auto_value
import com.metrolist.shared.generated.resources.automix_bars_reason_build
import com.metrolist.shared.generated.resources.automix_bars_reason_club
import com.metrolist.shared.generated.resources.automix_bars_reason_extended
import com.metrolist.shared.generated.resources.automix_bars_reason_groove
import com.metrolist.shared.generated.resources.automix_bars_reason_phrase
import com.metrolist.shared.generated.resources.automix_bars_reason_short_cut
import com.metrolist.shared.generated.resources.automix_bars_reason_track_cap
import com.metrolist.shared.generated.resources.automix_bars_reason_vocal
import com.metrolist.shared.generated.resources.automix_bars_reason_wash
import com.metrolist.shared.generated.resources.automix_bars_value
import com.metrolist.shared.generated.resources.automix_bpm_pending
import com.metrolist.shared.generated.resources.automix_bpm_value
import com.metrolist.shared.generated.resources.automix_bpm_with_raw
import com.metrolist.shared.generated.resources.automix_card_drum_qa
import com.metrolist.shared.generated.resources.automix_card_tempo
import com.metrolist.shared.generated.resources.automix_card_timeline
import com.metrolist.shared.generated.resources.automix_card_vocals
import com.metrolist.shared.generated.resources.automix_copy_json
import com.metrolist.shared.generated.resources.automix_cue_fallback
import com.metrolist.shared.generated.resources.automix_cue_structural
import com.metrolist.shared.generated.resources.automix_fallback_drum_drift
import com.metrolist.shared.generated.resources.automix_fallback_tempo_spread
import com.metrolist.shared.generated.resources.automix_key_clash
import com.metrolist.shared.generated.resources.automix_key_energy_shift
import com.metrolist.shared.generated.resources.automix_key_harmonic
import com.metrolist.shared.generated.resources.automix_key_off
import com.metrolist.shared.generated.resources.automix_key_pending
import com.metrolist.shared.generated.resources.automix_key_perfect
import com.metrolist.shared.generated.resources.automix_key_relative
import com.metrolist.shared.generated.resources.automix_key_unknown
import com.metrolist.shared.generated.resources.automix_label_attacks
import com.metrolist.shared.generated.resources.automix_label_confidence
import com.metrolist.shared.generated.resources.automix_label_cue_source
import com.metrolist.shared.generated.resources.automix_label_cue_sync_vocal
import com.metrolist.shared.generated.resources.automix_label_incoming
import com.metrolist.shared.generated.resources.automix_label_key
import com.metrolist.shared.generated.resources.automix_label_key_match
import com.metrolist.shared.generated.resources.automix_label_line_gain
import com.metrolist.shared.generated.resources.automix_label_matched_bpm
import com.metrolist.shared.generated.resources.automix_label_measured_bpm
import com.metrolist.shared.generated.resources.automix_label_median_phase
import com.metrolist.shared.generated.resources.automix_label_monotonic
import com.metrolist.shared.generated.resources.automix_label_no
import com.metrolist.shared.generated.resources.automix_label_outgoing
import com.metrolist.shared.generated.resources.automix_label_p90_phase
import com.metrolist.shared.generated.resources.automix_label_passed
import com.metrolist.shared.generated.resources.automix_label_rejected
import com.metrolist.shared.generated.resources.automix_label_release
import com.metrolist.shared.generated.resources.automix_label_reveal_lead
import com.metrolist.shared.generated.resources.automix_label_selected_style
import com.metrolist.shared.generated.resources.automix_label_stretch_rate
import com.metrolist.shared.generated.resources.automix_label_transition_length
import com.metrolist.shared.generated.resources.automix_label_vocal_handoff_bar
import com.metrolist.shared.generated.resources.automix_label_vocal_rise
import com.metrolist.shared.generated.resources.automix_label_yes
import com.metrolist.shared.generated.resources.automix_legend_cue
import com.metrolist.shared.generated.resources.automix_legend_in
import com.metrolist.shared.generated.resources.automix_legend_out
import com.metrolist.shared.generated.resources.automix_legend_vocal
import com.metrolist.shared.generated.resources.automix_mode_auto
import com.metrolist.shared.generated.resources.automix_mode_club_bass_swap
import com.metrolist.shared.generated.resources.automix_mode_doppler_pass
import com.metrolist.shared.generated.resources.automix_mode_downlifter
import com.metrolist.shared.generated.resources.automix_mode_drop_cut
import com.metrolist.shared.generated.resources.automix_mode_dub_throw
import com.metrolist.shared.generated.resources.automix_mode_echo_out
import com.metrolist.shared.generated.resources.automix_mode_fade_to_far
import com.metrolist.shared.generated.resources.automix_mode_filter_sweep
import com.metrolist.shared.generated.resources.automix_mode_harmonic_glide
import com.metrolist.shared.generated.resources.automix_mode_hype_loop_roll
import com.metrolist.shared.generated.resources.automix_mode_loop_mix
import com.metrolist.shared.generated.resources.automix_mode_loop_roll
import com.metrolist.shared.generated.resources.automix_mode_phrase_cut
import com.metrolist.shared.generated.resources.automix_mode_reverb_wash
import com.metrolist.shared.generated.resources.automix_mode_rewind_wash
import com.metrolist.shared.generated.resources.automix_mode_smooth_blend
import com.metrolist.shared.generated.resources.automix_mode_stem_aware
import com.metrolist.shared.generated.resources.automix_mode_thunder_drop
import com.metrolist.shared.generated.resources.automix_mode_vinyl_backspin
import com.metrolist.shared.generated.resources.automix_mode_vocal_handoff
import com.metrolist.shared.generated.resources.automix_no_pair
import com.metrolist.shared.generated.resources.automix_note_dsp
import com.metrolist.shared.generated.resources.automix_percent_value
import com.metrolist.shared.generated.resources.automix_rate_value
import com.metrolist.shared.generated.resources.automix_raw_json
import com.metrolist.shared.generated.resources.automix_reanalyze
import com.metrolist.shared.generated.resources.automix_reason_awaiting
import com.metrolist.shared.generated.resources.automix_reason_close_loop
import com.metrolist.shared.generated.resources.automix_reason_close_melodic
import com.metrolist.shared.generated.resources.automix_reason_club_bass
import com.metrolist.shared.generated.resources.automix_reason_energetic_rewind
import com.metrolist.shared.generated.resources.automix_reason_falling_downlifter
import com.metrolist.shared.generated.resources.automix_reason_filter_sweep
import com.metrolist.shared.generated.resources.automix_reason_harmonic_key
import com.metrolist.shared.generated.resources.automix_reason_key_clash
import com.metrolist.shared.generated.resources.automix_reason_long_harmonic
import com.metrolist.shared.generated.resources.automix_reason_low_conf_fade
import com.metrolist.shared.generated.resources.automix_reason_low_rhythm_wash
import com.metrolist.shared.generated.resources.automix_reason_manual
import com.metrolist.shared.generated.resources.automix_reason_matched
import com.metrolist.shared.generated.resources.automix_reason_moderate_roll
import com.metrolist.shared.generated.resources.automix_reason_phrase
import com.metrolist.shared.generated.resources.automix_reason_rising_drop
import com.metrolist.shared.generated.resources.automix_reason_rising_roll
import com.metrolist.shared.generated.resources.automix_reason_short_backspin
import com.metrolist.shared.generated.resources.automix_reason_short_beat_drop
import com.metrolist.shared.generated.resources.automix_reason_short_dub_throw
import com.metrolist.shared.generated.resources.automix_reason_short_energy_drop
import com.metrolist.shared.generated.resources.automix_reason_smooth_natural
import com.metrolist.shared.generated.resources.automix_reason_soft_doppler
import com.metrolist.shared.generated.resources.automix_reason_vocal_overlap
import com.metrolist.shared.generated.resources.automix_reason_wide_backspin
import com.metrolist.shared.generated.resources.automix_reason_wide_echo
import com.metrolist.shared.generated.resources.automix_reason_wide_vocal_dub
import com.metrolist.shared.generated.resources.automix_reason_wide_wash
import com.metrolist.shared.generated.resources.automix_source_captured
import com.metrolist.shared.generated.resources.automix_source_estimated
import com.metrolist.shared.generated.resources.automix_source_live
import com.metrolist.shared.generated.resources.automix_source_pending
import com.metrolist.shared.generated.resources.automix_source_prescanned
import com.metrolist.shared.generated.resources.automix_status_analyzing
import com.metrolist.shared.generated.resources.automix_status_capturing
import com.metrolist.shared.generated.resources.automix_status_fallback
import com.metrolist.shared.generated.resources.automix_status_ready
import com.metrolist.shared.generated.resources.automix_tempo_release_value
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.theme.LocalLiquidGlassConfig
import com.metrolist.shared.ui.theme.liquidGlassRim
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Detailed Automix Analysis sheet displaying tempo pairing, cue alignment,
 * vocal handoff/reveal planning, drum-grid QA metrics, live curve timeline, and JSON report.
 */
@Composable
fun AutomixAnalysisSheetContent(
    state: AutomixLiveState,
    onReanalyze: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val report = state.report
    val clipboard = LocalClipboardManager.current
    var showRawJson by remember { mutableStateOf(false) }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header row.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = MetrolistIcons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = stringResource(Res.string.automix_analysis_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onReanalyze) {
                    Icon(
                        imageVector = MetrolistIcons.Outlined.Refresh,
                        contentDescription = stringResource(Res.string.automix_reanalyze),
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = MetrolistIcons.Outlined.Close,
                        contentDescription = null,
                    )
                }
            }
        }

        // Honest DSP disclosure note.
        Text(
            text = stringResource(Res.string.automix_note_dsp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        val liquidGlassConfig = LocalLiquidGlassConfig.current
        val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
        val glassCardColor =
            if (liquidGlassConfig.enabled) {
                if (darkTheme) Color.White.copy(alpha = 0.09f) else Color.White.copy(alpha = 0.52f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            }
        val cardShape = RoundedCornerShape(18.dp)

        if (report == null) {
            Surface(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .then(
                            if (liquidGlassConfig.enabled) {
                                Modifier.liquidGlassRim(
                                    shape = cardShape,
                                    config = liquidGlassConfig,
                                    darkTheme = darkTheme,
                                    intensity = 0.68f,
                                )
                            } else {
                                Modifier
                            },
                        ),
                shape = cardShape,
                color = glassCardColor,
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = MetrolistIcons.Outlined.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(Res.string.automix_no_pair),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledTonalButton(onClick = onReanalyze) {
                        Text(stringResource(Res.string.automix_reanalyze))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            return
        }

        // Pair header & status chips.
        AnalysisCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusBadge(
                    status = state.analysisStatus,
                    qaPassed = report.qaPassed,
                )
                Text(
                    text =
                        stringResource(
                            if (report.usedCapturedAudio) Res.string.automix_source_captured else Res.string.automix_source_estimated,
                        ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "${report.outgoingTitle} — ${report.outgoingArtist}",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "↓",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 2.dp),
            )
            Text(
                text = "${report.incomingTitle} — ${report.incomingArtist}",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!report.qaPassed && report.fallbackReason != null) {
                Spacer(Modifier.height(8.dp))
                val reasonRes =
                    when (report.fallbackReason) {
                        "tempo_spread" -> Res.string.automix_fallback_tempo_spread
                        else -> Res.string.automix_fallback_drum_drift
                    }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = MetrolistIcons.Outlined.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = stringResource(reasonRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
        }

        // Transition timeline chart card.
        AnalysisCard(title = stringResource(Res.string.automix_card_timeline)) {
            TransitionTimelineCanvas(
                report = report,
                liveBar = if (state.isActive) state.currentBar else null,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(140.dp),
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                LegendItem(MaterialTheme.colorScheme.primary, stringResource(Res.string.automix_legend_out))
                LegendItem(MaterialTheme.colorScheme.tertiary, stringResource(Res.string.automix_legend_in))
                LegendItem(MaterialTheme.colorScheme.secondary, stringResource(Res.string.automix_legend_vocal))
                LegendItem(MaterialTheme.colorScheme.outline, stringResource(Res.string.automix_legend_cue))
            }
        }

        // Tempo & beat grid card.
        AnalysisCard(title = stringResource(Res.string.automix_card_tempo)) {
            val outPending = report.outgoingTempoSource == AutomixTempoSource.PENDING || report.outgoingEstimatedBpm <= 0.0
            val inPending = report.incomingTempoSource == AutomixTempoSource.PENDING || report.incomingEstimatedBpm <= 0.0
            val outBpmLabel =
                if (outPending) {
                    stringResource(Res.string.automix_bpm_pending)
                } else {
                    stringResource(Res.string.automix_bpm_value, formatTenths(report.outgoingEstimatedBpm))
                }
            val inBpmLabel =
                when {
                    inPending -> stringResource(Res.string.automix_bpm_pending)
                    report.incomingRawBpm > 0.0 && abs(report.incomingRawBpm - report.incomingEstimatedBpm) >= 0.5 ->
                        stringResource(
                            Res.string.automix_bpm_with_raw,
                            formatTenths(report.incomingEstimatedBpm),
                            formatTenths(report.incomingRawBpm),
                        )
                    else -> stringResource(Res.string.automix_bpm_value, formatTenths(report.incomingEstimatedBpm))
                }
            MetricRow(
                stringResource(Res.string.automix_label_selected_style),
                "${modeLabel(report.mode)} · ${selectionReasonLabel(report.selectionReason)}",
            )
            val lengthText =
                if (report.requestedBars <= AutomixEngine.AUTO_TRANSITION_BARS) {
                    "${stringResource(Res.string.automix_bars_auto_value, report.transitionBars, report.transitionBeats)} · ${barsSelectionReasonLabel(report.barsSelectionReason)}"
                } else {
                    stringResource(Res.string.automix_bars_value, report.transitionBars, report.transitionBeats)
                }
            MetricRow(
                stringResource(Res.string.automix_label_transition_length),
                lengthText,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
            TrackTempoRow(
                label = stringResource(Res.string.automix_label_outgoing),
                bpmText = outBpmLabel,
                source = report.outgoingTempoSource,
                confidence = report.outgoingBpmConfidence,
            )
            TrackTempoRow(
                label = stringResource(Res.string.automix_label_incoming),
                bpmText = inBpmLabel,
                source = report.incomingTempoSource,
                confidence = report.incomingBpmConfidence,
            )
            val keyOffText = stringResource(Res.string.automix_key_off)
            val keyPendingText = stringResource(Res.string.automix_key_pending)
            val outKeyText =
                when {
                    !report.keyAnalysisEnabled -> keyOffText
                    report.outgoingKeyName.isBlank() -> keyPendingText
                    report.outgoingKeyCamelot.isNotBlank() ->
                        "${report.outgoingKeyName} (${report.outgoingKeyCamelot})"
                    else -> report.outgoingKeyName
                }
            val inKeyText =
                when {
                    !report.keyAnalysisEnabled -> keyOffText
                    report.incomingKeyName.isBlank() -> keyPendingText
                    report.incomingKeyCamelot.isNotBlank() ->
                        "${report.incomingKeyName} (${report.incomingKeyCamelot})"
                    else -> report.incomingKeyName
                }
            MetricRow(
                stringResource(Res.string.automix_label_key),
                if (!report.keyAnalysisEnabled) keyOffText else "$outKeyText → $inKeyText",
            )
            if (report.keyAnalysisEnabled) {
                MetricRow(
                    stringResource(Res.string.automix_label_key_match),
                    keyCompatibilityLabel(report.keyCompatibility),
                )
            }
            MetricRow(
                stringResource(Res.string.automix_label_matched_bpm),
                if (report.incomingMatchedBpm > 0.0) {
                    stringResource(Res.string.automix_bpm_value, formatTenths(report.incomingMatchedBpm))
                } else {
                    stringResource(Res.string.automix_bpm_pending)
                },
            )
            MetricRow(
                stringResource(Res.string.automix_label_stretch_rate),
                stringResource(Res.string.automix_rate_value, formatHundredths(report.incomingTimeStretchRate)),
            )
            MetricRow(
                stringResource(Res.string.automix_label_release),
                stringResource(Res.string.automix_tempo_release_value, formatTenths(report.tempoMap.releaseDurationSeconds)),
            )
            MetricRow(
                stringResource(Res.string.automix_label_monotonic),
                stringResource(if (report.tempoMap.monotonic) Res.string.automix_label_yes else Res.string.automix_label_no),
            )
            MetricRow(
                stringResource(Res.string.automix_label_cue_source),
                stringResource(
                    if (report.incomingCueSource == AutomixCueSource.STRUCTURAL_ENERGY) {
                        Res.string.automix_cue_structural
                    } else {
                        Res.string.automix_cue_fallback
                    },
                ),
            )
        }

        // Vocal handling card.
        AnalysisCard(title = stringResource(Res.string.automix_card_vocals)) {
            MetricRow(
                stringResource(Res.string.automix_label_vocal_handoff_bar),
                "${formatTenths(report.vocalHandoff.fadeStartBar.toDouble())} – ${formatTenths(report.vocalHandoff.fadeEndBar.toDouble())}",
            )
            MetricRow(
                stringResource(Res.string.automix_label_cue_sync_vocal),
                stringResource(if (report.cueSynchronousVocalEntry.enabled) Res.string.automix_label_yes else Res.string.automix_label_no),
            )
            MetricRow(
                stringResource(Res.string.automix_label_vocal_rise),
                "${formatTenths(report.cueSynchronousVocalEntry.vocalRiseDb)} dB",
            )
            MetricRow(
                stringResource(Res.string.automix_label_reveal_lead),
                stringResource(Res.string.automix_tempo_release_value, formatTenths(report.incomingVocalReveal.fadeLeadSeconds)),
            )
            MetricRow(
                stringResource(Res.string.automix_label_line_gain),
                "${(report.incomingVocalReveal.lineGain * 100f).toInt()}%",
            )
        }

        // Drum-grid QA card.
        AnalysisCard(title = stringResource(Res.string.automix_card_drum_qa)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DrumQaColumn(
                    title = stringResource(Res.string.automix_label_outgoing),
                    qa = report.outgoingDrumQa,
                    modifier = Modifier.weight(1f),
                )
                DrumQaColumn(
                    title = stringResource(Res.string.automix_label_incoming),
                    qa = report.incomingDrumQa,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Expandable raw JSON report mirroring automix-engine output.
        val formattedJson = remember(report) { AutomixReportJson.format(report) }
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (liquidGlassConfig.enabled) {
                            Modifier.liquidGlassRim(
                                shape = cardShape,
                                config = liquidGlassConfig,
                                darkTheme = darkTheme,
                                intensity = 0.68f,
                            )
                        } else {
                            Modifier
                        },
                    ),
            shape = cardShape,
            color = glassCardColor,
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clickable { showRawJson = !showRawJson },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(Res.string.automix_raw_json),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(
                        onClick = { clipboard.setText(AnnotatedString(formattedJson)) },
                    ) {
                        Text(stringResource(Res.string.automix_copy_json))
                    }
                }
                AnimatedVisibility(visible = showRawJson) {
                    SelectionContainer {
                        Text(
                            text = formattedJson,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun AnalysisCard(
    title: String? = null,
    content: @Composable () -> Unit,
) {
    val liquidGlassConfig = LocalLiquidGlassConfig.current
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val cardShape = RoundedCornerShape(18.dp)
    val containerColor =
        if (liquidGlassConfig.enabled) {
            if (darkTheme) Color.White.copy(alpha = 0.09f) else Color.White.copy(alpha = 0.52f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        }
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .then(
                    if (liquidGlassConfig.enabled) {
                        Modifier.liquidGlassRim(
                            shape = cardShape,
                            config = liquidGlassConfig,
                            darkTheme = darkTheme,
                            intensity = 0.68f,
                        )
                    } else {
                        Modifier
                    },
                ),
        shape = cardShape,
        color = containerColor,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (title != null) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
            content()
        }
    }
}

@Composable
private fun StatusBadge(
    status: AutomixAnalysisStatus,
    qaPassed: Boolean,
) {
    val label =
        when {
            status == AutomixAnalysisStatus.ANALYZING -> stringResource(Res.string.automix_status_analyzing)
            status == AutomixAnalysisStatus.CAPTURING -> stringResource(Res.string.automix_status_capturing)
            qaPassed -> stringResource(Res.string.automix_status_ready)
            else -> stringResource(Res.string.automix_status_fallback)
        }
    val container = if (qaPassed) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer
    val content = if (qaPassed) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = container,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (qaPassed) MetrolistIcons.Outlined.CheckCircle else MetrolistIcons.Outlined.Warning,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = content,
            )
        }
    }
}

@Composable
private fun MetricRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun TrackTempoRow(
    label: String,
    bpmText: String,
    source: AutomixTempoSource,
    confidence: Double,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TempoSourceBadge(source = source)
            }
            Text(
                text = bpmText,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (source != AutomixTempoSource.PENDING) {
            val confPercent = (confidence.coerceIn(0.0, 1.0) * 100.0).roundToInt()
            Text(
                text =
                    "${stringResource(Res.string.automix_label_confidence)}: " +
                        stringResource(Res.string.automix_percent_value, confPercent),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TempoSourceBadge(source: AutomixTempoSource) {
    val label =
        when (source) {
            AutomixTempoSource.PRE_SCANNED -> stringResource(Res.string.automix_source_prescanned)
            AutomixTempoSource.LIVE_CAPTURE -> stringResource(Res.string.automix_source_live)
            AutomixTempoSource.PENDING -> stringResource(Res.string.automix_source_pending)
        }
    val container =
        when (source) {
            AutomixTempoSource.PRE_SCANNED -> MaterialTheme.colorScheme.primaryContainer
            AutomixTempoSource.LIVE_CAPTURE -> MaterialTheme.colorScheme.secondaryContainer
            AutomixTempoSource.PENDING -> MaterialTheme.colorScheme.surfaceContainerHighest
        }
    val content =
        when (source) {
            AutomixTempoSource.PRE_SCANNED -> MaterialTheme.colorScheme.onPrimaryContainer
            AutomixTempoSource.LIVE_CAPTURE -> MaterialTheme.colorScheme.onSecondaryContainer
            AutomixTempoSource.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = container,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun modeLabel(mode: AutomixTransitionMode): String =
    when (mode) {
        AutomixTransitionMode.AUTO -> stringResource(Res.string.automix_mode_auto)
        AutomixTransitionMode.STEM_AWARE -> stringResource(Res.string.automix_mode_stem_aware)
        AutomixTransitionMode.CLUB_BASS_SWAP -> stringResource(Res.string.automix_mode_club_bass_swap)
        AutomixTransitionMode.HARMONIC_GLIDE -> stringResource(Res.string.automix_mode_harmonic_glide)
        AutomixTransitionMode.VOCAL_HANDOFF -> stringResource(Res.string.automix_mode_vocal_handoff)
        AutomixTransitionMode.FILTER_SWEEP -> stringResource(Res.string.automix_mode_filter_sweep)
        AutomixTransitionMode.LOOP_MIX -> stringResource(Res.string.automix_mode_loop_mix)
        AutomixTransitionMode.LOOP_ROLL -> stringResource(Res.string.automix_mode_loop_roll)
        AutomixTransitionMode.HYPE_LOOP_ROLL -> stringResource(Res.string.automix_mode_hype_loop_roll)
        AutomixTransitionMode.PHRASE_CUT -> stringResource(Res.string.automix_mode_phrase_cut)
        AutomixTransitionMode.DROP_CUT -> stringResource(Res.string.automix_mode_drop_cut)
        AutomixTransitionMode.THUNDER_DROP -> stringResource(Res.string.automix_mode_thunder_drop)
        AutomixTransitionMode.ECHO_OUT -> stringResource(Res.string.automix_mode_echo_out)
        AutomixTransitionMode.DUB_THROW -> stringResource(Res.string.automix_mode_dub_throw)
        AutomixTransitionMode.REVERB_WASH -> stringResource(Res.string.automix_mode_reverb_wash)
        AutomixTransitionMode.REWIND_WASH -> stringResource(Res.string.automix_mode_rewind_wash)
        AutomixTransitionMode.VINYL_BACKSPIN -> stringResource(Res.string.automix_mode_vinyl_backspin)
        AutomixTransitionMode.DOPPLER_PASS -> stringResource(Res.string.automix_mode_doppler_pass)
        AutomixTransitionMode.DOWNLIFTER -> stringResource(Res.string.automix_mode_downlifter)
        AutomixTransitionMode.FADE_TO_FAR -> stringResource(Res.string.automix_mode_fade_to_far)
        AutomixTransitionMode.SMOOTH_BLEND -> stringResource(Res.string.automix_mode_smooth_blend)
    }

@Composable
private fun selectionReasonLabel(reason: String): String =
    when (reason) {
        "short_energy_drop" -> stringResource(Res.string.automix_reason_short_energy_drop)
        "short_beat_drop" -> stringResource(Res.string.automix_reason_short_beat_drop)
        "short_dub_throw" -> stringResource(Res.string.automix_reason_short_dub_throw)
        "short_tempo_backspin" -> stringResource(Res.string.automix_reason_short_backspin)
        "falling_energy_downlifter" -> stringResource(Res.string.automix_reason_falling_downlifter)
        "wide_tempo_backspin" -> stringResource(Res.string.automix_reason_wide_backspin)
        "wide_tempo_wash" -> stringResource(Res.string.automix_reason_wide_wash)
        "soft_rhythm_doppler" -> stringResource(Res.string.automix_reason_soft_doppler)
        "wide_vocal_dub_throw" -> stringResource(Res.string.automix_reason_wide_vocal_dub)
        "wide_tempo_echo" -> stringResource(Res.string.automix_reason_wide_echo)
        "low_rhythm_fade_far" -> stringResource(Res.string.automix_reason_low_conf_fade)
        "low_rhythm_wash" -> stringResource(Res.string.automix_reason_low_rhythm_wash)
        "vocal_overlap_handoff" -> stringResource(Res.string.automix_reason_vocal_overlap)
        "rising_drop_roll" -> stringResource(Res.string.automix_reason_rising_roll)
        "club_bass_matched" -> stringResource(Res.string.automix_reason_club_bass)
        "long_harmonic_glide" -> stringResource(Res.string.automix_reason_long_harmonic)
        "matched_tempo_beat" -> stringResource(Res.string.automix_reason_matched)
        "smooth_filter_sweep" -> stringResource(Res.string.automix_reason_filter_sweep)
        "close_tempo_loop" -> stringResource(Res.string.automix_reason_close_loop)
        "close_melodic_glide" -> stringResource(Res.string.automix_reason_close_melodic)
        "rising_energy_drop" -> stringResource(Res.string.automix_reason_rising_drop)
        "moderate_build_roll" -> stringResource(Res.string.automix_reason_moderate_roll)
        "energetic_rewind_wash" -> stringResource(Res.string.automix_reason_energetic_rewind)
        "smooth_natural_fade" -> stringResource(Res.string.automix_reason_smooth_natural)
        "moderate_tempo_phrase" -> stringResource(Res.string.automix_reason_phrase)
        "harmonic_key_match" -> stringResource(Res.string.automix_reason_harmonic_key)
        "key_clash_avoid" -> stringResource(Res.string.automix_reason_key_clash)
        "awaiting_analysis" -> stringResource(Res.string.automix_reason_awaiting)
        else -> stringResource(Res.string.automix_reason_manual)
    }

@Composable
private fun barsSelectionReasonLabel(reason: String): String =
    when (reason) {
        "auto_bars_short_cut" -> stringResource(Res.string.automix_bars_reason_short_cut)
        "auto_bars_build" -> stringResource(Res.string.automix_bars_reason_build)
        "auto_bars_vocal" -> stringResource(Res.string.automix_bars_reason_vocal)
        "auto_bars_phrase" -> stringResource(Res.string.automix_bars_reason_phrase)
        "auto_bars_wash" -> stringResource(Res.string.automix_bars_reason_wash)
        "auto_bars_groove" -> stringResource(Res.string.automix_bars_reason_groove)
        "auto_bars_club" -> stringResource(Res.string.automix_bars_reason_club)
        "auto_bars_extended" -> stringResource(Res.string.automix_bars_reason_extended)
        "auto_bars_track_cap" -> stringResource(Res.string.automix_bars_reason_track_cap)
        "key_clash_avoid" -> stringResource(Res.string.automix_reason_key_clash)
        "awaiting_analysis" -> stringResource(Res.string.automix_reason_awaiting)
        else -> stringResource(Res.string.automix_reason_manual)
    }

@Composable
private fun keyCompatibilityLabel(compatibility: AutomixKeyCompatibility): String =
    when (compatibility) {
        AutomixKeyCompatibility.PERFECT_MATCH -> stringResource(Res.string.automix_key_perfect)
        AutomixKeyCompatibility.HARMONIC -> stringResource(Res.string.automix_key_harmonic)
        AutomixKeyCompatibility.RELATIVE_MATCH -> stringResource(Res.string.automix_key_relative)
        AutomixKeyCompatibility.ENERGY_SHIFT -> stringResource(Res.string.automix_key_energy_shift)
        AutomixKeyCompatibility.CLASH -> stringResource(Res.string.automix_key_clash)
        AutomixKeyCompatibility.UNKNOWN -> stringResource(Res.string.automix_key_unknown)
    }

@Composable
private fun DrumQaColumn(
    title: String,
    qa: AutomixDrumGridQa,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        MetricRow(stringResource(Res.string.automix_label_attacks), qa.attackCount.toString())
        MetricRow(stringResource(Res.string.automix_label_measured_bpm), formatTenths(qa.measuredPulseBpm))
        MetricRow(stringResource(Res.string.automix_label_median_phase), "${formatTenths(qa.medianAbsolutePhaseMs)} ms")
        MetricRow(stringResource(Res.string.automix_label_p90_phase), "${formatTenths(qa.p90AbsolutePhaseMs)} ms")
        Text(
            text = stringResource(if (qa.passed) Res.string.automix_label_passed else Res.string.automix_label_rejected),
            style = MaterialTheme.typography.labelSmall,
            color = if (qa.passed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun LegendItem(
    color: Color,
    label: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(color),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TransitionTimelineCanvas(
    report: AutomixAnalysisReport,
    liveBar: Float?,
    modifier: Modifier = Modifier,
) {
    val outColor = MaterialTheme.colorScheme.primary
    val inColor = MaterialTheme.colorScheme.tertiary
    val vocalColor = MaterialTheme.colorScheme.secondary
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val cueColor = MaterialTheme.colorScheme.outline

    Canvas(modifier = modifier) {
        val totalBars = report.transitionBars.coerceAtLeast(1).toFloat()
        val steps = 48
        val padY = 8.dp.toPx()
        val chartH = (size.height - padY * 2f).coerceAtLeast(1f)

        // Vertical bar grid lines (keep readable at 32-64 bars by stepping by 2 or 4 bars).
        val barCount = report.transitionBars.coerceAtLeast(1)
        val gridStep =
            when {
                barCount > 32 -> 4
                barCount > 16 -> 2
                else -> 1
            }
        for (b in 0..barCount step gridStep) {
            val x = size.width * (b.toFloat() / barCount)
            drawLine(
                color = gridColor,
                start = Offset(x, padY),
                end = Offset(x, size.height - padY),
                strokeWidth = 1.dp.toPx(),
            )
        }

        val outPath = Path()
        val inPath = Path()
        val vocalPath = Path()
        for (i in 0..steps) {
            val frac = i.toFloat() / steps
            val bar = frac * totalBars
            val gains = automixPreviewGainAt(bar, report)
            val x = size.width * frac
            val outY = padY + chartH * (1f - gains.outgoingFull.coerceIn(0f, 1f))
            val inY = padY + chartH * (1f - gains.incomingFull.coerceIn(0f, 1f))
            val vocY = padY + chartH * (1f - gains.incomingVocal.coerceIn(0f, 1f))
            if (i == 0) {
                outPath.moveTo(x, outY)
                inPath.moveTo(x, inY)
                vocalPath.moveTo(x, vocY)
            } else {
                outPath.lineTo(x, outY)
                inPath.lineTo(x, inY)
                vocalPath.lineTo(x, vocY)
            }
        }

        drawPath(outPath, color = outColor, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
        drawPath(inPath, color = inColor, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
        drawPath(
            vocalPath,
            color = vocalColor,
            style =
                Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f)),
                ),
        )

        // Structural cue line.
        val cueX = size.width * (report.incomingCueBar / totalBars).coerceIn(0f, 1f)
        drawLine(
            color = cueColor,
            start = Offset(cueX, 0f),
            end = Offset(cueX, size.height),
            strokeWidth = 1.5.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
        )

        // Vocal handoff line.
        val handoffX = size.width * (report.vocalHandoff.fadeStartBar / totalBars).coerceIn(0f, 1f)
        drawLine(
            color = vocalColor.copy(alpha = 0.7f),
            start = Offset(handoffX, 0f),
            end = Offset(handoffX, size.height),
            strokeWidth = 1.5.dp.toPx(),
        )

        // Live playhead.
        if (liveBar != null) {
            val headX = size.width * (liveBar / totalBars).coerceIn(0f, 1f)
            drawLine(
                color = outColor,
                start = Offset(headX, 0f),
                end = Offset(headX, size.height),
                strokeWidth = 2.5.dp.toPx(),
            )
        }
    }
}
