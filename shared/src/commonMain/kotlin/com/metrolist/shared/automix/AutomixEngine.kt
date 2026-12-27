/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.automix

import com.metrolist.shared.model.SongItem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin DSP port of the core transition algorithms from
 * VertexSelection/automix-engine (32-beat phrase alignment, autocorrelation tempo pairing,
 * vocal-gap detection, cue-synchronous or two-stage vocal reveal, 6.48s smoothstep tempo
 * release, outgoing fill floor, frequency staging, loudness smoothing, and drum-grid QA).
 */
object AutomixEngine {
    const val ANALYSIS_SAMPLE_RATE = 22_050
    const val ONSET_HOP_LENGTH = 512
    const val PULSES_PER_BAR = 4
    const val AUTO_TRANSITION_BARS = 0
    const val DEFAULT_TRANSITION_BARS = 8
    const val MIN_TRANSITION_BARS = 1
    const val MAX_TRANSITION_BARS = 64
    val TRANSITION_BAR_OPTIONS = listOf(1, 2, 3, 4, 6, 8, 10, 12, 16, 18, 20, 24, 28, 32, 36, 40, 44, 48, 52, 56, 60, 64)
    val TRANSITION_BAR_SETTING_OPTIONS = listOf(AUTO_TRANSITION_BARS) + TRANSITION_BAR_OPTIONS
    const val MAX_TRANSITION_DURATION_SECONDS = 180.0
    const val MAX_TRANSITION_DURATION_MS = 180_000L
    const val TRANSITION_PULSES = DEFAULT_TRANSITION_BARS * PULSES_PER_BAR
    const val DEFAULT_TEMPO_RELEASE_SECONDS = 6.48
    const val RELEASE_CONTROL_POINTS = 16
    const val DEFAULT_CUE_SENSITIVITY = 0.6

    const val MIN_TEMPO_BPM = 70.0
    const val MAX_TEMPO_BPM = 135.0
    const val TEMPO_CENTRALITY_BPM = 100.0
    const val TEMPO_COMPATIBILITY_WEIGHT = 2.5
    const val TEMPO_CENTRALITY_WEIGHT = 0.12

    const val VOCAL_LINE_FRAME_SECONDS = 0.05
    const val VOCAL_LINE_MIN_GAP_SECONDS = 0.04
    const val VOCAL_LINE_MIN_ACTIVE_SECONDS = 0.75
    const val VOCAL_LINE_LOOKAHEAD_SECONDS = 30.0
    const val VOCAL_LINE_MAX_WAIT_AFTER_RELEASE_SECONDS = 1.5
    const val VOCAL_REVEAL_MIN_LEAD_SECONDS = 0.55
    const val VOCAL_REVEAL_MAX_LEAD_SECONDS = 1.60
    const val VOCAL_REVEAL_MIN_TAIL_SECONDS = 0.45
    const val VOCAL_REVEAL_MAX_TAIL_SECONDS = 0.80
    const val VOCAL_REVEAL_LINE_GAIN_MIN = 0.32
    const val VOCAL_REVEAL_LINE_GAIN_MAX = 0.52

    const val CUE_VOCAL_MAX_ONSET_DISTANCE_SECONDS = 0.40
    const val CUE_VOCAL_MIN_QUIET_SECONDS = 0.25
    const val CUE_VOCAL_MIN_ACTIVE_SECONDS = 0.60
    const val CUE_VOCAL_MIN_RISE_DB = 10.0
    const val CUE_VOCAL_MIN_TRANSITION_FRACTION = 0.45
    const val CUE_VOCAL_MIN_PLAYBACK_RATE = 0.82
    const val CUE_VOCAL_MAX_PLAYBACK_RATE = 1.18
    const val CUE_VOCAL_FADE_LEAD_SECONDS = 0.06
    const val CUE_VOCAL_FADE_TAIL_SECONDS = 0.04

    const val OUTGOING_FILL_TARGET_DB_BELOW_INCOMING = 6.0
    const val OUTGOING_FILL_MIN_GAIN = 0.28f
    const val OUTGOING_FILL_MAX_GAIN = 0.65f
    const val DRUM_QA_P90_PULSE_FRACTION = 0.32

    fun smoothRamp(
        position: Float,
        start: Float,
        end: Float,
        low: Float,
        high: Float,
    ): Float {
        if (end <= start) return if (position < end) low else high
        val x = ((position - start) / (end - start)).coerceIn(0f, 1f)
        val eased = x * x * (3f - 2f * x)
        return low + (high - low) * eased
    }

    fun fadeIn(
        position: Float,
        start: Float,
        end: Float,
    ): Float {
        val x = smoothRamp(position, start, end, 0f, 1f)
        return sin(0.5 * PI * x).toFloat().coerceIn(0f, 1f)
    }

    fun fadeOut(
        position: Float,
        start: Float,
        end: Float,
    ): Float {
        val x = smoothRamp(position, start, end, 0f, 1f)
        return cos(0.5 * PI * x).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Multi-band positive log-energy flux emphasizing kick/bass (60%), hi-hat/snare (22%), and
     * full-band (18%) transients. Noise-gates silent frames at -48 dB so quiet background
     * fluctuations never masquerade as drum attacks, then subtracts local moving average.
     */
    fun computeMultiBandFluxOnset(profile: AutomixTrackProfile): FloatArray {
        val n = min(min(profile.fullRmsDb.size, profile.lowBandDb.size), profile.highBandDb.size)
        if (n < 4) return profile.onsetStrength
        val floorDb = -48f
        val raw = FloatArray(n)
        for (i in 1 until n) {
            val lowNow = max(floorDb, profile.lowBandDb[i])
            val lowPrev = max(floorDb, profile.lowBandDb[i - 1])
            val highNow = max(floorDb, profile.highBandDb[i])
            val highPrev = max(floorDb, profile.highBandDb[i - 1])
            val fullNow = max(floorDb, profile.fullRmsDb[i])
            val fullPrev = max(floorDb, profile.fullRmsDb[i - 1])
            val dLow = max(0f, lowNow - lowPrev)
            val dHigh = max(0f, highNow - highPrev)
            val dFull = max(0f, fullNow - fullPrev)
            raw[i] = 0.60f * dLow + 0.22f * dHigh + 0.18f * dFull
        }
        return adaptiveLocalFlux(raw, profile.frameSeconds, windowSeconds = 0.40, thresholdScale = 0.85f)
    }

    /** Dedicated low-band kick transient flux (noise-gated at -45 dB) to anchor tempo against vocal/synth clutter. */
    fun computeKickFluxOnset(profile: AutomixTrackProfile): FloatArray {
        val n = profile.lowBandDb.size
        if (n < 4) return FloatArray(0)
        val floorDb = -45f
        val raw = FloatArray(n)
        for (i in 1 until n) {
            val now = max(floorDb, profile.lowBandDb[i])
            val prev = max(floorDb, profile.lowBandDb[i - 1])
            raw[i] = max(0f, now - prev)
        }
        return adaptiveLocalFlux(raw, profile.frameSeconds, windowSeconds = 0.45, thresholdScale = 0.90f)
    }

    private fun adaptiveLocalFlux(
        raw: FloatArray,
        frameSeconds: Double,
        windowSeconds: Double,
        thresholdScale: Float,
    ): FloatArray {
        val n = raw.size
        val win = max(4, (windowSeconds / frameSeconds.coerceAtLeast(0.005)).roundToInt())
        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) prefix[i + 1] = prefix[i] + raw[i]
        val flux = FloatArray(n)
        for (i in 0 until n) {
            val lo = max(0, i - win)
            val hi = min(n, i + win + 1)
            val localAvg = ((prefix[hi] - prefix[lo]) / max(1, hi - lo)).toFloat()
            flux[i] = max(0f, raw[i] - thresholdScale * localAvg)
        }
        return flux
    }

    /**
     * Estimate a single track's canonical BPM independently using noise-gated multi-band +
     * kick-band variance-normalized Pearson autocorrelation, harmonic comb scoring,
     * half/double-time pulse-train phase verification, and a 0.05 BPM fine refinement sweep.
     */
    fun estimateTrackTempo(profile: AutomixTrackProfile): AutomixCachedTempo? {
        val flux = computeMultiBandFluxOnset(profile)
        val kickFlux = computeKickFluxOnset(profile)
        val n = flux.size
        val minFrames = max(80, (4.0 / profile.frameSeconds.coerceAtLeast(0.005)).roundToInt())
        if (n < minFrames || profile.frameSeconds <= 0.0) return null

        val frameRate = 1.0 / profile.frameSeconds
        val minBpm = 62.0
        val maxBpm = 180.0
        val minLag = max(2, floor(frameRate * 60.0 / maxBpm).toInt())
        val maxLag = min(n / 2 - 1, ceil(frameRate * 60.0 / minBpm).toInt())
        if (maxLag <= minLag) return null

        val maxAcfLag = min(n - 1, maxLag * 2 + 2)
        val multiAcf = normalizedAcf(flux, max(1, minLag / 2), maxAcfLag) ?: return null
        val kickAcf = if (kickFlux.size == n) normalizedAcf(kickFlux, max(1, minLag / 2), maxAcfLag) else null
        val acf =
            if (kickAcf != null) {
                DoubleArray(maxAcfLag + 1) { 0.65 * multiAcf[it] + 0.35 * kickAcf[it] }
            } else {
                multiAcf
            }

        fun acfAt(lag: Double): Double {
            if (lag < 1.0 || lag >= maxAcfLag) return 0.0
            val lo = floor(lag).toInt()
            val hi = min(maxAcfLag, lo + 1)
            return acf[lo] + (acf[hi] - acf[lo]) * (lag - lo)
        }

        // Phase-locked pulse-train score normalized against mean onset energy.
        val fluxMean = flux.average().coerceAtLeast(1e-6)
        val kickMean = if (kickFlux.size == n) kickFlux.average().coerceAtLeast(1e-6) else 1.0
        fun pulseAlignmentScore(bpm: Double): Double {
            val period = frameRate * 60.0 / bpm
            if (period < 4.0 || period > n * 0.4) return 0.0
            val phaseSteps = min(period.roundToInt(), 96).coerceAtLeast(8)
            var best = 0.0
            for (p in 0 until phaseSteps) {
                val offset = p * (period / phaseSteps)
                var sumMulti = 0.0
                var sumKick = 0.0
                var count = 0
                var pos = offset
                while (pos < n) {
                    val idx = pos.roundToInt().coerceIn(0, n - 1)
                    // Small ±1 frame tolerance handles slight human swing and Opus framing jitter.
                    var mPeak = flux[idx]
                    if (idx > 0 && flux[idx - 1] > mPeak) mPeak = flux[idx - 1]
                    if (idx + 1 < n && flux[idx + 1] > mPeak) mPeak = flux[idx + 1]
                    sumMulti += mPeak
                    if (kickFlux.size == n) {
                        var kPeak = kickFlux[idx]
                        if (idx > 0 && kickFlux[idx - 1] > kPeak) kPeak = kickFlux[idx - 1]
                        if (idx + 1 < n && kickFlux[idx + 1] > kPeak) kPeak = kickFlux[idx + 1]
                        sumKick += kPeak
                    }
                    count++
                    pos += period
                }
                if (count >= 4) {
                    val multiNorm = (sumMulti / count) / fluxMean
                    val kickNorm = if (kickFlux.size == n) (sumKick / count) / kickMean else multiNorm
                    val combined = 0.55 * multiNorm + 0.45 * kickNorm
                    if (combined > best) best = combined
                }
            }
            return best
        }

        fun combScore(bpm: Double): Double {
            val lag = frameRate * 60.0 / bpm
            if (lag < minLag || lag > maxLag) return 0.0
            val octDist = ln(bpm / 120.0) / ln(2.0)
            // Broad 0.85-octave prior avoids pulling hip-hop/DnB into 120 BPM.
            val prior = exp(-0.5 * (octDist / 0.85) * (octDist / 0.85))
            val harmonic =
                acfAt(lag) +
                    0.50 * acfAt(lag * 2.0) +
                    0.25 * acfAt(lag * 0.5) +
                    0.15 * acfAt(lag * 3.0)
            return harmonic * prior
        }

        // Dense 0.5 BPM grid eliminates integer-lag quantization error.
        val steps = ((maxBpm - minBpm) * 2.0).roundToInt()
        val gridBpms = DoubleArray(steps + 1) { minBpm + 0.5 * it }
        val gridScores = DoubleArray(steps + 1) { combScore(gridBpms[it]) }

        val peaks = mutableListOf<Pair<Double, Double>>()
        var bestIdx = 0
        for (i in gridScores.indices) {
            if (gridScores[i] > gridScores[bestIdx]) bestIdx = i
            if (i in 1 until gridScores.lastIndex &&
                gridScores[i] > gridScores[i - 1] &&
                gridScores[i] >= gridScores[i + 1] &&
                gridScores[i] > 0.0
            ) {
                peaks += gridBpms[i] to gridScores[i]
            }
        }
        val initialBpm = gridBpms[bestIdx]
        val initialScore = gridScores[bestIdx]
        if (initialScore <= 1e-6) return null

        // Verify top peaks + half/double-time octaves with pulse-train phase alignment.
        val verifySet = LinkedHashSet<Double>()
        peaks.sortedByDescending { it.second }.take(3).forEach { (b, _) ->
            verifySet += b
            if (b * 0.5 >= minBpm) verifySet += b * 0.5
            if (b * 2.0 <= maxBpm) verifySet += b * 2.0
        }
        if (verifySet.isEmpty()) verifySet += initialBpm

        var bestBpm = initialBpm
        var bestJoint = Double.NEGATIVE_INFINITY
        var bestPhaseAlign = 0.0
        for (candidate in verifySet) {
            val comb = combScore(candidate)
            val align = pulseAlignmentScore(candidate)
            val joint = comb * (0.65 + 0.35 * (align / 3.0).coerceIn(0.0, 1.5))
            if (joint > bestJoint) {
                bestJoint = joint
                bestBpm = candidate
                bestPhaseAlign = align
            }
        }

        // Fine 0.05 BPM sweep (±1.2 BPM) locking exact fractional tempo to kick phase.
        val anchorBpm = bestBpm
        for (k in -24..24) {
            val probe = (anchorBpm + 0.05 * k).coerceIn(minBpm, maxBpm)
            val comb = combScore(probe)
            val align = pulseAlignmentScore(probe)
            val joint = comb * (0.65 + 0.35 * (align / 3.0).coerceIn(0.0, 1.5))
            if (joint > bestJoint) {
                bestJoint = joint
                bestBpm = probe
                bestPhaseAlign = align
            }
        }

        val medScore = median(gridScores.map { it }) + 1e-9
        val snrConf = ((combScore(bestBpm) / medScore - 1.0) / 4.0).coerceIn(0.0, 1.0)
        val phaseConf = ((bestPhaseAlign - 1.2) / 2.2).coerceIn(0.0, 1.0)
        val confidence = (0.60 * snrConf + 0.40 * phaseConf).coerceIn(0.0, 1.0)
        val topScore = peaks.maxOfOrNull { it.second }?.takeIf { it > 0.0 } ?: initialScore
        val topCandidates =
            (peaks.ifEmpty { listOf(bestBpm to topScore) })
                .sortedByDescending { it.second }
                .take(8)
                .map { (b, s) -> AutomixTempoCandidate(bpm = b, strength = (s / topScore).coerceIn(0.0, 1.0)) }

        return AutomixCachedTempo(
            bpm = (bestBpm * 10.0).roundToInt() / 10.0,
            confidence = confidence,
            analyzedFrames = n,
            candidates = topCandidates,
            source = profile.source,
        )
    }

