package com.metrolist.shared.playback.automix

import kotlin.math.abs

/**
 * Pure-KMP dual-deck synchronization math driven strictly by actual audio playout timestamps
 * (microseconds / milliseconds from `TimestampAudioOutput` / `AudioPlayoutTracker`) rather
 * than UI timers.
 */
object AutomixSyncController {
    /**
     * Computes normalized transition progress `[0, 1]` from hardware playout timestamps.
     */
    fun progressFromPlayoutUs(
        transitionStartUs: Long,
        transitionEndUs: Long,
        currentPositionUs: Long,
        outgoingEnded: Boolean = false,
    ): Float {
        if (outgoingEnded || transitionEndUs <= transitionStartUs) return 1f
        return ((currentPositionUs - transitionStartUs).toFloat() / (transitionEndUs - transitionStartUs))
            .coerceIn(0f, 1f)
    }

    /**
     * Computes the playback speed for the incoming deck at transition [progress]
     * when tempo matching is eligible. Ramps smoothly back toward `userSpeed` over
     * the tail of the blend so the track finishes naturally at the user's speed.
     */
    fun incomingPlaybackSpeed(
        plan: TransitionPlan?,
        progress: Float,
        userSpeed: Float = 1f,
    ): Float {
        val base = userSpeed.coerceIn(0.25f, 4f)
        val ratio = plan?.incomingTempoRatio ?: return base
        if (!ratio.isFinite() || ratio <= 0f) return base
        val targetMatchedSpeed = (base * ratio).coerceIn(0.25f, 4f)
        val p = progress.coerceIn(0f, 1f)
        // Hold tempo lock through the core overlap, then relax smoothly back to base speed.
        val releaseT =
            if (p <= 0.75f) {
                0f
            } else {
                ((p - 0.75f) / 0.25f).coerceIn(0f, 1f)
            }
        return targetMatchedSpeed + (base - targetMatchedSpeed) * releaseT
    }

    /**
     * Snaps a target outgoing cue timestamp to the nearest beat boundary in [beatGrid]
     * (preferring downbeats when available).
     */
    fun alignToNearestBeatMs(
        targetMs: Long,
        beatGrid: BeatGrid?,
        preferDownbeat: Boolean = true,
    ): Long {
        if (beatGrid == null || beatGrid.beats.isEmpty()) return targetMs.coerceAtLeast(0L)
        val candidates =
            if (preferDownbeat) {
                beatGrid.downbeats.ifEmpty { beatGrid.beats }
            } else {
                beatGrid.beats
            }
        return candidates.minBy { abs(it.timestampMs - targetMs) }.timestampMs.coerceAtLeast(0L)
    }

    /**
     * Computes instantaneous phase offset (in ms) between outgoing and incoming beat grids
     * mapped into `[-period/2, +period/2]`. Returns `null` if either grid is missing.
     */
    fun phaseDriftMs(
        outgoingPositionMs: Long,
        outgoingGrid: BeatGrid?,
        incomingPositionMs: Long,
        incomingGrid: BeatGrid?,
        incomingTempoRatio: Float = 1f,
    ): Long? {
        if (outgoingGrid == null || incomingGrid == null) return null
        if (!incomingTempoRatio.isFinite() || incomingTempoRatio <= 0f) return null

        val outPeriodMs = 60_000.0 / outgoingGrid.bpm
        val inPeriodMs = (60_000.0 / incomingGrid.bpm) / incomingTempoRatio
        if (outPeriodMs <= 0.0 || inPeriodMs <= 0.0) return null

        val outPhase = positiveModulo((outgoingPositionMs - outgoingGrid.firstDownbeatMs).toDouble(), outPeriodMs) / outPeriodMs
        val inPhase = positiveModulo((incomingPositionMs - incomingGrid.firstDownbeatMs).toDouble(), inPeriodMs) / inPeriodMs

        var deltaPhase = inPhase - outPhase
        if (deltaPhase > 0.5) deltaPhase -= 1.0
        if (deltaPhase < -0.5) deltaPhase += 1.0
        return (deltaPhase * outPeriodMs).toLong()
    }

    /**
     * Returns true when [outgoingPositionMs] has reached or entered the transition window
     * for [plan], using actual playback timestamps.
     */
    fun shouldBeginTransition(
        outgoingPositionMs: Long,
        plan: TransitionPlan,
    ): Boolean = plan.transitionDurationMs > 0L && outgoingPositionMs >= plan.outgoingCueMs

    private fun positiveModulo(
        value: Double,
        modulus: Double,
    ): Double {
        val mod = value % modulus
        return if (mod < 0.0) mod + modulus else mod
    }
}
