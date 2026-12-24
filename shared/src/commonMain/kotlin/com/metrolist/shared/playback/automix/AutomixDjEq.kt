package com.metrolist.shared.playback.automix

import com.metrolist.shared.equalizer.EqualizerProfile
import com.metrolist.shared.equalizer.FilterType
import com.metrolist.shared.equalizer.ParametricEqBand
import com.metrolist.shared.equalizer.ParametricEqualizer
import kotlin.math.abs

/**
 * Three-band DJ EQ gain state (in dB) plus master gain compensation to avoid
 * clipping when two decks overlap in PCM16.
 */
data class DjEqGains(
    val lowDb: Double = 0.0,
    val midDb: Double = 0.0,
    val highDb: Double = 0.0,
    val compensationDb: Double = 0.0,
) {
    val isIdentity: Boolean
        get() =
            abs(lowDb) < EPSILON &&
                abs(midDb) < EPSILON &&
                abs(highDb) < EPSILON &&
                abs(compensationDb) < EPSILON

    fun interpolatedToward(
        target: DjEqGains,
        alpha: Double,
    ): DjEqGains {
        val t = alpha.coerceIn(0.0, 1.0)
        return DjEqGains(
            lowDb = lowDb + (target.lowDb - lowDb) * t,
            midDb = midDb + (target.midDb - midDb) * t,
            highDb = highDb + (target.highDb - highDb) * t,
            compensationDb = compensationDb + (target.compensationDb - compensationDb) * t,
        )
    }

    companion object {
        val IDENTITY = DjEqGains()
        private const val EPSILON = 0.05
    }
}

/**
 * Pair of independent EQ gain states for the outgoing (Deck A) and incoming (Deck B) tracks.
 */
data class DualDeckEqState(
    val outgoing: DjEqGains,
    val incoming: DjEqGains,
) {
    companion object {
        val IDENTITY = DualDeckEqState(DjEqGains.IDENTITY, DjEqGains.IDENTITY)
    }
}

/**
 * Computes smooth three-band DJ EQ automation curves across transition progress `[0, 1]`.
 *
 * Does not claim harmonic key mixing: EQ shapes are driven strictly by transition type
 * and bass-swap progress until real musical key detection is implemented and tested.
 */
object AutomixDjEqCurves {
    private const val LOW_CUT_DB = -18.0
    private const val MID_CUT_DB = -12.0
    private const val HIGH_CUT_DB = -10.0
    private const val MAX_OVERLAP_COMPENSATION_DB = -3.0
    private const val BASS_SWAP_HALF_WIDTH = 0.14

    fun stateAt(
        plan: TransitionPlan?,
        progress: Float,
        mixStyle: AutomixMixStyle = AutomixMixStyle.BALANCED,
        djEqEnabled: Boolean = true,
        bassSwapEnabled: Boolean = true,
    ): DualDeckEqState {
        if (plan == null || !djEqEnabled) return DualDeckEqState.IDENTITY
        val p = progress.coerceIn(0f, 1f).toDouble()
        return when (plan.type) {
            TransitionType.BEATMATCH_EQ_SWAP ->
                beatmatchEqSwap(
                    p = p,
                    swapCenter = (plan.eqBassSwapProgress ?: 0.5f).toDouble(),
                    mixStyle = mixStyle,
                    bassSwapEnabled = bassSwapEnabled,
                )
            TransitionType.HARMONIC_PHRASE_BLEND -> phraseBlend(p, bassSwapEnabled = bassSwapEnabled)
            TransitionType.ENERGY_CROSSFADE,
            TransitionType.STANDARD_CROSSFADE,
            TransitionType.CUT,
            -> DualDeckEqState.IDENTITY
        }
    }

    private fun beatmatchEqSwap(
        p: Double,
        swapCenter: Double,
        mixStyle: AutomixMixStyle,
        bassSwapEnabled: Boolean,
    ): DualDeckEqState {
        val halfWidth =
            when (mixStyle) {
                AutomixMixStyle.BEATMATCH -> 0.10
                AutomixMixStyle.BALANCED -> BASS_SWAP_HALF_WIDTH
                AutomixMixStyle.SMOOTH -> 0.22
            }
        val lowCutDb = if (mixStyle == AutomixMixStyle.SMOOTH) -14.0 else LOW_CUT_DB
        val midCutDb = if (mixStyle == AutomixMixStyle.SMOOTH) -9.0 else MID_CUT_DB
        val highCutDb = if (mixStyle == AutomixMixStyle.SMOOTH) -7.0 else HIGH_CUT_DB

        val center = swapCenter.coerceIn(0.25, 0.75)
        val swapStart = (center - halfWidth).coerceAtLeast(0.0)
        val swapEnd = (center + halfWidth).coerceAtMost(1.0)
        val swapT = smoothstep(swapStart, swapEnd, p)

        // Incoming enters bass-cut; outgoing cuts bass during the swap window when bass swap is enabled.
        val incomingLowDb = if (bassSwapEnabled) lowCutDb * (1.0 - swapT) else 0.0
        val outgoingLowDb = if (bassSwapEnabled) lowCutDb * swapT else 0.0

        // Outgoing mids/highs attenuate smoothly over the second half of the overlap.
        val outTailT = smoothstep(0.45, 1.0, p)
        val outgoingMidDb = midCutDb * outTailT
        val outgoingHighDb = highCutDb * outTailT

        // Incoming mids/highs open quickly over the first third.
        val inIntroT = smoothstep(0.0, 0.35, p)
        val incomingMidDb = (midCutDb * 0.5) * (1.0 - inIntroT)
        val incomingHighDb = (highCutDb * 0.4) * (1.0 - inIntroT)

        // Smooth bell-shaped headroom reduction peaking at mid-transition to guard PCM16 summing.
        val overlap = 4.0 * p * (1.0 - p)
        val compensationDb = MAX_OVERLAP_COMPENSATION_DB * overlap

        return DualDeckEqState(
            outgoing =
                DjEqGains(
                    cleanZero(outgoingLowDb),
                    cleanZero(outgoingMidDb),
                    cleanZero(outgoingHighDb),
                    cleanZero(compensationDb),
                ),
            incoming =
                DjEqGains(
                    cleanZero(incomingLowDb),
                    cleanZero(incomingMidDb),
                    cleanZero(incomingHighDb),
                    cleanZero(compensationDb),
                ),
        )
    }