    private fun normalizedAcf(
        signal: FloatArray,
        minLag: Int,
        maxLag: Int,
    ): DoubleArray? {
        val n = signal.size
        val mean = signal.average()
        val centered = DoubleArray(n) { signal[it] - mean }
        var variance = 0.0
        for (v in centered) variance += v * v
        variance /= n
        if (variance < 1e-8) return null
        val acf = DoubleArray(maxLag + 1)
        for (lag in minLag..maxLag) {
            val count = n - lag
            if (count <= 0) break
            var acc = 0.0
            for (i in 0 until count) acc += centered[i] * centered[i + lag]
            acf[lag] = max(0.0, acc / (count * variance))
        }
        return acf
    }

    /** Whether a transition style relies on beat-grid alignment and tempo stretching. */
    fun isBeatLockedMode(mode: AutomixTransitionMode): Boolean =
        when (mode) {
            AutomixTransitionMode.AUTO,
            AutomixTransitionMode.STEM_AWARE,
            AutomixTransitionMode.CLUB_BASS_SWAP,
            AutomixTransitionMode.HARMONIC_GLIDE,
            AutomixTransitionMode.PHRASE_CUT,
            AutomixTransitionMode.DROP_CUT,
            AutomixTransitionMode.VOCAL_HANDOFF,
            AutomixTransitionMode.FILTER_SWEEP,
            AutomixTransitionMode.LOOP_MIX,
            AutomixTransitionMode.LOOP_ROLL,
            AutomixTransitionMode.HYPE_LOOP_ROLL,
            AutomixTransitionMode.THUNDER_DROP,
            -> true
            AutomixTransitionMode.SMOOTH_BLEND,
            AutomixTransitionMode.ECHO_OUT,
            AutomixTransitionMode.DUB_THROW,
            AutomixTransitionMode.REVERB_WASH,
            AutomixTransitionMode.REWIND_WASH,
            AutomixTransitionMode.VINYL_BACKSPIN,
            AutomixTransitionMode.DOPPLER_PASS,
            AutomixTransitionMode.DOWNLIFTER,
            AutomixTransitionMode.FADE_TO_FAR,
            -> false
        }

    /** Whether a transition style records audio into the shared loop/rewind/pitch-glide ring buffer. */
    fun usesLoopBuffer(mode: AutomixTransitionMode): Boolean =
        mode == AutomixTransitionMode.LOOP_MIX ||
            mode == AutomixTransitionMode.LOOP_ROLL ||
            mode == AutomixTransitionMode.HYPE_LOOP_ROLL ||
            mode == AutomixTransitionMode.REWIND_WASH ||
            mode == AutomixTransitionMode.VINYL_BACKSPIN ||
            mode == AutomixTransitionMode.DOPPLER_PASS ||
            mode == AutomixTransitionMode.DOWNLIFTER

    private data class TrackAcousticSummary(
        val meanFullDb: Double,
        val bassRatioDb: Double,
        val highRatioDb: Double,
        val vocalActiveFraction: Double,
        val dynamicRangeDb: Double,
        val tailDropDb: Double,
    )

    private fun summarizeTrack(profile: AutomixTrackProfile?): TrackAcousticSummary? {
        if (profile == null || profile.capturedFrames < 40) return null
        val n =
            min(
                min(profile.fullRmsDb.size, profile.lowBandDb.size),
                min(profile.vocalBandDb.size, profile.highBandDb.size),
            )
        if (n < 40) return null
        var sumFull = 0.0
        var sumBassDelta = 0.0
        var sumHighDelta = 0.0
        var vocalActive = 0
        for (i in 0 until n) {
            val full = profile.fullRmsDb[i]
            sumFull += full
            sumBassDelta += (profile.lowBandDb[i] - full)
            sumHighDelta += (profile.highBandDb[i] - full)
            if (profile.vocalBandDb[i] >= full - 8f && full > -42f) {
                vocalActive++
            }
        }
        val meanFull = sumFull / n
        var varianceSum = 0.0
        for (i in 0 until n) {
            val d = profile.fullRmsDb[i] - meanFull
            varianceSum += d * d
        }
        val tailLen = max(10, n / 5)
        var tailSum = 0.0
        for (i in (n - tailLen) until n) {
            tailSum += profile.fullRmsDb[i]
        }
        val tailMean = tailSum / tailLen
        return TrackAcousticSummary(
            meanFullDb = meanFull,
            bassRatioDb = sumBassDelta / n,
            highRatioDb = sumHighDelta / n,
            vocalActiveFraction = vocalActive.toDouble() / n,
            dynamicRangeDb = sqrt(varianceSum / n),
            tailDropDb = (meanFull - tailMean).coerceIn(-6.0, 24.0),
        )
    }

    /**
     * Score all 20 concrete transition styles using tempo spread, tempo direction,
     * rhythmic confidence, bass weight, percussion/high brightness, vocal overlap,
     * dynamic range, ending energy drop, energy delta, and requested bar length.
     */
    fun selectBestTransitionMode(
        requestedMode: AutomixTransitionMode,
        outgoingBpm: Double,
        incomingBpm: Double,
        outgoingConfidence: Double,
        incomingConfidence: Double,
        bothAnalyzed: Boolean,
        transitionBars: Int = DEFAULT_TRANSITION_BARS,
        outgoingProfile: AutomixTrackProfile? = null,
        incomingProfile: AutomixTrackProfile? = null,
        keyCompatibility: AutomixKeyCompatibility = AutomixKeyCompatibility.UNKNOWN,
    ): Pair<AutomixTransitionMode, String> {
        if (requestedMode != AutomixTransitionMode.AUTO) {
            return requestedMode to "manual"
        }
        if (!bothAnalyzed || outgoingBpm <= 0.0 || incomingBpm <= 0.0) {
            return AutomixTransitionMode.SMOOTH_BLEND to "awaiting_analysis"
        }
        val spread = abs(ln(outgoingBpm / incomingBpm))
        val tempoDelta = incomingBpm - outgoingBpm
        val minConf = min(outgoingConfidence, incomingConfidence)
        val avgConf = 0.5 * (outgoingConfidence + incomingConfidence)
        val outSummary = summarizeTrack(outgoingProfile)
        val inSummary = summarizeTrack(incomingProfile)
        val energyDeltaDb =
            if (outSummary != null && inSummary != null) inSummary.meanFullDb - outSummary.meanFullDb else 0.0
        val minBassRatioDb =
            if (outSummary != null && inSummary != null) min(outSummary.bassRatioDb, inSummary.bassRatioDb) else -9.0
        val avgHighRatioDb =
            if (outSummary != null && inSummary != null) 0.5 * (outSummary.highRatioDb + inSummary.highRatioDb) else -10.0
        val avgDynamicDb =
            if (outSummary != null && inSummary != null) 0.5 * (outSummary.dynamicRangeDb + inSummary.dynamicRangeDb) else 6.0
        val outTailDropDb = outSummary?.tailDropDb ?: 0.0
        val outVocalActive = outSummary?.vocalActiveFraction ?: 0.0
        val inVocalActive = inSummary?.vocalActiveFraction ?: 0.0
        val hasFixedBars = transitionBars > AUTO_TRANSITION_BARS
        val shortBars = hasFixedBars && transitionBars <= 3
        val mediumBars = hasFixedBars && transitionBars in 4..10
        val longBars = hasFixedBars && transitionBars >= 12
        val clubReady = minBassRatioDb >= -6.0 && minConf >= 0.36
        val beatSafe = spread <= 0.14 && minConf >= 0.28
        val brightPercussive = avgHighRatioDb >= -9.5

        // Helper for scoring candidates cleanly (higher = better acoustic fit).
        val scored = ArrayList<Triple<AutomixTransitionMode, Double, String>>(20)
        fun candidate(
            mode: AutomixTransitionMode,
            score: Double,
            reason: String,
        ) {
            scored += Triple(mode, score, reason)
        }

        // 1. Beat-locked precision blends
        candidate(
            AutomixTransitionMode.STEM_AWARE,
            score =
                6.2 +
                    (if (spread <= 0.05) 3.0 else if (spread <= 0.08) 1.0 else -6.0) +
                    minConf * 3.0 +
                    (if (outVocalActive in 0.25..0.55 || inVocalActive in 0.25..0.55) 1.0 else 0.0) +
                    (if (shortBars) -4.0 else 0.0),
            reason = "matched_tempo_beat",
        )
        candidate(
            AutomixTransitionMode.CLUB_BASS_SWAP,
            score =
                5.4 +
                    (if (spread <= 0.07) 3.2 else -7.0) +
                    (if (clubReady) 3.4 else -3.5) +
                    (if (avgDynamicDb <= 7.0) 0.9 else -0.5) +
                    (if (shortBars) -4.5 else if (longBars) 1.0 else 0.0),
            reason = "club_bass_matched",
        )
        candidate(
            AutomixTransitionMode.HARMONIC_GLIDE,
            score =
                5.0 +
                    (if (spread <= 0.045) 3.5 else if (spread <= 0.08) 1.4 else -6.5) +
                    (if (avgDynamicDb >= 6.5) 1.5 else 0.0) +
                    (if (minBassRatioDb < -5.5) 1.2 else -0.4) +
                    (if (longBars) 2.2 else if (shortBars) -5.0 else 0.0),
            reason = if (longBars || !hasFixedBars) "long_harmonic_glide" else "close_melodic_glide",
        )
        candidate(
            AutomixTransitionMode.FILTER_SWEEP,
            score =
                5.1 +
                    (if (spread <= 0.09) 2.6 else -5.5) +
                    minConf * 1.8 +
                    (if (brightPercussive) 1.5 else 0.0) +
                    (if (energyDeltaDb in -1.5..2.0) 1.0 else 0.0) +
                    (if (longBars) 2.0 else if (shortBars) -4.0 else 0.0),
            reason = "smooth_filter_sweep",
        )
        candidate(
            AutomixTransitionMode.VOCAL_HANDOFF,
            score =
                4.8 +
                    (if (beatSafe) 2.4 else -5.0) +
                    (if (outVocalActive >= 0.45 && inVocalActive >= 0.45) 4.6 else if (outVocalActive >= 0.42) 1.5 else -3.0) +
                    (if (shortBars) -3.5 else 0.0),
            reason = "vocal_overlap_handoff",
        )
        candidate(
            AutomixTransitionMode.LOOP_MIX,
            score =
                5.0 +
                    (if (spread in 0.045..0.09) 3.1 else if (spread <= 0.09) 1.8 else -6.0) +
                    minConf * 2.2 +
                    (if (brightPercussive) 1.0 else 0.0) +
                    (if (outTailDropDb >= 3.5) 0.9 else 0.0) +
                    (if (shortBars) -4.0 else 0.0),
            reason = "close_tempo_loop",
        )
        candidate(
            AutomixTransitionMode.LOOP_ROLL,
            score =
                4.4 +
                    (if (spread <= 0.09) 2.5 else -6.0) +
                    minConf * 2.2 +
                    (if (energyDeltaDb in 0.8..2.6 && brightPercussive) 3.0 else -1.0) +
                    (if (shortBars) -2.5 else if (mediumBars) 1.0 else 0.0),
            reason = "moderate_build_roll",
        )
        candidate(
            AutomixTransitionMode.HYPE_LOOP_ROLL,
            score =
                4.2 +
                    (if (spread <= 0.075) 2.8 else -7.0) +
                    (if (clubReady && energyDeltaDb >= 2.2) 4.2 else -2.5) +
                    (if (tempoDelta >= 2.0) 1.2 else 0.0) +
                    (if (shortBars) -2.0 else if (longBars) -1.5 else 0.5),
            reason = "rising_drop_roll",
        )
        candidate(
            AutomixTransitionMode.PHRASE_CUT,
            score =
                4.9 +
                    (if (spread in 0.08..0.14 && minConf >= 0.30) 3.4 else -2.0) +
                    (if (outTailDropDb in 1.5..4.5) 0.8 else 0.0) +
                    (if (beatSafe) 1.5 else -5.5),
            reason = "moderate_tempo_phrase",
        )
        candidate(
            AutomixTransitionMode.DROP_CUT,
            score =
                4.2 +
                    (if (shortBars) 5.0 else -1.5) +
                    (if (spread <= 0.09 && minConf >= 0.35) 2.8 else -5.0) +
                    (if (energyDeltaDb in -1.0..1.5) 1.2 else 0.0),
            reason = "short_beat_drop",
        )
        candidate(
            AutomixTransitionMode.THUNDER_DROP,
            score =
                4.3 +
                    (if (spread <= 0.14 && minConf >= 0.32) 2.5 else -5.5) +
                    (if (energyDeltaDb >= 1.8) 3.4 else -1.5) +
                    (if (shortBars) 2.8 else if (mediumBars) 0.8 else -1.5),
            reason = if (shortBars) "short_energy_drop" else "rising_energy_drop",
        )

        // 2. Free-tempo expressive / wide-spread / ambient styles
        candidate(
            AutomixTransitionMode.ECHO_OUT,
            score =
                4.8 +
                    (if (spread in 0.14..0.22) 3.4 else if (spread > 0.22) 1.0 else -1.2) +
                    (if (outVocalActive >= 0.30 && outVocalActive < 0.48) 1.2 else 0.0) +
                    (if (shortBars) -1.5 else 0.0),
            reason = "wide_tempo_echo",
        )
        candidate(
            AutomixTransitionMode.DUB_THROW,
            score =
                4.6 +
                    (if (shortBars && spread <= 0.18) 4.2 else 0.0) +
                    (if (spread in 0.12..0.22 && outVocalActive >= 0.38) 3.6 else -1.0) +
                    (if (minBassRatioDb >= -7.0 && brightPercussive) 0.8 else 0.0),
            reason = if (shortBars) "short_dub_throw" else "wide_vocal_dub_throw",
        )
        candidate(
            AutomixTransitionMode.REVERB_WASH,
            score =
                4.9 +
                    (if (spread > 0.22 && energyDeltaDb > -2.5 && energyDeltaDb < 2.2) 3.8 else 0.0) +
                    (if (minConf < 0.28 && energyDeltaDb > -1.5) 3.6 else 0.0) +
                    (if (outTailDropDb >= 4.0) 1.2 else 0.0) +
                    (if (shortBars) -3.5 else 0.0),
            reason = if (spread > 0.22) "wide_tempo_wash" else "low_rhythm_wash",
        )
        candidate(
            AutomixTransitionMode.REWIND_WASH,
            score =
                4.2 +
                    (if (spread > 0.18 && outTailDropDb < 2.5 && energyDeltaDb in 0.5..2.2) 4.0 else -1.5) +
                    (if (avgConf >= 0.25 && minConf < 0.38) 1.0 else 0.0) +
                    (if (shortBars) 1.5 else if (longBars) -2.5 else 0.0),
            reason = "energetic_rewind_wash",
        )
        candidate(
            AutomixTransitionMode.VINYL_BACKSPIN,
            score =
                4.1 +
                    (if (shortBars && !beatSafe) 4.8 else 0.0) +
                    (if (spread > 0.20 && energyDeltaDb >= 2.0) 4.4 else -1.5) +
                    (if (longBars) -3.0 else 0.0),
            reason = if (shortBars) "short_tempo_backspin" else "wide_tempo_backspin",
        )
        candidate(
            AutomixTransitionMode.DOPPLER_PASS,
            score =
                4.4 +
                    (if (spread in 0.14..0.24 && minConf < 0.28) 4.2 else -1.0) +
                    (if (avgDynamicDb >= 7.5 && spread > 0.12) 1.4 else 0.0) +
                    (if (shortBars) -2.5 else 0.0),
            reason = "soft_rhythm_doppler",
        )
        candidate(
            AutomixTransitionMode.DOWNLIFTER,
            score =
                4.6 +
                    (if (spread > 0.14 && (tempoDelta <= -8.0 || energyDeltaDb <= -2.0)) 4.4 else -1.5) +
                    (if (outTailDropDb >= 3.0 && energyDeltaDb <= -1.0) 1.4 else 0.0) +
                    (if (shortBars) -2.5 else 0.0),
            reason = "falling_energy_downlifter",
        )
        candidate(
            AutomixTransitionMode.FADE_TO_FAR,
            score =
                4.7 +
                    (if (minConf < 0.28 && energyDeltaDb <= -1.5) 4.2 else -0.8) +
                    (if (outTailDropDb >= 5.0 && tempoDelta <= 0.0) 2.2 else 0.0) +
                    (if (shortBars) -3.0 else 0.0),
            reason = "low_rhythm_fade_far",
        )
        candidate(
            AutomixTransitionMode.SMOOTH_BLEND,
            score =
                5.0 +
                    (if (minConf < 0.30 && spread <= 0.14 && outTailDropDb >= 3.0) 2.8 else 0.0) +
                    (if (outTailDropDb >= 6.0 && abs(energyDeltaDb) <= 1.2) 1.6 else 0.0) +
                    (if (spread > 0.20) -1.0 else 0.0),
            reason = "smooth_natural_fade",
        )

        val adjusted =
            when (keyCompatibility) {
                AutomixKeyCompatibility.PERFECT_MATCH,
                AutomixKeyCompatibility.RELATIVE_MATCH,
                AutomixKeyCompatibility.HARMONIC,
                -> scored.map { (mode, score, reason) ->
                    val bonus =
                        when (mode) {
                            AutomixTransitionMode.HARMONIC_GLIDE -> 2.8
                            AutomixTransitionMode.STEM_AWARE -> 1.8
                            AutomixTransitionMode.FILTER_SWEEP -> 1.5
                            AutomixTransitionMode.CLUB_BASS_SWAP -> 1.4
                            AutomixTransitionMode.LOOP_MIX -> 1.0
                            AutomixTransitionMode.DROP_CUT,
                            AutomixTransitionMode.VINYL_BACKSPIN,
                            -> -1.0
                            else -> 0.0
                        }
                    val finalReason =
                        if (mode == AutomixTransitionMode.HARMONIC_GLIDE && bonus > 0.0) {
                            "harmonic_key_match"
                        } else {
                            reason
                        }
                    Triple(mode, score + bonus, finalReason)
                }

                AutomixKeyCompatibility.CLASH ->
                    scored.map { (mode, score, reason) ->
                        val delta =
                            when (mode) {
                                AutomixTransitionMode.HARMONIC_GLIDE -> -5.0
                                AutomixTransitionMode.FILTER_SWEEP -> -3.0
                                AutomixTransitionMode.STEM_AWARE -> -2.2
                                AutomixTransitionMode.LOOP_MIX -> -1.8
                                AutomixTransitionMode.CLUB_BASS_SWAP -> -1.2
                                AutomixTransitionMode.DROP_CUT -> 2.4
                                AutomixTransitionMode.DUB_THROW -> 2.2
                                AutomixTransitionMode.ECHO_OUT -> 2.2
                                AutomixTransitionMode.THUNDER_DROP -> 1.8
                                AutomixTransitionMode.VINYL_BACKSPIN -> 1.8
                                AutomixTransitionMode.REVERB_WASH -> 1.4
                                AutomixTransitionMode.PHRASE_CUT -> 1.4
                                AutomixTransitionMode.LOOP_ROLL -> 1.2
                                else -> 0.0
                            }
                        val finalReason = if (delta >= 1.8) "key_clash_avoid" else reason
                        Triple(mode, score + delta, finalReason)
                    }

                else -> scored
            }

        val winner = adjusted.maxByOrNull { it.second } ?: return AutomixTransitionMode.SMOOTH_BLEND to "smooth_natural_fade"
        return winner.first to winner.third
    }

