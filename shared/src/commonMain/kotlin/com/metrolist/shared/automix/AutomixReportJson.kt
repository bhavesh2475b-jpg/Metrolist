/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.automix

import kotlin.math.roundToLong

/**
 * Formats an [AutomixAnalysisReport] as structured JSON mirroring the diagnostic report
 * produced by VertexSelection/automix-engine, without requiring reflection.
 */
object AutomixReportJson {
    fun format(report: AutomixAnalysisReport): String =
        buildString {
            appendLine("{")
            appendLine("""  "engine": "automix-engine-kotlin-dsp",""")
            appendLine("""  "mode": "${report.mode.name}",""")
            appendLine("""  "requested_mode": "${report.requestedMode.name}",""")
            appendLine("""  "selected_mode": "${report.mode.name}",""")
            appendLine("""  "selection_reason": "${escape(report.selectionReason)}",""")
            appendLine("""  "used_captured_audio": ${report.usedCapturedAudio},""")
            appendLine("""  "qa_passed": ${report.qaPassed},""")
            appendLine("""  "fallback_reason": ${report.fallbackReason?.let { "\"${escape(it)}\"" } ?: "null"},""")
            appendLine("""  "key_analysis_enabled": ${report.keyAnalysisEnabled},""")
            appendLine("""  "key_compatibility": "${report.keyCompatibility.name}",""")
            appendLine("""  "outgoing_song": {""")
            appendLine("""    "id": "${escape(report.outgoingSongId)}",""")
            appendLine("""    "title": "${escape(report.outgoingTitle)}",""")
            appendLine("""    "artist": "${escape(report.outgoingArtist)}",""")
            appendLine("""    "duration_seconds": ${fmt(report.outgoingDurationSeconds)},""")
            appendLine("""    "estimated_bpm": ${fmt(report.outgoingEstimatedBpm)},""")
            appendLine("""    "bpm_confidence": ${fmt(report.outgoingBpmConfidence, 3)},""")
            appendLine("""    "tempo_source": "${report.outgoingTempoSource.name}",""")
            appendLine("""    "key_name": "${escape(report.outgoingKeyName)}",""")
            appendLine("""    "key_camelot": "${escape(report.outgoingKeyCamelot)}",""")
            appendLine("""    "key_confidence": ${fmt(report.outgoingKeyConfidence, 3)},""")
            appendLine("""    "cue_candidate_seconds": ${fmt(report.outgoingCueCandidateSeconds)},""")
            appendLine("""    "cue_snapped_seconds": ${fmt(report.outgoingCueSnappedSeconds)},""")
            appendLine("""    "transition_start_seconds": ${fmt(report.outgoingTransitionStartSeconds)},""")
            appendLine("""    "cue_source": "${report.outgoingCueSource.name}"""")
            appendLine("  },")
            appendLine("""  "incoming_song": {""")
            appendLine("""    "id": "${escape(report.incomingSongId)}",""")
            appendLine("""    "title": "${escape(report.incomingTitle)}",""")
            appendLine("""    "artist": "${escape(report.incomingArtist)}",""")
            appendLine("""    "duration_seconds": ${fmt(report.incomingDurationSeconds)},""")
            appendLine("""    "estimated_bpm": ${fmt(report.incomingEstimatedBpm)},""")
            appendLine("""    "raw_bpm": ${fmt(report.incomingRawBpm)},""")
            appendLine("""    "bpm_confidence": ${fmt(report.incomingBpmConfidence, 3)},""")
            appendLine("""    "tempo_source": "${report.incomingTempoSource.name}",""")
            appendLine("""    "key_name": "${escape(report.incomingKeyName)}",""")
            appendLine("""    "key_camelot": "${escape(report.incomingKeyCamelot)}",""")
            appendLine("""    "key_confidence": ${fmt(report.incomingKeyConfidence, 3)},""")
            appendLine("""    "matched_bpm": ${fmt(report.incomingMatchedBpm)},""")
            appendLine("""    "time_stretch_rate": ${fmt(report.incomingTimeStretchRate, 4)},""")
            appendLine("""    "cue_candidate_seconds": ${fmt(report.incomingCueCandidateSeconds)},""")
            appendLine("""    "cue_snapped_seconds": ${fmt(report.incomingCueSnappedSeconds)},""")
            appendLine("""    "transition_start_seconds": ${fmt(report.incomingTransitionStartSeconds)},""")
            appendLine("""    "cue_bar": ${fmt(report.incomingCueBar.toDouble())},""")
            appendLine("""    "cue_source": "${report.incomingCueSource.name}"""")
            appendLine("  },")
            appendLine("""  "transition": {""")
            appendLine("""    "bars_4_4": ${report.transitionBars},""")
            appendLine("""    "requested_bars": ${report.requestedBars},""")
            appendLine("""    "selected_bars": ${report.transitionBars},""")
            appendLine("""    "bars_selection_reason": "${escape(report.barsSelectionReason)}",""")
            appendLine("""    "beats": ${report.transitionBeats},""")
            appendLine("""    "duration_seconds": ${fmt(report.transitionDurationSeconds)},""")
            appendLine("""    "cue_sensitivity": ${fmt(report.cueSensitivity)},""")
            appendLine("""    "outgoing_fill_level": ${fmt(report.outgoingFillLevel.toDouble(), 3)},""")
            appendLine("""    "tempo_release_seconds": ${fmt(report.tempoMap.releaseDurationSeconds)},""")
            appendLine("""    "tempo_release_monotonic": ${report.tempoMap.monotonic},""")
            appendLine("""    "release_control_points": ${report.tempoMap.releasePoints.size}""")
            appendLine("  },")
            appendLine("""  "vocal_handoff": {""")
            appendLine("""    "fade_start_bar": ${fmt(report.vocalHandoff.fadeStartBar.toDouble())},""")
            appendLine("""    "fade_end_bar": ${fmt(report.vocalHandoff.fadeEndBar.toDouble())},""")
            appendLine("""    "phrase_end_bar": ${fmt(report.vocalHandoff.phraseEndBar.toDouble())},""")
            appendLine("""    "last_active_seconds": ${fmt(report.vocalHandoff.lastActiveSeconds)},""")
            appendLine("""    "quiet_threshold_db": ${fmt(report.vocalHandoff.quietThresholdDb)}""")
            appendLine("  },")
            appendLine("""  "cue_synchronous_vocal_entry": {""")
            appendLine("""    "enabled": ${report.cueSynchronousVocalEntry.enabled},""")
            appendLine("""    "vocal_rise_db": ${fmt(report.cueSynchronousVocalEntry.vocalRiseDb)},""")
            appendLine("""    "outgoing_post_cue_vocal_db": ${fmt(report.cueSynchronousVocalEntry.outgoingPostCueVocalDb)},""")
            appendLine("""    "cue_transition_fraction": ${fmt(report.cueSynchronousVocalEntry.cueTransitionFraction, 3)},""")
            appendLine("""    "playback_rate": ${fmt(report.cueSynchronousVocalEntry.playbackRate, 4)}""")
            appendLine("  },")
            appendLine("""  "incoming_vocal_reveal": {""")
            appendLine("""    "fade_lead_seconds": ${fmt(report.incomingVocalReveal.fadeLeadSeconds)},""")
            appendLine("""    "fade_tail_seconds": ${fmt(report.incomingVocalReveal.fadeTailSeconds)},""")
            appendLine("""    "line_gain": ${fmt(report.incomingVocalReveal.lineGain.toDouble(), 3)},""")
            appendLine("""    "wait_after_release_seconds": ${fmt(report.incomingVocalReveal.waitAfterReleaseSeconds)},""")
            appendLine("""    "used_short_breath_pass": ${report.incomingVocalReveal.usedShortBreathPass}""")
            appendLine("  },")
            appendLine("""  "drum_grid_qa": {""")
            appendLine("""    "outgoing": ${formatQa(report.outgoingDrumQa)},""")
            appendLine("""    "incoming": ${formatQa(report.incomingDrumQa)}""")
            appendLine("  }")
            append("}")
        }

    private fun formatQa(qa: AutomixDrumGridQa): String =
        """{"attack_count": ${qa.attackCount}, "measured_pulse_bpm": ${fmt(qa.measuredPulseBpm)}, """ +
            """"median_signed_phase_ms": ${fmt(qa.medianSignedPhaseMs)}, """ +
            """"median_absolute_phase_ms": ${fmt(qa.medianAbsolutePhaseMs)}, """ +
            """"p90_absolute_phase_ms": ${fmt(qa.p90AbsolutePhaseMs)}, """ +
            """"threshold_ms": ${fmt(qa.thresholdMs)}, "passed": ${qa.passed}}"""

    private fun escape(value: String): String =
        buildString {
            for (c in value) {
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(c)
                }
            }
        }

    private fun fmt(
        value: Double,
        decimals: Int = 2,
    ): String {
        if (!value.isFinite()) return "0"
        var scale = 1L
        repeat(decimals) { scale *= 10L }
        val scaled = (value * scale).roundToLong()
        val sign = if (scaled < 0L) "-" else ""
        val absVal = if (scaled < 0L) -scaled else scaled
        val whole = absVal / scale
        val frac = (absVal % scale).toString().padStart(decimals, '0')
        return "$sign$whole.$frac"
    }
}
