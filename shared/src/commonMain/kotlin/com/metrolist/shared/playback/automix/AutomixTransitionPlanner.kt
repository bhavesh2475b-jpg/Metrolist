package com.metrolist.shared.playback.automix

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Pure-Kotlin transition planner that computes deterministic DJ mix plans
 * from two [TrackAnalysis] snapshots without inventing missing data.
 */
class AutomixTransitionPlanner(
    private val defaultCrossfadeDurationMs: Long = DEFAULT_CROSSFADE_DURATION_MS,
    private val maxTempoRatioDelta: Float = MAX_TEMPO_RATIO_DELTA,
    private val minBpmConfidence: AnalysisConfidence = AnalysisConfidence.MEDIUM,
    private val minKeyConfidence: AnalysisConfidence = AnalysisConfidence.MEDIUM,
    private val minPhraseConfidence: AnalysisConfidence = AnalysisConfidence.MEDIUM,
    private val mixStyle: AutomixMixStyle = AutomixMixStyle.BALANCED,
    private val bpmMatchingEnabled: Boolean = true,
) {
    init {
        require(defaultCrossfadeDurationMs > 0L) { "defaultCrossfadeDurationMs must be positive" }
        require(maxTempoRatioDelta > 0f && maxTempoRatioDelta < 0.5f) {
            "maxTempoRatioDelta must be in (0, 0.5), got $maxTempoRatioDelta"
        }
    }

    data class TempoCompatibility(
        val mode: TempoMatchMode,
        val ratio: Float,
        val effectiveOutgoingBpm: Float,
        val effectiveIncomingBpm: Float,
        val isEligible: Boolean,
    )

    fun plan(
        outgoing: TrackAnalysis,
        incoming: TrackAnalysis,
    ): TransitionPlan {
        val safeOutgoingDuration = outgoing.durationMs.coerceAtLeast(0L)
        val safeIncomingDuration = incoming.durationMs.coerceAtLeast(0L)
        val energyDelta =
            if (outgoing.averageRms != null && incoming.averageRms != null) {
                incoming.averageRms - outgoing.averageRms
            } else {
                null
            }
        val camelotScore =
            if (
                outgoing.key != null && incoming.key != null &&
                outgoing.keyConfidence.isAtLeast(minKeyConfidence) &&
                incoming.keyConfidence.isAtLeast(minKeyConfidence)
            ) {
                camelotCompatibility(outgoing.key, incoming.key)
            } else {
                null
            }

        // Guard against very short tracks where overlapping would be nonsensical.
        val shortestDuration = min(safeOutgoingDuration, safeIncomingDuration)
        if (shortestDuration < MIN_CROSSFADE_TRACK_MS) {
            return TransitionPlan(
                outgoingSongId = outgoing.songId,
                incomingSongId = incoming.songId,
                type = TransitionType.CUT,
                confidence = AnalysisConfidence.NONE,
                outgoingCueMs = safeOutgoingDuration,
                incomingCueMs = 0L,
                transitionDurationMs = 0L,
                camelotScore = camelotScore,
                energyDelta = energyDelta,
                fallbackReason = "track_too_short",
            )
        }

        val outgoingGrid = outgoing.beatGrid?.takeIf { outgoing.bpmConfidence.isAtLeast(minBpmConfidence) }
        val incomingGrid = incoming.beatGrid?.takeIf { incoming.bpmConfidence.isAtLeast(minBpmConfidence) }

        if (outgoingGrid == null || incomingGrid == null) {
            val clampedDuration = defaultCrossfadeDurationMs.coerceAtMost(shortestDuration)
            val fallbackReason =
                when {
                    outgoing.beatGrid == null || incoming.beatGrid == null -> "missing_bpm_analysis"
                    else -> "low_bpm_confidence"
                }
            val type = if (energyDelta != null) TransitionType.ENERGY_CROSSFADE else TransitionType.STANDARD_CROSSFADE
            val confidence = if (energyDelta != null) AnalysisConfidence.LOW else AnalysisConfidence.NONE
            return TransitionPlan(
                outgoingSongId = outgoing.songId,
                incomingSongId = incoming.songId,
                type = type,
                confidence = confidence,
                outgoingCueMs = (safeOutgoingDuration - clampedDuration).coerceAtLeast(0L),
                incomingCueMs = 0L,
                transitionDurationMs = clampedDuration,
                camelotScore = camelotScore,
                energyDelta = energyDelta,
                fallbackReason = fallbackReason,
            )
        }

        val tempo = evaluateTempoCompatibility(outgoingGrid.bpm, incomingGrid.bpm, maxTempoRatioDelta)
        val combinedBpmConfidence =
            if (outgoing.bpmConfidence.rank <= incoming.bpmConfidence.rank) {
                outgoing.bpmConfidence
            } else {
                incoming.bpmConfidence
            }

        val harmonicClash = camelotScore != null && camelotScore < HARMONIC_CLASH_THRESHOLD
        val phraseCues = resolvePhraseCues(outgoing, incoming)
        val phraseAligned = phraseCues != null

        val type: TransitionType
        val eqBassSwapProgress: Float?
        val fallbackReason: String?
        val targetDurationMs: Long

        val styleDurationMs =
            when (mixStyle) {
                AutomixMixStyle.BALANCED -> defaultCrossfadeDurationMs
                AutomixMixStyle.BEATMATCH -> (defaultCrossfadeDurationMs * 5L) / 4L
                AutomixMixStyle.SMOOTH -> (defaultCrossfadeDurationMs * 3L) / 2L
            }.coerceAtMost(shortestDuration)

        when {
            tempo.isEligible && !harmonicClash -> {
                type = TransitionType.BEATMATCH_EQ_SWAP
                eqBassSwapProgress = DEFAULT_EQ_BASS_SWAP_PROGRESS
                fallbackReason = null
                targetDurationMs = barAlignedDurationMs(outgoingGrid, styleDurationMs, maxBars = 8)
            }

            tempo.isEligible && harmonicClash -> {
                type = TransitionType.ENERGY_CROSSFADE
                eqBassSwapProgress = null
                fallbackReason = "harmonic_key_clash"
                targetDurationMs = barAlignedDurationMs(outgoingGrid, styleDurationMs / 2, maxBars = 4)
            }

            !harmonicClash && phraseAligned -> {
                type = TransitionType.HARMONIC_PHRASE_BLEND
                eqBassSwapProgress = null
                fallbackReason = "tempo_delta_exceeds_limit"
                targetDurationMs = styleDurationMs
            }

            energyDelta != null -> {
                type = TransitionType.ENERGY_CROSSFADE
                eqBassSwapProgress = null
                fallbackReason = if (harmonicClash) "tempo_and_key_incompatible" else "tempo_delta_exceeds_limit"
                targetDurationMs = (styleDurationMs * 3 / 4).coerceAtMost(shortestDuration)
            }

            else -> {
                type = TransitionType.STANDARD_CROSSFADE
                eqBassSwapProgress = null
                fallbackReason = "tempo_delta_exceeds_limit"
                targetDurationMs = styleDurationMs
            }
        }

        val transitionDurationMs = targetDurationMs.coerceIn(MIN_TRANSITION_DURATION_MS, shortestDuration)
        val outgoingCueMs =
            (phraseCues?.first ?: snapOutgoingCueToDownbeat(outgoingGrid, safeOutgoingDuration, transitionDurationMs))
                .coerceIn(0L, safeOutgoingDuration)
        val incomingCueMs =
            (phraseCues?.second ?: snapIncomingCueToDownbeat(incomingGrid))
                .coerceIn(0L, safeIncomingDuration)

        val actualDurationMs =
            transitionDurationMs.coerceAtMost((safeOutgoingDuration - outgoingCueMs).coerceAtLeast(0L))
                .coerceAtMost((safeIncomingDuration - incomingCueMs).coerceAtLeast(0L))

        val planConfidence =
            when (type) {
                TransitionType.BEATMATCH_EQ_SWAP -> combinedBpmConfidence
                TransitionType.HARMONIC_PHRASE_BLEND ->
                    minOf(combinedBpmConfidence, outgoing.phraseConfidence, incoming.phraseConfidence)
                TransitionType.ENERGY_CROSSFADE -> AnalysisConfidence.LOW
                TransitionType.STANDARD_CROSSFADE, TransitionType.CUT -> AnalysisConfidence.NONE
            }

        val applyTempoMatch = bpmMatchingEnabled && tempo.isEligible
        return TransitionPlan(
            outgoingSongId = outgoing.songId,
            incomingSongId = incoming.songId,
            type = type,
            confidence = planConfidence,
            outgoingCueMs = outgoingCueMs,
            incomingCueMs = incomingCueMs,
            transitionDurationMs = actualDurationMs,
            tempoMatchMode = if (applyTempoMatch) tempo.mode else TempoMatchMode.NONE,
            incomingTempoRatio = if (applyTempoMatch) tempo.ratio else null,
            effectiveOutgoingBpm = tempo.effectiveOutgoingBpm,
            effectiveIncomingBpm = tempo.effectiveIncomingBpm,
            camelotScore = camelotScore,
            energyDelta = energyDelta,
            phraseAligned = phraseAligned,
            eqBassSwapProgress = eqBassSwapProgress,
            fallbackReason = fallbackReason,
        )
    }

    private fun resolvePhraseCues(
        outgoing: TrackAnalysis,
        incoming: TrackAnalysis,
    ): Pair<Long, Long>? {
        if (
            !outgoing.phraseConfidence.isAtLeast(minPhraseConfidence) ||
            !incoming.phraseConfidence.isAtLeast(minPhraseConfidence) ||
            outgoing.phrases.isEmpty() ||
            incoming.phrases.isEmpty()
        ) {
            return null
        }
        val outgoingCue =
            outgoing.phrases
                .lastOrNull { it.type == PhraseType.OUTRO && it.confidence.isAtLeast(minPhraseConfidence) }
                ?.startMs
                ?: return null
        val incomingCue =
            incoming.phrases
                .firstOrNull { it.type == PhraseType.INTRO && it.confidence.isAtLeast(minPhraseConfidence) }
                ?.startMs
                ?: return null
        return outgoingCue to incomingCue
    }

    companion object {
        const val DEFAULT_CROSSFADE_DURATION_MS = 10_000L
        const val MAX_TEMPO_RATIO_DELTA = 0.08f
        private const val MIN_CROSSFADE_TRACK_MS = 2_000L
        private const val MIN_TRANSITION_DURATION_MS = 1_000L
        private const val DEFAULT_EQ_BASS_SWAP_PROGRESS = 0.5f
        private const val HARMONIC_CLASH_THRESHOLD = 0.4f

        /**
         * Compares [outgoingBpm] and [incomingBpm] across direct, half-time, and double-time
         * relationships, selecting the closest effective tempo match.
         */
        fun evaluateTempoCompatibility(
            outgoingBpm: Float,
            incomingBpm: Float,
            maxDelta: Float = MAX_TEMPO_RATIO_DELTA,
        ): TempoCompatibility {
            require(outgoingBpm.isFinite() && outgoingBpm > 0f) { "outgoingBpm must be positive" }
            require(incomingBpm.isFinite() && incomingBpm > 0f) { "incomingBpm must be positive" }

            val candidates =
                listOf(
                    TempoMatchMode.DIRECT to incomingBpm,
                    TempoMatchMode.HALF_TIME to incomingBpm * 0.5f,
                    TempoMatchMode.DOUBLE_TIME to incomingBpm * 2.0f,
                )

            val best =
                candidates.minBy { (_, effectiveIncoming) ->
                    abs((outgoingBpm / effectiveIncoming) - 1f)
                }
            val ratio = outgoingBpm / best.second
            val eligible = abs(ratio - 1f) <= maxDelta + 1e-4f
            return TempoCompatibility(
                mode = best.first,
                ratio = ratio,
                effectiveOutgoingBpm = outgoingBpm,
                effectiveIncomingBpm = best.second,
                isEligible = eligible,
            )
        }

        /**
         * Computes harmonic compatibility score in `[0.1, 1.0]` on the Camelot Wheel.
         */
        fun camelotCompatibility(
            outgoing: CamelotKey,
            incoming: CamelotKey,
        ): Float {
            val rawDiff = abs(outgoing.number - incoming.number)
            val wheelDistance = min(rawDiff, 12 - rawDiff)
            val sameMode = outgoing.mode == incoming.mode
            return when {
                wheelDistance == 0 && sameMode -> 1.0f
                wheelDistance == 0 && !sameMode -> 0.9f
                wheelDistance == 1 && sameMode -> 0.85f
                wheelDistance == 2 && sameMode -> 0.65f
                wheelDistance == 1 && !sameMode -> 0.5f
                wheelDistance <= 4 -> 0.25f
                else -> 0.1f
            }
        }

        private fun barAlignedDurationMs(
            grid: BeatGrid,
            preferredMs: Long,
            maxBars: Int,
        ): Long {
            val barMs = (60_000.0 / grid.bpm) * grid.beatsPerBar
            val desiredBars = (preferredMs / barMs).roundToLong().coerceIn(1L, maxBars.toLong())
            return (desiredBars * barMs).roundToLong()
        }

        private fun snapOutgoingCueToDownbeat(
            grid: BeatGrid,
            durationMs: Long,
            transitionDurationMs: Long,
        ): Long {
            val targetMs = (durationMs - transitionDurationMs).coerceAtLeast(0L)
            val downbeats = grid.downbeats
            if (downbeats.isEmpty()) return targetMs
            return downbeats.minBy { abs(it.timestampMs - targetMs) }.timestampMs
        }

        private fun snapIncomingCueToDownbeat(grid: BeatGrid): Long = grid.firstDownbeatMs.coerceAtLeast(0L)
    }
}