    private fun phraseBlend(
        p: Double,
        bassSwapEnabled: Boolean = true,
    ): DualDeckEqState {
        val lowSwapT = smoothstep(0.3, 0.7, p)
        val overlap = 4.0 * p * (1.0 - p)
        val compensationDb = cleanZero((MAX_OVERLAP_COMPENSATION_DB * 0.65) * overlap)
        return DualDeckEqState(
            outgoing =
                DjEqGains(
                    lowDb = if (bassSwapEnabled) cleanZero(-9.0 * lowSwapT) else 0.0,
                    midDb = 0.0,
                    highDb = 0.0,
                    compensationDb = compensationDb,
                ),
            incoming =
                DjEqGains(
                    lowDb = if (bassSwapEnabled) cleanZero(-9.0 * (1.0 - lowSwapT)) else 0.0,
                    midDb = 0.0,
                    highDb = 0.0,
                    compensationDb = compensationDb,
                ),
        )
    }

    private fun cleanZero(value: Double): Double = if (value == 0.0) 0.0 else value

    internal fun smoothstep(
        edge0: Double,
        edge1: Double,
        x: Double,
    ): Double {
        if (edge1 <= edge0) return if (x >= edge1) 1.0 else 0.0
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }
}

/**
 * Per-deck 3-band DJ EQ filter reusing Metrolist's existing [ParametricEqualizer]
 * RBJ biquad chain and built-in peak-hold/release limiter for clipping protection.
 */
class AutomixDjEqFilter(
    sampleRateHz: Int,
    channelCount: Int,
) {
    private val equalizer = ParametricEqualizer(sampleRateHz, channelCount)
    private var currentGains = DjEqGains.IDENTITY
    private var lastAppliedProfile: EqualizerProfile? = null

    fun currentState(): DjEqGains = currentGains

    fun reset() {
        currentGains = DjEqGains.IDENTITY
        lastAppliedProfile = null
        equalizer.update(null)
        equalizer.reset()
    }

    fun canBypassPcm16(targetGains: DjEqGains): Boolean =
        targetGains.isIdentity && currentGains.isIdentity && equalizer.canBypassPcm16(0.0)

    /**
     * Smoothly interpolates toward [targetGains] and processes interleaved PCM16 samples in place.
     */
    fun processPcm16(
        samples: ShortArray,
        count: Int = samples.size,
        targetGains: DjEqGains,
        smoothingAlpha: Double = DEFAULT_SMOOTHING_ALPHA,
    ) {
        if (count <= 0) return
        if (canBypassPcm16(targetGains)) return

        currentGains =
            if (targetGains.isIdentity && currentGains.interpolatedToward(targetGains, smoothingAlpha).isIdentity) {
                DjEqGains.IDENTITY
            } else {
                currentGains.interpolatedToward(targetGains, smoothingAlpha)
            }

        val profile =
            if (currentGains.isIdentity) {
                null
            } else {
                EqualizerProfile(
                    id = "automix-dj-eq",
                    name = "Automix DJ EQ",
                    bands =
                        listOf(
                            ParametricEqBand(LOW_SHELF_HZ, currentGains.lowDb, q = SHELF_Q, filterType = FilterType.LSC),
                            ParametricEqBand(MID_PEAK_HZ, currentGains.midDb, q = MID_Q, filterType = FilterType.PK),
                            ParametricEqBand(HIGH_SHELF_HZ, currentGains.highDb, q = SHELF_Q, filterType = FilterType.HSC),
                        ),
                    preamp = currentGains.compensationDb,
                )
            }

        if (profile != lastAppliedProfile) {
            equalizer.update(profile)
            lastAppliedProfile = profile
        }
        equalizer.processPcm16(samples, count, outputGainDb = 0.0)
    }

    companion object {
        private const val LOW_SHELF_HZ = 200.0
        private const val MID_PEAK_HZ = 1_000.0
        private const val HIGH_SHELF_HZ = 4_500.0
        private const val SHELF_Q = 0.707
        private const val MID_Q = 0.9
        const val DEFAULT_SMOOTHING_ALPHA = 0.25
    }
}