    /**
     * Pick the best musical bar length from [TRANSITION_BAR_OPTIONS] for the selected
     * transition style, BPM, track durations, acoustic profile, and key compatibility.
     */
    fun selectBestTransitionBars(
        requestedBars: Int,
        selectedMode: AutomixTransitionMode,
        outgoingBpm: Double,
        outgoingDurationSeconds: Double,
        incomingDurationSeconds: Double,
        bothAnalyzed: Boolean,
        outgoingProfile: AutomixTrackProfile? = null,
        incomingProfile: AutomixTrackProfile? = null,
        keyCompatibility: AutomixKeyCompatibility = AutomixKeyCompatibility.UNKNOWN,
    ): Pair<Int, String> {
        if (requestedBars > AUTO_TRANSITION_BARS) {
            return requestedBars.coerceIn(MIN_TRANSITION_BARS, MAX_TRANSITION_BARS) to "manual"
        }
        if (!bothAnalyzed || outgoingBpm <= 0.0) {
            return DEFAULT_TRANSITION_BARS to "awaiting_analysis"
        }
        val minDuration = min(outgoingDurationSeconds, incomingDurationSeconds).coerceAtLeast(30.0)
        val secondsPerBar = (PULSES_PER_BAR * 60.0) / outgoingBpm.coerceIn(60.0, 180.0)
        // Keep Auto transitions at most 35% of the shorter track so short songs aren't overwhelmed.
        val maxFitBars = max(MIN_TRANSITION_BARS, floor((minDuration * 0.35) / secondsPerBar).toInt())
        val outSummary = summarizeTrack(outgoingProfile)
        val inSummary = summarizeTrack(incomingProfile)
        val avgVocal =
            if (outSummary != null && inSummary != null) {
                0.5 * (outSummary.vocalActiveFraction + inSummary.vocalActiveFraction)
            } else {
                0.0
            }
        val tailDrop = outSummary?.tailDropDb ?: 0.0

        val (rawIdealBars, reason) =
            when (selectedMode) {
                AutomixTransitionMode.DROP_CUT,
                AutomixTransitionMode.VINYL_BACKSPIN,
                AutomixTransitionMode.DUB_THROW,
                -> (if (minDuration < 110.0) 2 else 3) to "auto_bars_short_cut"

                AutomixTransitionMode.THUNDER_DROP,
                AutomixTransitionMode.REWIND_WASH,
                -> (if (minDuration >= 220.0) 6 else 4) to "auto_bars_build"

                AutomixTransitionMode.LOOP_ROLL,
                AutomixTransitionMode.HYPE_LOOP_ROLL,
                -> (if (minDuration >= 210.0) 6 else 4) to "auto_bars_build"

                AutomixTransitionMode.VOCAL_HANDOFF ->
                    (
                        when {
                            avgVocal >= 0.65 && minDuration >= 200.0 -> 12
                            avgVocal >= 0.45 -> 8
                            else -> 6
                        }
                    ) to "auto_bars_vocal"

                AutomixTransitionMode.ECHO_OUT,
                AutomixTransitionMode.PHRASE_CUT,
                -> (if (minDuration >= 220.0) 8 else if (minDuration >= 130.0) 6 else 4) to "auto_bars_phrase"

                AutomixTransitionMode.DOPPLER_PASS,
                AutomixTransitionMode.DOWNLIFTER,
                AutomixTransitionMode.REVERB_WASH,
                AutomixTransitionMode.FADE_TO_FAR,
                AutomixTransitionMode.SMOOTH_BLEND,
                -> (
                    when {
                        minDuration >= 260.0 && tailDrop >= 3.0 -> 12
                        minDuration >= 170.0 -> 8
                        else -> 6
                    }
                ) to "auto_bars_wash"

                AutomixTransitionMode.AUTO,
                AutomixTransitionMode.STEM_AWARE,
                AutomixTransitionMode.LOOP_MIX,
                -> (
                    when {
                        minDuration >= 300.0 -> 16
                        minDuration >= 200.0 -> 12
                        else -> 8
                    }
                ) to "auto_bars_groove"

                AutomixTransitionMode.CLUB_BASS_SWAP ->
                    (
                        when {
                            minDuration >= 360.0 -> 32
                            minDuration >= 260.0 -> 24
                            minDuration >= 190.0 -> 16
                            else -> 12
                        }
                    ) to "auto_bars_club"

                AutomixTransitionMode.FILTER_SWEEP,
                AutomixTransitionMode.HARMONIC_GLIDE,
                -> (
                    when {
                        minDuration >= 360.0 -> 32
                        minDuration >= 250.0 -> 24
                        minDuration >= 180.0 -> 16
                        else -> 10
                    }
                ) to "auto_bars_extended"
            }

        val idealBars =
            when (keyCompatibility) {
                AutomixKeyCompatibility.PERFECT_MATCH,
                AutomixKeyCompatibility.HARMONIC,
                AutomixKeyCompatibility.RELATIVE_MATCH,
                -> min(MAX_TRANSITION_BARS, (rawIdealBars * 1.25).roundToInt())
                AutomixKeyCompatibility.CLASH -> max(2, (rawIdealBars * 0.65).roundToInt())
                else -> rawIdealBars
            }
        val cappedIdeal = min(idealBars, maxFitBars)
        val snapped =
            TRANSITION_BAR_OPTIONS
                .filter { it <= maxFitBars }
                .minByOrNull { abs(it - cappedIdeal) }
                ?: MIN_TRANSITION_BARS
        val finalReason =
            when {
                cappedIdeal < idealBars -> "auto_bars_track_cap"
                keyCompatibility == AutomixKeyCompatibility.CLASH && idealBars < rawIdealBars -> "key_clash_avoid"
                else -> reason
            }
        return snapped to finalReason
    }

    /** Normalized autocorrelation peaks in [MIN_TEMPO_BPM, MAX_TEMPO_BPM]. */
    fun tempoCandidatesFromOnset(
        onset: FloatArray,
        sampleRate: Int,
        hopLength: Int,
    ): List<AutomixTempoCandidate> {
        if (onset.size < 8 || sampleRate <= 0 || hopLength <= 0) {
            return listOf(AutomixTempoCandidate(bpm = TEMPO_CENTRALITY_BPM, strength = 1.0))
        }
        val frameRate = sampleRate.toDouble() / hopLength.toDouble()
        val minLag = max(1, floor(frameRate * 60.0 / MAX_TEMPO_BPM).toInt())
        val maxLag = min(onset.size - 1, ceil(frameRate * 60.0 / MIN_TEMPO_BPM).toInt())
        if (maxLag <= minLag) {
            return listOf(AutomixTempoCandidate(bpm = TEMPO_CENTRALITY_BPM, strength = 1.0))
        }

        val mean = onset.average()
        val centered = DoubleArray(onset.size) { onset[it] - mean }
        val scores = DoubleArray(maxLag - minLag + 1)
        for (lag in minLag..maxLag) {
            var acc = 0.0
            val count = centered.size - lag
            for (i in 0 until count) {
                acc += centered[i] * centered[i + lag]
            }
            scores[lag - minLag] = if (count > 0) max(0.0, acc / count) else 0.0
        }

        val peaks = mutableListOf<Pair<Double, Double>>()
        for (idx in 1 until scores.size - 1) {
            if (scores[idx] > scores[idx - 1] && scores[idx] >= scores[idx + 1] && scores[idx] > 0.0) {
                val denom = scores[idx - 1] - 2.0 * scores[idx] + scores[idx + 1]
                val delta = if (abs(denom) > 1e-12) (0.5 * (scores[idx - 1] - scores[idx + 1]) / denom).coerceIn(-0.5, 0.5) else 0.0
                val lag = (minLag + idx + delta).coerceAtLeast(1.0)
                val bpm = (frameRate * 60.0 / lag).coerceIn(MIN_TEMPO_BPM, MAX_TEMPO_BPM)
                peaks += bpm to scores[idx]
            }
        }
        if (peaks.isEmpty()) {
            var bestIdx = 0
            for (idx in 1 until scores.size) {
                if (scores[idx] > scores[bestIdx]) bestIdx = idx
            }
            val bpm = (frameRate * 60.0 / (minLag + bestIdx)).coerceIn(MIN_TEMPO_BPM, MAX_TEMPO_BPM)
            peaks += bpm to max(scores[bestIdx], 1e-6)
        }

        val top = peaks.sortedByDescending { it.second }.take(8)
        val maxScore = top.maxOfOrNull { it.second }?.takeIf { it > 0.0 } ?: 1.0
        return top.map { (bpm, score) -> AutomixTempoCandidate(bpm = bpm, strength = score / maxScore) }
    }

    /** Align an incoming BPM to its closest half-time / normal / double-time octave relative to outgoing. */
    private fun octaveAlignedBpm(
        outgoingBpm: Double,
        incomingBpm: Double,
    ): Double {
        val candidates = listOf(incomingBpm * 0.5, incomingBpm, incomingBpm * 2.0)
        return candidates.minBy { abs(ln(outgoingBpm / it.coerceAtLeast(1.0))) }
    }

    /** Octave-aware automix-engine pair scoring balancing strength, tempo compatibility, and 100 BPM centrality. */
    fun selectTempoPair(
        outgoingCandidates: List<AutomixTempoCandidate>,
        incomingCandidates: List<AutomixTempoCandidate>,
    ): Pair<Double, Double> {
        val outList = outgoingCandidates.ifEmpty { listOf(AutomixTempoCandidate(TEMPO_CENTRALITY_BPM, 1.0)) }
        val inList = incomingCandidates.ifEmpty { listOf(AutomixTempoCandidate(TEMPO_CENTRALITY_BPM, 1.0)) }
        var bestScore = Double.NEGATIVE_INFINITY
        var bestPair = outList.first().bpm to inList.first().bpm
        for (out in outList) {
            for (inc in inList) {
                val alignedIn = octaveAlignedBpm(out.bpm, inc.bpm)
                val compatibility = abs(ln(out.bpm / alignedIn.coerceAtLeast(1.0)))
                val centrality = abs(ln(out.bpm / TEMPO_CENTRALITY_BPM)) + abs(ln(inc.bpm / TEMPO_CENTRALITY_BPM))
                val score =
                    out.strength + inc.strength -
                        TEMPO_COMPATIBILITY_WEIGHT * compatibility -
                        TEMPO_CENTRALITY_WEIGHT * centrality
                if (score > bestScore) {
                    bestScore = score
                    bestPair = out.bpm to alignedIn.coerceIn(MIN_TEMPO_BPM * 0.5, MAX_TEMPO_BPM * 2.0)
                }
            }
        }
        return bestPair
    }

    /**
     * Build a beat grid using Ellis (2007) Dynamic Programming beat tracking over the
     * onset envelope, then extrapolate smoothly to cover [durationSeconds].
     */
    fun trackBeats(
        onset: FloatArray,
        sampleRate: Int,
        hopLength: Int,
        tempoBpm: Double,
        durationSeconds: Double,
    ): AutomixBeatAnalysis {
        val safeBpm = tempoBpm.coerceIn(MIN_TEMPO_BPM * 0.5, MAX_TEMPO_BPM * 2.0)
        val beatPeriod = 60.0 / safeBpm
        val safeDuration = durationSeconds.coerceAtLeast(beatPeriod * 2)
        if (onset.size < 8 || sampleRate <= 0 || hopLength <= 0) {
            val grid = buildUniformBeats(0.0, safeDuration, beatPeriod)
            return AutomixBeatAnalysis(safeBpm, listOf(AutomixTempoCandidate(safeBpm, 1.0)), grid, safeDuration)
        }
        val frameSeconds = hopLength.toDouble() / sampleRate.toDouble()
        val periodFrames = max(2, (beatPeriod / frameSeconds).roundToInt())
        val n = min(onset.size, 6_000)

        // Smooth onset lightly with a 3-tap kernel and normalize for stable DP tightness weighting.
        val smooth = DoubleArray(n)
        for (i in 0 until n) {
            val left = if (i > 0) onset[i - 1].toDouble() else onset[i].toDouble()
            val right = if (i + 1 < n) onset[i + 1].toDouble() else onset[i].toDouble()
            smooth[i] = 0.25 * left + 0.50 * onset[i].toDouble() + 0.25 * right
        }
        val mean = smooth.average()
        var variance = 0.0
        for (v in smooth) variance += (v - mean) * (v - mean)
        val std = sqrt(variance / n).coerceAtLeast(1e-6)
        val normOnset = DoubleArray(n) { max(0.0, (smooth[it] - mean) / std) }

        val minStep = max(2, floor(periodFrames * 0.67).toInt())
        val maxStep = min(n - 1, ceil(periodFrames * 1.50).toInt())
        if (maxStep <= minStep || n <= maxStep + 1) {
            val grid = buildUniformBeats(0.0, safeDuration, beatPeriod)
            return AutomixBeatAnalysis(safeBpm, listOf(AutomixTempoCandidate(safeBpm, 1.0)), grid, safeDuration)
        }

        // Precompute log-period transition penalty (Ellis tightness ~100 scaled cleanly to normalized onset).
        val tightness = 140.0
        val penalty = DoubleArray(maxStep - minStep + 1) { idx ->
            val p = minStep + idx
            val d = ln(p.toDouble() / periodFrames.toDouble())
            -tightness * d * d
        }

        val cumScore = DoubleArray(n)
        val prevBeat = IntArray(n) { -1 }
        for (t in 0 until n) {
            var bestPrevScore = 0.0
            var bestPrevIdx = -1
            if (t >= minStep) {
                val pMax = min(maxStep, t)
                for (p in minStep..pMax) {
                    val candidate = cumScore[t - p] + penalty[p - minStep]
                    if (bestPrevIdx == -1 || candidate > bestPrevScore) {
                        bestPrevScore = candidate
                        bestPrevIdx = t - p
                    }
                }
            }
            cumScore[t] = normOnset[t] + bestPrevScore
            prevBeat[t] = bestPrevIdx
        }

        // Pick highest-scoring terminal beat in the last 1.5 beat periods.
        val tailStart = max(0, n - ceil(periodFrames * 1.5).toInt())
        var endIdx = tailStart
        for (t in tailStart + 1 until n) {
            if (cumScore[t] > cumScore[endIdx]) endIdx = t
        }
        val traced = mutableListOf<Double>()
        var cursor = endIdx
        while (cursor >= 0) {
            traced += (cursor * frameSeconds).coerceIn(0.0, safeDuration)
            cursor = prevBeat[cursor]
        }
        traced.reverse()

        // Extrapolate smoothly past the captured window to cover full track duration.
        val beats = traced.toMutableList()
        if (beats.size < 4) {
            beats.clear()
            beats.addAll(buildUniformBeats(0.0, safeDuration, beatPeriod))
        } else {
            var nextTime = beats.last() + beatPeriod
            while (nextTime <= safeDuration) {
                beats += nextTime
                nextTime += beatPeriod
            }
        }
        return AutomixBeatAnalysis(
            tempoBpm = safeBpm,
            tempoCandidates = tempoCandidatesFromOnset(onset, sampleRate, hopLength),
            beatTimesSeconds = beats,
            durationSeconds = safeDuration,
        )
    }

    /** Lightweight structural energy novelty detector used on-device instead of offline CUE-DETR. */
    fun detectStructuralCueCandidates(
        fullRmsDb: FloatArray,
        lowBandDb: FloatArray,
        frameSeconds: Double,
        sensitivity: Double = DEFAULT_CUE_SENSITIVITY,
    ): List<Double> {
        val count = min(fullRmsDb.size, lowBandDb.size)
        if (count < 16 || frameSeconds <= 0.0) return emptyList()
        val window = max(4, (2.0 / frameSeconds).roundToInt())
        val novelty = DoubleArray(count)
        for (i in window until count - window) {
            var before = 0.0
            var after = 0.0
            for (k in 1..window) {
                before += fullRmsDb[i - k] * 0.65 + lowBandDb[i - k] * 0.35
                after += fullRmsDb[i + k] * 0.65 + lowBandDb[i + k] * 0.35
            }
            novelty[i] = abs((after - before) / window)
        }
        val maxNovelty = novelty.maxOrNull() ?: return emptyList()
        if (maxNovelty <= 1e-4) return emptyList()
        val threshold = maxNovelty * (1.0 - sensitivity.coerceIn(0.15, 0.95) * 0.72)
        val minSpacing = max(4, (4.0 / frameSeconds).roundToInt())
        val candidates = mutableListOf<Double>()
        var lastPeak = -minSpacing
        for (i in 1 until count - 1) {
            if (novelty[i] >= threshold && novelty[i] > novelty[i - 1] && novelty[i] >= novelty[i + 1] && i - lastPeak >= minSpacing) {
                candidates += i * frameSeconds
                lastPeak = i
            }
        }
        return candidates
    }

    /** Snap structural cue candidates to the beat grid following automix-engine window rules. */
    fun chooseCue(
        candidates: List<Double>,
        analysis: AutomixBeatAnalysis,
        outgoing: Boolean,
        transitionBeats: Int = TRANSITION_PULSES,
    ): CueSelection {
        val beats = analysis.beatTimesSeconds
        if (beats.isEmpty()) {
            val fallback = if (outgoing) analysis.durationSeconds * 0.9 else min(analysis.durationSeconds * 0.15, 16.0)
            return CueSelection(fallback, fallback, 0, AutomixCueSource.BEAT_GRID_FALLBACK)
        }
        val beatPeriod = 60.0 / analysis.tempoBpm.coerceAtLeast(1.0)
        val requiredBeats = min(transitionBeats, max(4, beats.size - 1))
        val valid = mutableListOf<Triple<Double, Int, Double>>()
        for (candidate in candidates) {
            if (candidate < 0.0 || candidate > analysis.durationSeconds) continue
            val beatIndex = nearestIndex(beats, candidate)
            val snapDistance = abs(beats[beatIndex] - candidate)
            if (snapDistance > 0.6 * beatPeriod || beatIndex < requiredBeats) continue
            if (outgoing) {
                if (candidate < 0.55 * analysis.durationSeconds || candidate > analysis.durationSeconds - 4.0) continue
            } else {
                if (candidate > min(0.35 * analysis.durationSeconds, 75.0)) continue
            }
            valid += Triple(candidate, beatIndex, snapDistance)
        }
        return if (valid.isNotEmpty()) {
            val chosen =
                if (outgoing) {
                    valid.maxBy { it.first - 0.25 * it.third }
                } else {
                    valid.minBy { it.first + 0.25 * it.third }
                }
            CueSelection(chosen.first, beats[chosen.second], chosen.second, AutomixCueSource.STRUCTURAL_ENERGY)
        } else {
            val target =
                if (outgoing) {
                    0.9 * analysis.durationSeconds
                } else {
                    beats[min(requiredBeats, beats.lastIndex)]
                }
            val beatIndex = nearestIndex(beats, target).coerceAtLeast(min(requiredBeats, beats.lastIndex))
            CueSelection(target, beats[beatIndex], beatIndex, AutomixCueSource.BEAT_GRID_FALLBACK)
        }
    }

    data class CueSelection(
        val candidateSeconds: Double,
        val snappedSeconds: Double,
        val beatIndex: Int,
        val source: AutomixCueSource,
    )

    /** Detect outgoing vocal phrase end so active lyrics are not faded mid-line. */
    fun detectVocalHandoff(
        vocalBandDb: FloatArray,
        frameSeconds: Double,
        transitionStartSeconds: Double,
        transitionDurationSeconds: Double,
        transitionBars: Int = DEFAULT_TRANSITION_BARS,
    ): AutomixVocalHandoffPlan {
        val safeDuration = transitionDurationSeconds.coerceAtLeast(1.0)
        val safeFrame = frameSeconds.coerceAtLeast(0.01)
        val startIdx = (transitionStartSeconds / safeFrame).roundToInt().coerceIn(0, max(0, vocalBandDb.lastIndex))
        val endIdx = ((transitionStartSeconds + safeDuration) / safeFrame).roundToInt().coerceIn(startIdx + 1, max(startIdx + 1, vocalBandDb.size))
        val segment = if (vocalBandDb.isNotEmpty() && endIdx <= vocalBandDb.size) {
            vocalBandDb.copyOfRange(startIdx, endIdx)
        } else {
            FloatArray(16) { -48f }
        }
        val refDb = percentile(segment.map { it.toDouble() }, 75.0)
        val quietThresholdDb = max(-42.0, refDb - 14.0)

        val halfBarCount = max(2, transitionBars * 2)
        val halfBarLevels = mutableListOf<Float>()
        for (i in 0 until halfBarCount) {
            val lo = (i * segment.size) / halfBarCount
            val hi = max(lo + 1, ((i + 1) * segment.size) / halfBarCount).coerceAtMost(segment.size)
            var powerSum = 0.0
            for (k in lo until hi) {
                val lin = 10.0.pow(segment[k] / 20.0)
                powerSum += lin * lin
            }
            val rms = sqrt(powerSum / max(1, hi - lo))
            halfBarLevels += (20.0 * log10(max(rms, 1e-9))).toFloat()
        }

        val rawActive = BooleanArray(segment.size) { segment[it] > quietThresholdDb }
        val sustained = BooleanArray(segment.size)
        for (i in segment.indices) {
            var votes = 0
            for (d in -1..1) {
                val j = i + d
                if (j in rawActive.indices && rawActive[j]) votes++
            }
            sustained[i] = votes >= 2
        }
        val lastActiveIdx = sustained.indexOfLast { it }
        val lastActiveSeconds =
            if (lastActiveIdx >= 0) {
                min(safeDuration, (lastActiveIdx + 1) * safeFrame)
            } else {
                0.0
            }
        val phraseEndBar = (transitionBars * (lastActiveSeconds / safeDuration)).toFloat().coerceIn(0f, transitionBars.toFloat())
        val fadeStart = min(transitionBars.toFloat(), phraseEndBar)
        val fadeEnd = min(transitionBars.toFloat(), fadeStart + 0.5f)
        return AutomixVocalHandoffPlan(
            fadeStartBar = fadeStart,
            fadeEndBar = fadeEnd,
            phraseEndBar = phraseEndBar,
            lastActiveSeconds = lastActiveSeconds,
            quietThresholdDb = quietThresholdDb,
            halfBarLevelsDb = halfBarLevels,
        )
    }

    /** Find the next sustained incoming vocal onset after native-speed tempo release completes. */
    fun detectNextVocalLineStart(
        vocalBandDb: FloatArray,
        frameSeconds: Double,
        releaseEndSeconds: Double,
    ): AutomixVocalRevealPlan {
        val safeFrame = frameSeconds.coerceAtLeast(0.01)
        val duration = vocalBandDb.size * safeFrame
        val lookaheadEnd = min(duration, releaseEndSeconds + VOCAL_LINE_LOOKAHEAD_SECONDS)
        if (vocalBandDb.isEmpty() || lookaheadEnd <= releaseEndSeconds) {
            return planIncomingVocalReveal(releaseEndSeconds, releaseEndSeconds + 1.2, 0.0, false)
        }
        val startIdx = max(0, ((releaseEndSeconds - 3.0) / safeFrame).roundToInt()).coerceAtMost(vocalBandDb.lastIndex)
        val endIdx = min(vocalBandDb.size, (lookaheadEnd / safeFrame).roundToInt())
        val slice = vocalBandDb.copyOfRange(startIdx, max(startIdx + 1, endIdx))
        val refDb = percentile(slice.map { it.toDouble() }, 75.0)
        val quietThresholdDb = max(-42.0, refDb - 15.0)

        val rawActive = BooleanArray(slice.size) { slice[it] > quietThresholdDb }
        val active = BooleanArray(slice.size)
        for (i in slice.indices) {
            var votes = 0
            for (d in -1..1) {
                val j = i + d
                if (j in rawActive.indices && rawActive[j]) votes++
            }
            active[i] = votes >= 2
        }

        val minGapFrames = max(1, ceil(VOCAL_LINE_MIN_GAP_SECONDS / safeFrame).toInt())
        val minActiveFrames = max(2, ceil(VOCAL_LINE_MIN_ACTIVE_SECONDS / safeFrame).toInt())
        val releaseIdx = ((releaseEndSeconds - startIdx * safeFrame) / safeFrame).roundToInt().coerceIn(1, max(1, active.lastIndex))

        var chosenIdx: Int? = null
        var precedingGap = 0.0
        for (i in releaseIdx until max(releaseIdx, active.size - minActiveFrames)) {
            if (!active[i] || active[i - 1]) continue
            var gapStart = i - 1
            while (gapStart >= 0 && !active[gapStart]) gapStart--
            val gapFrames = i - gapStart - 1
            var sustainedCount = 0
            for (k in i until min(active.size, i + minActiveFrames)) {
                if (active[k]) sustainedCount++
            }
            if (gapFrames >= minGapFrames && sustainedCount >= minActiveFrames - 1) {
                chosenIdx = i
                precedingGap = gapFrames * safeFrame
                break
            }
        }

        val primaryWait = chosenIdx?.let { (startIdx + it) * safeFrame - releaseEndSeconds } ?: Double.POSITIVE_INFINITY
        var usedShortBreath = false
        var lineStartSeconds =
            if (chosenIdx != null) {
                max(releaseEndSeconds, (startIdx + chosenIdx) * safeFrame)
            } else {
                releaseEndSeconds
            }

        if (primaryWait > VOCAL_LINE_MAX_WAIT_AFTER_RELEASE_SECONDS) {
            val shortSustainFrames = max(2, ceil(0.25 / safeFrame).toInt())
            val maxShortIdx = min(active.size - shortSustainFrames, releaseIdx + (VOCAL_LINE_MAX_WAIT_AFTER_RELEASE_SECONDS / safeFrame).roundToInt())
            for (i in releaseIdx until maxShortIdx) {
                if (!active[i] || active[i - 1]) continue
                var gapStart = i - 1
                while (gapStart >= 0 && !active[gapStart]) gapStart--
                val gapFrames = i - gapStart - 1
                var sustainedCount = 0
                for (k in i until min(active.size, i + shortSustainFrames)) {
                    if (active[k]) sustainedCount++
                }
                if (gapFrames >= 1 && sustainedCount >= shortSustainFrames - 1) {
                    lineStartSeconds = max(releaseEndSeconds, (startIdx + i) * safeFrame)
                    precedingGap = gapFrames * safeFrame
                    usedShortBreath = true
                    break
                }
            }
        }
        return planIncomingVocalReveal(releaseEndSeconds, lineStartSeconds, precedingGap, usedShortBreath)
    }

    fun planIncomingVocalReveal(
        releaseEndSeconds: Double,
        lineStartSeconds: Double,
        precedingQuietGapSeconds: Double = 0.0,
        usedShortBreathPass: Boolean = false,
    ): AutomixVocalRevealPlan {
        val wait = max(0.0, lineStartSeconds - releaseEndSeconds)
        val desiredLead = (VOCAL_REVEAL_MIN_LEAD_SECONDS + 0.65 * wait).coerceIn(VOCAL_REVEAL_MIN_LEAD_SECONDS, VOCAL_REVEAL_MAX_LEAD_SECONDS)
        val lead = min(wait, desiredLead)
        val fadeStart = max(releaseEndSeconds, lineStartSeconds - lead)
        val leadFraction = min(1.0, lead / VOCAL_REVEAL_MAX_LEAD_SECONDS)
        val lineGain =
            (VOCAL_REVEAL_LINE_GAIN_MIN + (VOCAL_REVEAL_LINE_GAIN_MAX - VOCAL_REVEAL_LINE_GAIN_MIN) * leadFraction).toFloat()
        val tail = (VOCAL_REVEAL_MIN_TAIL_SECONDS + 0.25 * wait).coerceIn(VOCAL_REVEAL_MIN_TAIL_SECONDS, VOCAL_REVEAL_MAX_TAIL_SECONDS)
        return AutomixVocalRevealPlan(
            fadeStartSeconds = fadeStart,
            lineStartSeconds = lineStartSeconds,
            fadeEndSeconds = lineStartSeconds + tail,
            fadeLeadSeconds = lead,
            fadeTailSeconds = tail,
            lineGain = lineGain,
            waitAfterReleaseSeconds = wait,
            precedingQuietGapSeconds = precedingQuietGapSeconds,
            usedShortBreathPass = usedShortBreathPass,
        )
    }

    /** Check whether a mid/late structural cue can hand vocals over before native-speed release finishes. */
    fun planCueSynchronousVocalEntry(
        incomingVocalDb: FloatArray,
        outgoingVocalDb: FloatArray,
        frameSeconds: Double,
        incomingCueSeconds: Double,
        incomingTransitionStartSeconds: Double,
        incomingTransitionEndSeconds: Double,
        outgoingCueSeconds: Double,
        outgoingQuietThresholdDb: Double,
        playbackRate: Double,
    ): AutomixCueSynchronousVocalPlan {
        val safeFrame = frameSeconds.coerceAtLeast(0.01)

        fun avgDb(
            arr: FloatArray,
            startSec: Double,
            endSec: Double,
        ): Double {
            if (arr.isEmpty()) return -60.0
            val lo = (startSec / safeFrame).roundToInt().coerceIn(0, arr.lastIndex)
            val hi = (endSec / safeFrame).roundToInt().coerceIn(lo + 1, arr.size)
            var sumPower = 0.0
            for (i in lo until hi) {
                val lin = 10.0.pow(arr[i] / 20.0)
                sumPower += lin * lin
            }
            return 20.0 * log10(max(sqrt(sumPower / max(1, hi - lo)), 1e-9))
        }

        val preDb = avgDb(incomingVocalDb, incomingCueSeconds - 0.9, incomingCueSeconds - 0.35)
        val postDb = avgDb(incomingVocalDb, incomingCueSeconds, incomingCueSeconds + 0.8)
        val vocalRiseDb = postDb - preDb
        val outgoingPostCueDb = avgDb(outgoingVocalDb, outgoingCueSeconds, outgoingCueSeconds + 0.5)
        val transitionDuration = max(1e-6, incomingTransitionEndSeconds - incomingTransitionStartSeconds)
        val cueFraction = (incomingCueSeconds - incomingTransitionStartSeconds) / transitionDuration

        val onsetSeconds = incomingCueSeconds
        val enabled =
            incomingVocalDb.isNotEmpty() &&
                vocalRiseDb >= CUE_VOCAL_MIN_RISE_DB &&
                outgoingPostCueDb <= outgoingQuietThresholdDb &&
                cueFraction >= CUE_VOCAL_MIN_TRANSITION_FRACTION &&
                playbackRate in CUE_VOCAL_MIN_PLAYBACK_RATE..CUE_VOCAL_MAX_PLAYBACK_RATE

        return AutomixCueSynchronousVocalPlan(
            enabled = enabled,
            cueSeconds = incomingCueSeconds,
            onsetSeconds = onsetSeconds,
            fadeStartSeconds = onsetSeconds - CUE_VOCAL_FADE_LEAD_SECONDS,
            fadeEndSeconds = onsetSeconds + CUE_VOCAL_FADE_TAIL_SECONDS,
            onsetDistanceFromCueSeconds = 0.0,
            vocalRiseDb = vocalRiseDb,
            outgoingPostCueVocalDb = outgoingPostCueDb,
            outgoingQuietThresholdDb = outgoingQuietThresholdDb,
            cueTransitionFraction = cueFraction,
            playbackRate = playbackRate,
        )
    }

    /** Build the 16-control-point smoothstep tempo release map returning to native 1.0x speed. */
    fun buildTempoMap(
        outgoingBpm: Double,
        incomingBpm: Double,
        transitionStartSeconds: Double,
        cueTargetSeconds: Double,
        releaseDurationSeconds: Double = DEFAULT_TEMPO_RELEASE_SECONDS,
    ): AutomixTempoMap {
        val safeOut = outgoingBpm.coerceIn(MIN_TEMPO_BPM * 0.5, MAX_TEMPO_BPM * 2.0)
        val safeIn = incomingBpm.coerceIn(MIN_TEMPO_BPM * 0.5, MAX_TEMPO_BPM * 2.0)
        val initialRate = (safeOut / safeIn).coerceIn(CUE_VOCAL_MIN_PLAYBACK_RATE, CUE_VOCAL_MAX_PLAYBACK_RATE)
        val safeRelease = releaseDurationSeconds.coerceIn(1.0, 12.0)
        val stepInterval = safeRelease / RELEASE_CONTROL_POINTS
        var currentSource = 0.0
        var currentTarget = 0.0
        var previousRate = initialRate
        val points = mutableListOf<AutomixTempoReleasePoint>()
        for (step in 1..RELEASE_CONTROL_POINTS) {
            val progress = step.toDouble() / RELEASE_CONTROL_POINTS
            val eased = progress * progress * (3.0 - 2.0 * progress)
            val rate = initialRate + (1.0 - initialRate) * eased
            val segmentRate = 0.5 * (previousRate + rate)
            currentSource += stepInterval * segmentRate
            currentTarget += stepInterval
            points +=
                AutomixTempoReleasePoint(
                    controlPoint = step,
                    sourceSeconds = currentSource,
                    targetSeconds = currentTarget,
                    playbackRate = rate,
                    segmentPlaybackRate = segmentRate,
                    targetPulseBpm = safeIn * rate,
                )
            previousRate = rate
        }
        val monotonic =
            when {
                initialRate < 0.99 -> points.zipWithNext().all { (a, b) -> b.playbackRate >= a.playbackRate - 1e-6 }
                initialRate > 1.01 -> points.zipWithNext().all { (a, b) -> b.playbackRate <= a.playbackRate + 1e-6 }
                else -> true
            }
        return AutomixTempoMap(
            initialPlaybackRate = initialRate,
            matchedPulseIntervalSeconds = 60.0 / safeOut,
            outgoingNativePulseIntervalSeconds = 60.0 / safeOut,
            incomingNativePulseIntervalSeconds = 60.0 / safeIn,
            transitionStartSeconds = transitionStartSeconds,
            cueTargetSeconds = cueTargetSeconds,
            releaseDurationSeconds = safeRelease,
            releasePoints = points,
            monotonic = monotonic,
        )
    }

    /** Compute interpolated live incoming playback rate along the smoothstep release curve. */
    fun playbackRateAtProgress(
        tempoMap: AutomixTempoMap,
        progress: Float,
        enabled: Boolean,
    ): Float {
        if (!enabled) return 1f
        val p = progress.coerceIn(0f, 1f)
        // Lock tempo through the first 75% of the transition, then smoothly release to 1.0x.
        if (p <= 0.75f) return tempoMap.initialPlaybackRate.toFloat()
        val releaseProgress = ((p - 0.75f) / 0.25f).coerceIn(0f, 1f)
        val eased = releaseProgress * releaseProgress * (3f - 2f * releaseProgress)
        return (tempoMap.initialPlaybackRate + (1.0 - tempoMap.initialPlaybackRate) * eased).toFloat()
    }

    /** Evaluate drum attack alignment against the best-fit transition pulse grid. */
    fun evaluateDrumGridQa(
        onset: FloatArray,
        sampleRate: Int,
        hopLength: Int,
        bpm: Double,
        windowStartSeconds: Double,
        transitionDurationSeconds: Double,
        subdivision: Int = 1,
    ): AutomixDrumGridQa {
        val safeBpm = bpm.coerceIn(MIN_TEMPO_BPM * 0.5, MAX_TEMPO_BPM * 2.0)
        val safeSubdivision = subdivision.coerceAtLeast(1)
        val pulseSeconds = (60.0 / safeBpm) / safeSubdivision
        val frameSeconds = if (sampleRate > 0 && hopLength > 0) hopLength.toDouble() / sampleRate.toDouble() else 0.025
        // Account for envelope frame quantization when running on real-time 25-50 ms envelopes.
        val thresholdMs = max(DRUM_QA_P90_PULSE_FRACTION * pulseSeconds * 1000.0, frameSeconds * 1000.0 * 1.5)
        if (onset.size < 32 || sampleRate <= 0 || hopLength <= 0) {
            return AutomixDrumGridQa(0, safeSubdivision, safeBpm, 0.0, 0.0, 0.0, thresholdMs, passed = true)
        }
        val windowFrames = max(32, (transitionDurationSeconds / frameSeconds).roundToInt()).coerceAtMost(onset.size)
        val requestedStart = (windowStartSeconds / frameSeconds).roundToInt()
        // Captured profiles cover playback progress from the start of the track; use the latest available
        // window when the planned transition region has not been decoded yet instead of a 1-frame tail slice.
        val maxStartIdx = max(0, onset.size - windowFrames)
        val startIdx = requestedStart.coerceIn(0, maxStartIdx)
        val endIdx = (startIdx + windowFrames).coerceAtMost(onset.size)
        val slice = onset.copyOfRange(startIdx, endIdx)
        val floorVal = percentile(slice.map { it.toDouble() }, 65.0)
        val peakTimes = mutableListOf<Double>()
        val minPeakGap = max(3, (0.075 / frameSeconds).roundToInt())
        var lastPeak = -minPeakGap - 1
        for (i in 1 until slice.lastIndex) {
            if (slice[i] >= floorVal && slice[i] > slice[i - 1] && slice[i] >= slice[i + 1] && i - lastPeak >= minPeakGap) {
                peakTimes += i * frameSeconds
                lastPeak = i
            }
        }
        if (peakTimes.size < 4) {
            return AutomixDrumGridQa(peakTimes.size, safeSubdivision, safeBpm, 0.0, 0.0, 0.0, thresholdMs, passed = true)
        }
        // Align grid phase to the track's actual beat offset (avoid penalizing songs not starting on t = 0).
        val rawOffsets =
            peakTimes.map { t ->
                val wrapped = (t % pulseSeconds + pulseSeconds) % pulseSeconds
                if (wrapped > pulseSeconds * 0.5) wrapped - pulseSeconds else wrapped
            }
        val phaseOffset = median(rawOffsets)
        val phaseErrorsMs =
            peakTimes.map { t ->
                val shifted = t - phaseOffset
                val gridIndex = (shifted / pulseSeconds).roundToInt()
                (shifted - gridIndex * pulseSeconds) * 1000.0
            }
        val absErrors = phaseErrorsMs.map(::abs)
        val intervals = peakTimes.zipWithNext().map { (a, b) -> b - a }.filter { it in 0.08..2.0 }
        val measuredBpm =
            if (intervals.isNotEmpty()) {
                (60.0 / median(intervals)).coerceIn(40.0, 220.0)
            } else {
                safeBpm
            }
        val p90 = percentile(absErrors, 90.0)
        return AutomixDrumGridQa(
            attackCount = peakTimes.size,
            drumSubdivision = safeSubdivision,
            measuredPulseBpm = measuredBpm,
            medianSignedPhaseMs = median(phaseErrorsMs),
            medianAbsolutePhaseMs = median(absErrors),
            p90AbsolutePhaseMs = p90,
            thresholdMs = thresholdMs,
            passed = p90 <= thresholdMs,
        )
    }

    /** Compute smooth loudness correction curve in dB clamped to [-3, +5] dB with sin^2 edge tapers. */
    fun computeLoudnessCurveDb(
        outgoingFullDb: FloatArray,
        incomingFullDb: FloatArray,
        pointCount: Int = 16,
    ): List<Float> {
        val count = pointCount.coerceAtLeast(4)
        val outRef = if (outgoingFullDb.isNotEmpty()) median(outgoingFullDb.takeLast(min(16, outgoingFullDb.size)).map { it.toDouble() }) else -14.0
        val inRef = if (incomingFullDb.isNotEmpty()) median(incomingFullDb.take(min(16, incomingFullDb.size)).map { it.toDouble() }) else -14.0
        val raw = DoubleArray(count) { i ->
            val frac = i.toDouble() / (count - 1)
            val targetDb = outRef + (inRef - outRef) * frac
            val mixApproxDb = outRef * (1.0 - frac) + inRef * frac
            (targetDb - mixApproxDb).coerceIn(-3.0, 5.0)
        }
        val smoothed = DoubleArray(count)
        for (i in 0 until count) {
            var wSum = 0.0
            var vSum = 0.0
            for (k in -2..2) {
                val j = (i + k).coerceIn(0, count - 1)
                val w = exp(-(k * k) / 4.0)
                wSum += w
                vSum += raw[j] * w
            }
            val edge = min(i, count - 1 - i).toDouble() / max(1.0, count * 0.15)
            val taper = sin(0.5 * PI * edge.coerceIn(0.0, 1.0)).pow(2)
            smoothed[i] = (vSum / wSum) * taper
        }
        return smoothed.map { it.toFloat() }
    }

    /**
     * Evaluate the 8-bar (or configured-bar) stem/frequency-staged Automix arrangement
     * directly from stem_transition.py's gain envelope design.
     */
    fun computeBandGains(
        bar: Float,
        totalBars: Int,
        report: AutomixAnalysisReport,
        vocalAware: Boolean,
        frequencyStaging: Boolean,
        outgoingFillEnabled: Boolean,
        loudnessControlEnabled: Boolean,
    ): AutomixBandGains {
        val maxBar = totalBars.coerceAtLeast(1).toFloat()
        val scale = maxBar / DEFAULT_TRANSITION_BARS.toFloat()
        val b = (bar / scale).coerceIn(0f, DEFAULT_TRANSITION_BARS.toFloat())
        val progress = (bar / maxBar).coerceIn(0f, 1f)

        return when (report.mode) {
            AutomixTransitionMode.SMOOTH_BLEND -> {
                val angle = progress * (PI.toFloat() / 2f)
                val outG = cos(angle).coerceIn(0f, 1f)
                val inG = sin(angle).coerceIn(0f, 1f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = outG,
                    outgoingMid = outG,
                    outgoingHigh = outG,
                    incomingFull = inG,
                    incomingLow = inG,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.PHRASE_CUT -> {
                val cutPoint = 4.0f
                val outG = fadeOut(b, cutPoint - 0.35f, cutPoint + 0.15f)
                val inG = fadeIn(b, cutPoint - 0.15f, cutPoint + 0.1f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = fadeOut(b, cutPoint - 0.5f, cutPoint),
                    outgoingMid = outG,
                    outgoingHigh = outG,
                    incomingFull = inG,
                    incomingLow = fadeIn(b, cutPoint - 0.1f, cutPoint + 0.05f),
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    echoSend = if (vocalAware) smoothRamp(b, cutPoint - 0.8f, cutPoint - 0.3f, 0f, 1f) * smoothRamp(b, cutPoint, cutPoint + 0.5f, 1f, 0f) else 0f,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.CLUB_BASS_SWAP -> {
                val swapPoint = 4.0f
                val outLow = fadeOut(b, swapPoint - 0.25f, swapPoint + 0.05f)
                val inLow = fadeIn(b, swapPoint - 0.05f, swapPoint + 0.25f)
                val outMid = fadeOut(b, 2.2f, 7.6f)
                val inMid = fadeIn(b, 0.8f, 5.4f)
                val outHigh = fadeOut(b, 3.0f, 7.8f)
                val inHigh = fadeIn(b, 0.6f, 4.6f)
                AutomixBandGains(
                    outgoingFull = (0.4f * outLow + 0.35f * outMid + 0.25f * outHigh).coerceIn(0f, 1f),
                    outgoingLow = outLow,
                    outgoingMid = outMid,
                    outgoingHigh = outHigh,
                    incomingFull = (0.4f * inLow + 0.35f * inMid + 0.25f * inHigh).coerceIn(0f, 1f),
                    incomingLow = inLow,
                    incomingMid = inMid,
                    incomingHigh = inHigh,
                    outgoingVocal = outMid,
                    incomingVocal = inMid,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.HARMONIC_GLIDE -> {
                val outG = fadeOut(b, 0.6f, 7.6f)
                val inG = fadeIn(b, 0.4f, 7.4f)
                val outLow = fadeOut(b, 1.4f, 5.8f)
                val inLow = fadeIn(b, 2.2f, 6.6f)
                val revGlue = smoothRamp(b, 1.2f, 4.0f, 0f, 0.38f) * smoothRamp(b, 5.0f, 8.0f, 1f, 0f)
                val lpWarm = smoothRamp(b, 3.6f, 7.8f, 0f, 0.42f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = outLow,
                    outgoingMid = outG,
                    outgoingHigh = (outG * (1f - 0.25f * lpWarm)).coerceIn(0f, 1f),
                    incomingFull = inG,
                    incomingLow = inLow,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    reverbSend = revGlue,
                    lowPassMix = lpWarm,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.DROP_CUT -> {
                val cutPoint = 4.2f
                val outG = fadeOut(b, cutPoint - 0.12f, cutPoint + 0.04f)
                val inG = fadeIn(b, cutPoint - 0.04f, cutPoint + 0.08f)
                val microEcho = smoothRamp(b, cutPoint - 0.45f, cutPoint - 0.08f, 0f, 0.72f) * smoothRamp(b, cutPoint + 0.1f, cutPoint + 1.2f, 1f, 0f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = outG,
                    outgoingMid = outG,
                    outgoingHigh = outG,
                    incomingFull = inG,
                    incomingLow = inG,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    echoSend = microEcho,
                    echoFeedback = if (microEcho > 0.05f) 0.42f else 0f,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.FILTER_SWEEP -> {
                val outG = fadeOut(b, 2.2f, 7.6f)
                val inG = fadeIn(b, 1.4f, 6.4f)
                val outLp = smoothRamp(b, 0.8f, 7.4f, 0f, 0.92f)
                val inLow = fadeIn(b, 1.0f, 4.4f)
                val inMid = fadeIn(b, 2.2f, 5.8f)
                val inHigh = fadeIn(b, 3.2f, 6.8f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = fadeOut(b, 1.8f, 5.2f),
                    outgoingMid = outG,
                    outgoingHigh = (outG * (1f - 0.6f * outLp)).coerceIn(0f, 1f),
                    incomingFull = inG,
                    incomingLow = inLow,
                    incomingMid = inMid,
                    incomingHigh = inHigh,
                    outgoingVocal = outG,
                    incomingVocal = inMid,
                    outgoingDarkness = outLp,
                    lowPassMix = outLp,
                    reverbSend = smoothRamp(b, 3.0f, 6.0f, 0f, 0.28f) * smoothRamp(b, 6.4f, 8.0f, 1f, 0f),
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.DUB_THROW -> {
                val cutPoint = 4.0f
                val dryOut = fadeOut(b, cutPoint - 0.35f, cutPoint + 0.12f)
                val inG = fadeIn(b, cutPoint - 0.25f, cutPoint + 0.6f)
                val throwSpike = smoothRamp(b, cutPoint - 1.1f, cutPoint - 0.45f, 0f, 0.98f) * smoothRamp(b, cutPoint - 0.15f, cutPoint + 0.35f, 1f, 0.15f)
                val fb = smoothRamp(b, cutPoint - 1.0f, cutPoint, 0.25f, 0.72f) * smoothRamp(b, 6.4f, 8.0f, 1f, 0.35f)
                AutomixBandGains(
                    outgoingFull = dryOut,
                    outgoingLow = fadeOut(b, cutPoint - 0.8f, cutPoint - 0.1f),
                    outgoingMid = dryOut,
                    outgoingHigh = dryOut,
                    incomingFull = inG,
                    incomingLow = fadeIn(b, cutPoint, cutPoint + 0.5f),
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = dryOut,
                    incomingVocal = inG,
                    echoSend = throwSpike.coerceIn(0f, 1f),
                    echoFeedback = fb.coerceIn(0f, 0.74f),
                    dubFeedbackTone = 0.82f,
                    reverbSend = smoothRamp(b, cutPoint - 0.5f, cutPoint + 0.3f, 0f, 0.36f) * smoothRamp(b, 6.0f, 8.0f, 1f, 0f),
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.HYPE_LOOP_ROLL -> {
                val dropPoint = 5.4f
                val outG = fadeOut(b, dropPoint - 0.22f, dropPoint + 0.08f)
                val outLow = fadeOut(b, 2.2f, dropPoint - 0.6f)
                val inG = fadeIn(b, dropPoint - 0.1f, dropPoint + 0.18f)
                val loopAmt = smoothRamp(b, 1.4f, 2.0f, 0f, 1f) * smoothRamp(b, dropPoint - 0.05f, dropPoint + 0.18f, 1f, 0f)
                val beatFraction =
                    when {
                        b < 2.6f -> 1.0f
                        b < 3.4f -> 0.5f
                        b < 4.2f -> 0.25f
                        b < 4.85f -> 0.125f
                        else -> 0.0625f
                    }
                val hpSweep = smoothRamp(b, 2.0f, dropPoint - 0.1f, 0f, 0.88f) * smoothRamp(b, dropPoint, dropPoint + 0.2f, 1f, 0f)
                val echoBurst = smoothRamp(b, dropPoint - 0.55f, dropPoint, 0f, 0.82f) * smoothRamp(b, dropPoint + 0.25f, 7.6f, 1f, 0f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = outLow,
                    outgoingMid = outG,
                    outgoingHigh = outG,
                    incomingFull = inG,
                    incomingLow = inG,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    echoSend = echoBurst,
                    echoFeedback = if (echoBurst > 0.05f) 0.52f else 0f,
                    reverbSend = smoothRamp(b, dropPoint - 0.45f, dropPoint + 0.05f, 0f, 0.48f) * smoothRamp(b, dropPoint + 0.6f, 7.5f, 1f, 0f),
                    highPassMix = hpSweep,
                    loopAmount = loopAmt.coerceIn(0f, 1f),
                    loopBeatFraction = beatFraction,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.THUNDER_DROP -> {
                val dropPoint = 4.6f
                // Brief impact dip right before dropPoint creates a massive perceived slam on the incoming beat.
                val preDip = 1f - 0.72f * smoothRamp(b, dropPoint - 0.45f, dropPoint - 0.08f, 0f, 1f)
                val outDry = fadeOut(b, dropPoint - 0.12f, dropPoint + 0.05f) * preDip
                val outLow = fadeOut(b, 2.0f, dropPoint - 0.6f)
                val inG = fadeIn(b, dropPoint - 0.05f, dropPoint + 0.12f)
                val hpRise = smoothRamp(b, 1.8f, dropPoint - 0.1f, 0f, 0.86f) * smoothRamp(b, dropPoint, dropPoint + 0.15f, 1f, 0f)
                val boomRev = smoothRamp(b, dropPoint - 0.35f, dropPoint + 0.08f, 0f, 0.62f) * smoothRamp(b, dropPoint + 0.4f, 7.8f, 1f, 0f)
                AutomixBandGains(
                    outgoingFull = outDry,
                    outgoingLow = outLow,
                    outgoingMid = outDry,
                    outgoingHigh = outDry,
                    incomingFull = inG,
                    incomingLow = inG,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outDry,
                    incomingVocal = inG,
                    highPassMix = hpRise,
                    reverbSend = boomRev,
                    echoSend = smoothRamp(b, dropPoint - 0.6f, dropPoint - 0.1f, 0f, 0.55f) * smoothRamp(b, dropPoint + 0.2f, 7.0f, 1f, 0f),
                    echoFeedback = 0.45f,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.VINYL_BACKSPIN -> {
                val spinStart = 3.2f
                val dropPoint = 4.5f
                val dryOut = fadeOut(b, spinStart - 0.1f, spinStart + 0.35f)
                val inG = fadeIn(b, dropPoint - 0.12f, dropPoint + 0.22f)
                val rewindAmt =
                    smoothRamp(b, spinStart, spinStart + 0.18f, 0f, 1f) *
                        smoothRamp(b, dropPoint, dropPoint + 0.45f, 1f, 0f)
                val revSplash =
                    smoothRamp(b, spinStart, dropPoint, 0f, 0.58f) *
                        smoothRamp(b, dropPoint + 0.3f, 7.2f, 1f, 0f)
                AutomixBandGains(
                    outgoingFull = dryOut,
                    outgoingLow = fadeOut(b, spinStart - 0.2f, spinStart + 0.12f),
                    outgoingMid = dryOut,
                    outgoingHigh = dryOut,
                    incomingFull = inG,
                    incomingLow = inG,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = dryOut,
                    incomingVocal = inG,
                    reverbSend = revSplash,
                    rewindAmount = rewindAmt.coerceIn(0f, 1f),
                    rewindMaxSpeed = 3.6f,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.DOPPLER_PASS -> {
                val outG = fadeOut(b, 1.8f, 6.4f)
                val inG = fadeIn(b, 2.2f, 6.8f)
                val lpMix = smoothRamp(b, 1.6f, 6.4f, 0f, 0.90f)
                val revSend = smoothRamp(b, 1.4f, 4.2f, 0f, 0.72f) * smoothRamp(b, 5.8f, 8.0f, 1f, 0.08f)
                val pitchRate = 1.0f - 0.16f * smoothRamp(b, 1.6f, 6.2f, 0f, 1f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = fadeOut(b, 1.2f, 4.8f),
                    outgoingMid = outG,
                    outgoingHigh = (outG * (1f - 0.55f * lpMix)).coerceIn(0f, 1f),
                    incomingFull = inG,
                    incomingLow = fadeIn(b, 2.8f, 6.8f),
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    outgoingDarkness = lpMix,
                    reverbSend = revSend,
                    lowPassMix = lpMix,
                    pitchGlideRate = pitchRate.coerceIn(0.75f, 1.0f),
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.DOWNLIFTER -> {
                val outG = fadeOut(b, 1.2f, 7.0f)
                val inG = fadeIn(b, 2.6f, 7.4f)
                val lpMix = smoothRamp(b, 0.8f, 6.6f, 0f, 0.95f)
                val revSend = smoothRamp(b, 1.2f, 4.6f, 0f, 0.82f) * smoothRamp(b, 6.2f, 8.0f, 1f, 0.10f)
                val pitchRate = 1.0f - 0.20f * smoothRamp(b, 1.2f, 6.8f, 0f, 1f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = fadeOut(b, 1.0f, 5.2f),
                    outgoingMid = outG,
                    outgoingHigh = (outG * (1f - 0.7f * lpMix)).coerceIn(0f, 1f),
                    incomingFull = inG,
                    incomingLow = fadeIn(b, 3.2f, 7.6f),
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    outgoingDarkness = lpMix,
                    reverbSend = revSend,
                    lowPassMix = lpMix,
                    pitchGlideRate = pitchRate.coerceIn(0.72f, 1.0f),
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.VOCAL_HANDOFF -> {
                val vocalStart = (report.vocalHandoff.fadeStartBar / scale).coerceIn(1.5f, 6.2f)
                val vocalEnd = (report.vocalHandoff.fadeEndBar / scale).coerceIn(min(7.8f, vocalStart + 0.8f), 7.8f)
                val outLow = fadeOut(b, 1.5f, min(5.5f, vocalEnd))
                val outHigh = fadeOut(b, 2.5f, 7.6f)
                val outMid = fadeOut(b, vocalStart, vocalEnd)
                val inLow = fadeIn(b, 1.0f, 4.8f)
                val inHigh = fadeIn(b, 1.5f, 5.8f)
                // Duck competing incoming mid/vocal until the outgoing vocal finishes cleanly.
                val inMid = fadeIn(b, max(3.0f, vocalEnd - 0.6f), min(8.0f, vocalEnd + 0.8f))
                val echoSend =
                    smoothRamp(b, vocalStart - 0.4f, vocalStart + 0.2f, 0f, 0.8f) *
                        smoothRamp(b, vocalEnd - 0.2f, vocalEnd + 0.6f, 1f, 0f)
                AutomixBandGains(
                    outgoingFull = (0.3f * outLow + 0.45f * outMid + 0.25f * outHigh).coerceIn(0f, 1f),
                    outgoingLow = outLow,
                    outgoingMid = outMid,
                    outgoingHigh = outHigh,
                    incomingFull = (0.3f * inLow + 0.45f * inMid + 0.25f * inHigh).coerceIn(0f, 1f),
                    incomingLow = inLow,
                    incomingMid = inMid,
                    incomingHigh = inHigh,
                    outgoingVocal = outMid,
                    incomingVocal = inMid,
                    echoSend = echoSend,
                    echoFeedback = if (echoSend > 0.05f) 0.35f else 0f,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.ECHO_OUT -> {
                val dryOut = fadeOut(b, 3.8f, 5.2f)
                val outLow = fadeOut(b, 2.0f, 4.4f)
                val inG = fadeIn(b, 3.6f, 5.6f)
                val inLow = fadeIn(b, 4.2f, 5.8f)
                val echoBuild = smoothRamp(b, 1.8f, 3.8f, 0f, 0.92f)
                val echoRelease = smoothRamp(b, 4.8f, 7.6f, 1f, 0.25f)
                val echoSend = (echoBuild * echoRelease).coerceIn(0f, 0.95f)
                val feedback = smoothRamp(b, 2.0f, 3.8f, 0.2f, 0.66f) * smoothRamp(b, 6.2f, 8.0f, 1f, 0.35f)
                AutomixBandGains(
                    outgoingFull = dryOut,
                    outgoingLow = outLow,
                    outgoingMid = dryOut,
                    outgoingHigh = dryOut,
                    incomingFull = inG,
                    incomingLow = inLow,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = dryOut,
                    incomingVocal = inG,
                    echoSend = echoSend,
                    echoFeedback = feedback.coerceIn(0f, 0.70f),
                    lowPassMix = smoothRamp(b, 4.6f, 7.8f, 0f, 0.45f),
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.LOOP_MIX -> {
                val outG = fadeOut(b, 4.2f, 7.8f)
                val outLow = fadeOut(b, 2.6f, 5.8f)
                val inG = fadeIn(b, 1.8f, 6.4f)
                val inLow = fadeIn(b, 3.2f, 6.6f)
                val loopAmt = smoothRamp(b, 1.6f, 2.4f, 0f, 1f) * smoothRamp(b, 7.4f, 8.0f, 1f, 0f)
                val lpMix = smoothRamp(b, 3.2f, 7.8f, 0f, 0.78f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = outLow,
                    outgoingMid = outG,
                    outgoingHigh = (outG * (1f - 0.5f * lpMix)).coerceIn(0f, 1f),
                    incomingFull = inG,
                    incomingLow = inLow,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    outgoingDarkness = lpMix,
                    lowPassMix = lpMix,
                    loopAmount = loopAmt.coerceIn(0f, 1f),
                    loopBeatFraction = 2.0f,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.LOOP_ROLL -> {
                val dropPoint = 5.2f
                val outG = fadeOut(b, dropPoint - 0.25f, dropPoint + 0.15f)
                val outLow = fadeOut(b, 2.8f, dropPoint)
                val inG = fadeIn(b, dropPoint - 0.25f, dropPoint + 0.25f)
                val inLow = fadeIn(b, dropPoint - 0.05f, dropPoint + 0.2f)
                val loopAmt = smoothRamp(b, 1.8f, 2.3f, 0f, 1f) * smoothRamp(b, dropPoint, dropPoint + 0.3f, 1f, 0f)
                val beatFraction =
                    when {
                        b < 3.0f -> 1.0f
                        b < 3.9f -> 0.5f
                        b < 4.6f -> 0.25f
                        else -> 0.125f
                    }
                val echoSend = smoothRamp(b, dropPoint - 0.6f, dropPoint, 0f, 0.75f) * smoothRamp(b, dropPoint + 0.3f, 7.6f, 1f, 0f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = outLow,
                    outgoingMid = outG,
                    outgoingHigh = outG,
                    incomingFull = inG,
                    incomingLow = inLow,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    echoSend = echoSend,
                    echoFeedback = if (echoSend > 0.05f) 0.48f else 0f,
                    reverbSend = smoothRamp(b, dropPoint - 0.5f, dropPoint + 0.1f, 0f, 0.4f) * smoothRamp(b, dropPoint + 0.8f, 7.5f, 1f, 0f),
                    loopAmount = loopAmt.coerceIn(0f, 1f),
                    loopBeatFraction = beatFraction,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.REVERB_WASH -> {
                val dryOut = fadeOut(b, 2.0f, 5.8f)
                val outLow = fadeOut(b, 1.4f, 4.4f)
                val inG = fadeIn(b, 3.0f, 7.2f)
                val inLow = fadeIn(b, 3.8f, 7.4f)
                val revSend = smoothRamp(b, 0.8f, 3.4f, 0f, 0.94f) * smoothRamp(b, 5.6f, 8.0f, 1f, 0.05f)
                val lpMix = smoothRamp(b, 2.8f, 7.4f, 0f, 0.55f)
                AutomixBandGains(
                    outgoingFull = dryOut,
                    outgoingLow = outLow,
                    outgoingMid = dryOut,
                    outgoingHigh = (dryOut * (1f - 0.3f * lpMix)).coerceIn(0f, 1f),
                    incomingFull = inG,
                    incomingLow = inLow,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = dryOut,
                    incomingVocal = inG,
                    reverbSend = revSend.coerceIn(0f, 1f),
                    lowPassMix = lpMix,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.REWIND_WASH -> {
                val spinStart = 3.0f
                val dropPoint = 5.0f
                val dryOut = fadeOut(b, spinStart - 0.2f, spinStart + 0.6f)
                val inG = fadeIn(b, dropPoint - 0.35f, dropPoint + 0.55f)
                val inLow = fadeIn(b, dropPoint - 0.1f, dropPoint + 0.45f)
                val rewindAmt =
                    smoothRamp(b, spinStart, spinStart + 0.35f, 0f, 1f) *
                        smoothRamp(b, dropPoint + 0.3f, dropPoint + 1.2f, 1f, 0f)
                val revSend =
                    smoothRamp(b, spinStart - 0.4f, dropPoint, 0f, 0.88f) *
                        smoothRamp(b, dropPoint + 0.8f, 8.0f, 1f, 0f)
                val lpMix = smoothRamp(b, spinStart + 0.5f, 7.2f, 0f, 0.72f)
                AutomixBandGains(
                    outgoingFull = dryOut,
                    outgoingLow = fadeOut(b, spinStart - 0.4f, spinStart + 0.2f),
                    outgoingMid = dryOut,
                    outgoingHigh = dryOut,
                    incomingFull = inG,
                    incomingLow = inLow,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = dryOut,
                    incomingVocal = inG,
                    reverbSend = revSend.coerceIn(0f, 1f),
                    lowPassMix = lpMix,
                    rewindAmount = rewindAmt.coerceIn(0f, 1f),
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.FADE_TO_FAR -> {
                val outG = fadeOut(b, 1.0f, 6.8f)
                val outLow = fadeOut(b, 0.8f, 5.0f)
                val inG = fadeIn(b, 2.4f, 7.4f)
                val inLow = fadeIn(b, 3.2f, 7.6f)
                val lpMix = smoothRamp(b, 0.6f, 6.8f, 0f, 0.94f)
                val revSend = smoothRamp(b, 0.6f, 3.8f, 0f, 0.86f) * smoothRamp(b, 6.2f, 8.0f, 1f, 0.1f)
                AutomixBandGains(
                    outgoingFull = outG,
                    outgoingLow = outLow,
                    outgoingMid = outG,
                    outgoingHigh = (outG * (1f - 0.65f * lpMix)).coerceIn(0f, 1f),
                    incomingFull = inG,
                    incomingLow = inLow,
                    incomingMid = inG,
                    incomingHigh = inG,
                    outgoingVocal = outG,
                    incomingVocal = inG,
                    outgoingDarkness = lpMix,
                    reverbSend = revSend.coerceIn(0f, 1f),
                    lowPassMix = lpMix,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }

            AutomixTransitionMode.AUTO,
            AutomixTransitionMode.STEM_AWARE -> {
                val cueBar = (report.incomingCueBar / scale).coerceIn(2.0f, 7.5f)
                val incomingBedEnd = min(7.5f, cueBar + 0.25f)
                val incomingRhythmEnd = min(7.7f, cueBar + 0.15f)
                val outgoingRhythmStart = max(3.0f, cueBar - 2.5f)
                val outgoingTailStart = min(7.5f, cueBar + 0.45f)
                val outgoingTailEnd = 8.0f

                val fillFloor = if (outgoingFillEnabled) report.outgoingFillLevel.coerceIn(0f, OUTGOING_FILL_MAX_GAIN) else 0f
                val rawOutOther =
                    0.72f * fadeOut(b, outgoingTailStart, outgoingTailEnd) +
                        0.28f * fadeOut(b, 2.0f, outgoingTailStart)
                val rawOutDrum =
                    0.68f * fadeOut(b, outgoingTailStart, outgoingTailEnd) +
                        0.32f * fadeOut(b, outgoingRhythmStart, outgoingTailStart)
                val rawOutBass =
                    0.28f * fadeOut(b, outgoingTailStart, outgoingTailEnd) +
                        0.72f * fadeOut(b, max(3.0f, cueBar - 2.2f), outgoingTailStart)

                val vocalStart = if (vocalAware) (report.vocalHandoff.fadeStartBar / scale).coerceIn(0f, 7.8f) else 3.5f
                val vocalEnd =
                    if (vocalAware) {
                        (report.vocalHandoff.fadeEndBar / scale).coerceIn(min(8f, vocalStart + 0.1f), 8f)
                    } else {
                        6.0f
                    }
                val rawOutVocal = fadeOut(b, vocalStart, vocalEnd)

                val outOther = fillFloor + (1f - fillFloor) * rawOutOther
                val outBass = fillFloor + (1f - fillFloor) * rawOutBass
                val outVocal = if (vocalAware) rawOutVocal else fillFloor + (1f - fillFloor) * rawOutVocal

                val inOther = fadeIn(b, 0.35f, incomingBedEnd)
                val inDrums = fadeIn(b, 0.75f, incomingRhythmEnd)
                val inBass = fadeIn(b, 2.0f, incomingRhythmEnd)
                val inVocal =
                    when {
                        !vocalAware -> fadeIn(b, 2.5f, incomingBedEnd)
                        report.cueSynchronousVocalEntry.enabled -> fadeIn(b, max(0.5f, cueBar - 0.15f), cueBar + 0.2f)
                        else -> fadeIn(b, max(5.2f, cueBar + 0.15f), 8.0f)
                    }

                val lowReveal = if (frequencyStaging) fadeIn(b, 1.5f, incomingRhythmEnd) else 1f
                val darkness =
                    if (frequencyStaging) {
                        fadeIn(b, 4.0f, 6.5f) * fadeOut(b, 7.0f, 8.0f)
                    } else {
                        0f
                    }
                val echoSend =
                    if (vocalAware) {
                        smoothRamp(b, vocalStart - 0.6f, vocalStart - 0.2f, 0f, 1f) *
                            smoothRamp(b, vocalStart + 0.15f, vocalEnd - 0.15f, 1f, 0f)
                    } else {
                        0f
                    }
                val outFull = (0.34f * outOther + 0.33f * rawOutDrum + 0.33f * outBass).coerceIn(0f, 1f)
                val inFull = (0.34f * inOther + 0.33f * inDrums + 0.33f * inBass).coerceIn(0f, 1f)
                AutomixBandGains(
                    outgoingFull = outFull,
                    outgoingLow = outBass,
                    outgoingMid = (0.5f * outOther + 0.5f * outVocal).coerceIn(0f, 1f),
                    outgoingHigh = (outOther * (1f - 0.35f * darkness)).coerceIn(0f, 1f),
                    incomingFull = inFull,
                    incomingLow = (inBass * lowReveal).coerceIn(0f, 1f),
                    incomingMid = (0.55f * inOther + 0.45f * inVocal).coerceIn(0f, 1f),
                    incomingHigh = inOther,
                    outgoingVocal = outVocal,
                    incomingVocal = inVocal,
                    outgoingDarkness = darkness,
                    incomingLowReveal = lowReveal,
                    echoSend = echoSend,
                    loudnessGain = interpolateLoudnessGain(report.loudnessCurveDb, progress, loudnessControlEnabled),
                )
            }
        }
    }

    fun phaseFor(
        bar: Float,
        totalBars: Int,
        report: AutomixAnalysisReport,
        qaFallback: Boolean,
    ): AutomixTransitionPhase {
        if (qaFallback) return AutomixTransitionPhase.FALLBACK
        val progress = (bar / totalBars.coerceAtLeast(1)).coerceIn(0f, 1f)
        return when {
            progress >= 0.999f -> AutomixTransitionPhase.COMPLETED
            progress >= 0.75f -> AutomixTransitionPhase.TEMPO_RELEASE
            bar >= report.vocalHandoff.fadeStartBar -> AutomixTransitionPhase.VOCAL_HANDOFF
            progress >= 0.25f -> AutomixTransitionPhase.BASS_SWAP
            else -> AutomixTransitionPhase.PRE_BLEND
        }
    }

    /** Run full pair analysis using captured acoustic profiles when available or deterministic estimates otherwise. */
    fun analyzePair(
        outgoingSong: SongItem,
        incomingSong: SongItem,
        outgoingProfile: AutomixTrackProfile? = null,
        incomingProfile: AutomixTrackProfile? = null,
        mode: AutomixTransitionMode = AutomixTransitionMode.STEM_AWARE,
        transitionBars: Int = DEFAULT_TRANSITION_BARS,
        cueSensitivity: Double = DEFAULT_CUE_SENSITIVITY,
        releaseDurationSeconds: Double = DEFAULT_TEMPO_RELEASE_SECONDS,
        qualityGateEnabled: Boolean = true,
        keyAnalysisEnabled: Boolean = true,
        analyzedAtEpochMs: Long = 0L,
    ): AutomixAnalysisReport {
        val requestedBars =
            if (transitionBars <= AUTO_TRANSITION_BARS) {
                AUTO_TRANSITION_BARS
            } else {
                transitionBars.coerceIn(MIN_TRANSITION_BARS, MAX_TRANSITION_BARS)
            }
        val outDuration = (outgoingProfile?.durationSeconds?.takeIf { it > 1.0 } ?: outgoingSong.duration?.takeIf { it > 0L }?.toDouble() ?: 180.0)
        val inDuration = (incomingProfile?.durationSeconds?.takeIf { it > 1.0 } ?: incomingSong.duration?.takeIf { it > 0L }?.toDouble() ?: 180.0)

        val outMinFrames = outgoingProfile?.let { max(80, (4.0 / it.frameSeconds.coerceAtLeast(0.005)).roundToInt()) } ?: Int.MAX_VALUE
        val inMinFrames = incomingProfile?.let { max(80, (4.0 / it.frameSeconds.coerceAtLeast(0.005)).roundToInt()) } ?: Int.MAX_VALUE
        val outHasTempoAudio = outgoingProfile != null && outgoingProfile.capturedFrames >= outMinFrames
        val inHasTempoAudio = incomingProfile != null && incomingProfile.capturedFrames >= inMinFrames
        val usedCaptured = outgoingProfile?.hasCapturedAudio == true || incomingProfile?.hasCapturedAudio == true

        // Step 1: Analyze and cache each track's canonical BPM independently.
        // PRE_SCANNED results always win over partial LIVE_CAPTURE snippets.
        val existingOutTempo = AutomixAnalysisStore.getCachedTempo(outgoingSong.id)
        val shouldAnalyzeOut =
            outHasTempoAudio &&
                (
                    existingOutTempo == null ||
                        (outgoingProfile.source == AutomixTempoSource.PRE_SCANNED && existingOutTempo.source != AutomixTempoSource.PRE_SCANNED) ||
                        (
                            outgoingProfile.source == existingOutTempo.source &&
                                outgoingProfile.capturedFrames >= existingOutTempo.analyzedFrames + 400
                        )
                )
        val outCachedTempo =
            if (shouldAnalyzeOut) {
                estimateTrackTempo(outgoingProfile)?.let { AutomixAnalysisStore.saveCachedTempo(outgoingSong.id, it) } ?: existingOutTempo
            } else {
                existingOutTempo
            }

        val existingInTempo = AutomixAnalysisStore.getCachedTempo(incomingSong.id)
        val shouldAnalyzeIn =
            inHasTempoAudio &&
                (
                    existingInTempo == null ||
                        (incomingProfile.source == AutomixTempoSource.PRE_SCANNED && existingInTempo.source != AutomixTempoSource.PRE_SCANNED) ||
                        (
                            incomingProfile.source == existingInTempo.source &&
                                incomingProfile.capturedFrames >= existingInTempo.analyzedFrames + 400
                        )
                )
        val inCachedTempo =
            if (shouldAnalyzeIn) {
                estimateTrackTempo(incomingProfile)?.let { AutomixAnalysisStore.saveCachedTempo(incomingSong.id, it) } ?: existingInTempo
            } else {
                existingInTempo
            }

        val outTempoSource = outCachedTempo?.source ?: AutomixTempoSource.PENDING
        val inTempoSource = inCachedTempo?.source ?: AutomixTempoSource.PENDING
        val bothAnalyzed = outCachedTempo != null && inCachedTempo != null

        // Step 2: Keep displayed BPMs strictly independent and honest (0.0 = PENDING, never copied from the other track).
        val reportedOutBpm = outCachedTempo?.bpm ?: 0.0
        val reportedRawInBpm = inCachedTempo?.bpm ?: 0.0
        val planOutBpm = outCachedTempo?.bpm ?: inCachedTempo?.bpm ?: TEMPO_CENTRALITY_BPM
        val planInBpm =
            if (bothAnalyzed) {
                octaveAlignedBpm(planOutBpm, inCachedTempo.bpm).coerceIn(MIN_TEMPO_BPM * 0.5, MAX_TEMPO_BPM * 2.0)
            } else {
                planOutBpm
            }
        val reportedInBpm = if (inCachedTempo != null) planInBpm else 0.0
        val outConfidence = outCachedTempo?.confidence ?: 0.0
        val inConfidence = inCachedTempo?.confidence ?: 0.0
        val outCandidates = outCachedTempo?.candidates ?: emptyList()
        val inCandidates = inCachedTempo?.candidates ?: emptyList()

        val outKey = if (keyAnalysisEnabled) AutomixAnalysisStore.getCachedKey(outgoingSong.id) else null
        val inKey = if (keyAnalysisEnabled) AutomixAnalysisStore.getCachedKey(incomingSong.id) else null
        val keyCompatibility = AutomixKeyAnalyzer.compatibility(outKey, inKey, keyAnalysisEnabled)

        // Step 3: Select the best-fitting transition style when AUTO mode is active.
        val (selectedMode, selectionReason) =
            selectBestTransitionMode(
                requestedMode = mode,
                outgoingBpm = planOutBpm,
                incomingBpm = planInBpm,
                outgoingConfidence = outConfidence,
                incomingConfidence = inConfidence,
                bothAnalyzed = bothAnalyzed,
                transitionBars = requestedBars,
                outgoingProfile = outgoingProfile,
                incomingProfile = incomingProfile,
                keyCompatibility = keyCompatibility,
            )

        // Step 4: Select the best-fitting transition length when AUTO bars are active.
        val (bars, barsSelectionReason) =
            selectBestTransitionBars(
                requestedBars = requestedBars,
                selectedMode = selectedMode,
                outgoingBpm = planOutBpm,
                outgoingDurationSeconds = outDuration,
                incomingDurationSeconds = inDuration,
                bothAnalyzed = bothAnalyzed,
                outgoingProfile = outgoingProfile,
                incomingProfile = incomingProfile,
                keyCompatibility = keyCompatibility,
            )
        val transitionBeats = bars * PULSES_PER_BAR

        val outFlux = if (outgoingProfile != null) computeMultiBandFluxOnset(outgoingProfile) else FloatArray(0)
        val inFlux = if (incomingProfile != null) computeMultiBandFluxOnset(incomingProfile) else FloatArray(0)

        val outBeats =
            trackBeats(
                onset = outFlux,
                sampleRate = outgoingProfile?.sampleRate ?: ANALYSIS_SAMPLE_RATE,
                hopLength = outgoingProfile?.hopLength ?: ONSET_HOP_LENGTH,
                tempoBpm = planOutBpm,
                durationSeconds = outDuration,
            )
        val inBeats =
            trackBeats(
                onset = inFlux,
                sampleRate = incomingProfile?.sampleRate ?: ANALYSIS_SAMPLE_RATE,
                hopLength = incomingProfile?.hopLength ?: ONSET_HOP_LENGTH,
                tempoBpm = planInBpm,
                durationSeconds = inDuration,
            )

        val outCueCandidates =
            if (outgoingProfile?.hasCapturedAudio == true) {
                detectStructuralCueCandidates(outgoingProfile.fullRmsDb, outgoingProfile.lowBandDb, outgoingProfile.frameSeconds, cueSensitivity)
            } else {
                emptyList()
            }
        val inCueCandidates =
            if (incomingProfile?.hasCapturedAudio == true) {
                detectStructuralCueCandidates(incomingProfile.fullRmsDb, incomingProfile.lowBandDb, incomingProfile.frameSeconds, cueSensitivity)
            } else {
                emptyList()
            }

        val outCue = chooseCue(outCueCandidates, outBeats, outgoing = true, transitionBeats = transitionBeats)
        val inCue = chooseCue(inCueCandidates, inBeats, outgoing = false, transitionBeats = transitionBeats)

        val rawTransitionSec = transitionBeats * (60.0 / planOutBpm)
        val maxAllowedSec = min(outDuration * 0.45, inDuration * 0.45).coerceAtLeast(1.0)
        val upperTransition = min(MAX_TRANSITION_DURATION_SECONDS, maxAllowedSec).coerceAtLeast(1.0)
        val transitionDuration = rawTransitionSec.coerceIn(1.0, upperTransition)
        val outStart = (outCue.snappedSeconds - transitionDuration).coerceIn(0.0, max(0.0, outDuration - transitionDuration))
        val inStart = (inCue.snappedSeconds - transitionDuration * 0.5).coerceIn(0.0, max(0.0, inDuration - transitionDuration))
        val beatLocked = isBeatLockedMode(selectedMode)
        val stretchRate =
            if (bothAnalyzed && beatLocked) {
                (planOutBpm / planInBpm).coerceIn(CUE_VOCAL_MIN_PLAYBACK_RATE, CUE_VOCAL_MAX_PLAYBACK_RATE)
            } else {
                1.0
            }
        val cueBar = ((bars * 0.5f) + 0.5f * ((inCue.snappedSeconds - inStart) / transitionDuration).toFloat().coerceIn(0f, 1f) - 0.25f)
            .coerceIn(bars * 0.35f, bars * 0.85f)

        val vocalHandoff =
            detectVocalHandoff(
                vocalBandDb = outgoingProfile?.vocalBandDb ?: FloatArray(0),
                frameSeconds = outgoingProfile?.frameSeconds ?: 0.01,
                transitionStartSeconds = outStart,
                transitionDurationSeconds = transitionDuration,
                transitionBars = bars,
            )

        val tempoMap =
            buildTempoMap(
                outgoingBpm = planOutBpm,
                incomingBpm = if (bothAnalyzed && beatLocked) planInBpm else planOutBpm,
                transitionStartSeconds = inStart,
                cueTargetSeconds = inCue.snappedSeconds,
                releaseDurationSeconds = releaseDurationSeconds,
            )
        val vocalReveal =
            detectNextVocalLineStart(
                vocalBandDb = incomingProfile?.vocalBandDb ?: FloatArray(0),
                frameSeconds = incomingProfile?.frameSeconds ?: 0.01,
                releaseEndSeconds = inStart + transitionDuration + releaseDurationSeconds,
            )
        val cueVocalEntry =
            planCueSynchronousVocalEntry(
                incomingVocalDb = incomingProfile?.vocalBandDb ?: FloatArray(0),
                outgoingVocalDb = outgoingProfile?.vocalBandDb ?: FloatArray(0),
                frameSeconds = incomingProfile?.frameSeconds ?: outgoingProfile?.frameSeconds ?: 0.01,
                incomingCueSeconds = inCue.snappedSeconds,
                incomingTransitionStartSeconds = inStart,
                incomingTransitionEndSeconds = inStart + transitionDuration,
                outgoingCueSeconds = outCue.snappedSeconds,
                outgoingQuietThresholdDb = vocalHandoff.quietThresholdDb,
                playbackRate = stretchRate,
            )

        val outQa =
            evaluateDrumGridQa(
                onset = outFlux,
                sampleRate = outgoingProfile?.sampleRate ?: ANALYSIS_SAMPLE_RATE,
                hopLength = outgoingProfile?.hopLength ?: ONSET_HOP_LENGTH,
                bpm = planOutBpm,
                windowStartSeconds = outStart,
                transitionDurationSeconds = transitionDuration,
            )
        val inQa =
            evaluateDrumGridQa(
                onset = inFlux,
                sampleRate = incomingProfile?.sampleRate ?: ANALYSIS_SAMPLE_RATE,
                hopLength = incomingProfile?.hopLength ?: ONSET_HOP_LENGTH,
                bpm = planInBpm,
                windowStartSeconds = inStart,
                transitionDurationSeconds = transitionDuration,
            )

        val loudnessCurve =
            computeLoudnessCurveDb(
                outgoingFullDb = outgoingProfile?.fullRmsDb ?: FloatArray(0),
                incomingFullDb = incomingProfile?.fullRmsDb ?: FloatArray(0),
            )
        val fillLevel =
            (10.0.pow(-OUTGOING_FILL_TARGET_DB_BELOW_INCOMING / 20.0)).toFloat()
                .coerceIn(OUTGOING_FILL_MIN_GAIN, OUTGOING_FILL_MAX_GAIN)

        val outDriftFail = outHasTempoAudio && !outQa.passed && beatLocked
        val inDriftFail = inHasTempoAudio && !inQa.passed && beatLocked
        val driftFailure = qualityGateEnabled && (outDriftFail || inDriftFail)
        val tempoSpreadFailure =
            qualityGateEnabled &&
                bothAnalyzed &&
                beatLocked &&
                abs(ln(planOutBpm / planInBpm)) > 0.28
        val qaPassed = !driftFailure && !tempoSpreadFailure
        val fallbackReason =
            when {
                tempoSpreadFailure -> "tempo_spread"
                driftFailure -> "drum_drift"
                else -> null
            }

        return AutomixAnalysisReport(
            outgoingSongId = outgoingSong.id,
            outgoingTitle = outgoingSong.title,
            outgoingArtist = outgoingSong.artists.joinToString { it.name },
            outgoingDurationSeconds = outDuration,
            incomingSongId = incomingSong.id,
            incomingTitle = incomingSong.title,
            incomingArtist = incomingSong.artists.joinToString { it.name },
            incomingDurationSeconds = inDuration,
            mode = selectedMode,
            requestedMode = mode,
            selectionReason = selectionReason,
            usedCapturedAudio = usedCaptured,
            transitionBeats = transitionBeats,
            transitionBars = bars,
            requestedBars = requestedBars,
            barsSelectionReason = barsSelectionReason,
            transitionDurationSeconds = transitionDuration,
            outgoingEstimatedBpm = reportedOutBpm,
            incomingEstimatedBpm = reportedInBpm,
            incomingRawBpm = reportedRawInBpm,
            outgoingBpmConfidence = outConfidence,
            incomingBpmConfidence = inConfidence,
            outgoingTempoSource = outTempoSource,
            incomingTempoSource = inTempoSource,
            keyAnalysisEnabled = keyAnalysisEnabled,
            outgoingKeyName = outKey?.keyName.orEmpty(),
            outgoingKeyCamelot = outKey?.camelotCode.orEmpty(),
            outgoingKeyConfidence = outKey?.confidence ?: 0.0,
            incomingKeyName = inKey?.keyName.orEmpty(),
            incomingKeyCamelot = inKey?.camelotCode.orEmpty(),
            incomingKeyConfidence = inKey?.confidence ?: 0.0,
            keyCompatibility = keyCompatibility,
            incomingMatchedBpm = if (bothAnalyzed) planInBpm * stretchRate else 0.0,
            incomingTimeStretchRate = stretchRate,
            outgoingCueCandidateSeconds = outCue.candidateSeconds,
            outgoingCueSnappedSeconds = outCue.snappedSeconds,
            outgoingTransitionStartSeconds = outStart,
            outgoingCueSource = outCue.source,
            incomingCueCandidateSeconds = inCue.candidateSeconds,
            incomingCueSnappedSeconds = inCue.snappedSeconds,
            incomingTransitionStartSeconds = inStart,
            incomingCueSource = inCue.source,
            incomingCueBar = cueBar,
            cueSensitivity = cueSensitivity,
            outgoingFillLevel = fillLevel,
            outgoingTempoCandidates = outCandidates,
            incomingTempoCandidates = inCandidates,
            vocalHandoff = vocalHandoff,
            incomingVocalReveal = vocalReveal,
            cueSynchronousVocalEntry = cueVocalEntry,
            tempoMap = tempoMap,
            outgoingDrumQa = outQa,
            incomingDrumQa = inQa,
            loudnessCurveDb = loudnessCurve,
            qaPassed = qaPassed,
            fallbackReason = fallbackReason,
            analyzedAtEpochMs = analyzedAtEpochMs,
        )
    }

    private fun interpolateLoudnessGain(
        curveDb: List<Float>,
        progress: Float,
        enabled: Boolean,
    ): Float {
        if (!enabled || curveDb.isEmpty()) return 1f
        val scaled = progress.coerceIn(0f, 1f) * (curveDb.size - 1)
        val lo = floor(scaled).toInt().coerceIn(0, curveDb.lastIndex)
        val hi = min(curveDb.lastIndex, lo + 1)
        val frac = scaled - lo
        val db = curveDb[lo] + (curveDb[hi] - curveDb[lo]) * frac
        return 10.0.pow(db / 20.0).toFloat().coerceIn(0.7f, 1.8f)
    }

    private fun buildUniformBeats(
        start: Double,
        duration: Double,
        period: Double,
    ): List<Double> {
        val result = mutableListOf<Double>()
        var t = start
        while (t <= duration) {
            result += t
            t += period
        }
        return result
    }

    private fun nearestIndex(
        values: List<Double>,
        target: Double,
    ): Int {
        var bestIdx = 0
        var bestDist = abs(values[0] - target)
        for (i in 1 until values.size) {
            val d = abs(values[i] - target)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) 0.5 * (sorted[mid - 1] + sorted[mid]) else sorted[mid]
    }

    private fun percentile(
        values: List<Double>,
        p: Double,
    ): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val idx = ((p / 100.0) * (sorted.size - 1)).coerceIn(0.0, sorted.lastIndex.toDouble())
        val lo = floor(idx).toInt()
        val hi = min(sorted.lastIndex, lo + 1)
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (idx - lo)
    }
}
