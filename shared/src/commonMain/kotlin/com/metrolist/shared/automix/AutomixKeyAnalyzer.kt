/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure Kotlin musical key analyzer using a 4x-decimated Hann-windowed Goertzel chromagram
 * (36 semitone bins spanning C2..B4 folded into 12 pitch classes) correlated against
 * Krumhansl-Schmuckler major/minor key profiles and mapped to the Camelot wheel.
 */
class AutomixKeyCollector(
    val songId: String,
    sampleRate: Int,
    private val channels: Int,
    val source: AutomixTempoSource = AutomixTempoSource.PRE_SCANNED,
) {
    companion object {
        private const val DECIMATION = 4
        private const val WINDOW_SIZE = 4_096
        private const val HOP_SIZE = 2_048
        private const val MIN_SILENCE_RMS = 0.008f
        private const val LOW_OCTAVE_WEIGHT = 1.15
        private const val MID_OCTAVE_WEIGHT = 1.05
        private const val HIGH_OCTAVE_WEIGHT = 0.90
        private const val MIN_FRAMES_REQUIRED = 6
    }

    private val ch = channels.coerceIn(1, 2)
    private val effectiveRate = sampleRate.coerceAtLeast(8_000).toDouble() / DECIMATION
    private val decimateStep = DECIMATION
    private var decimateSum = 0.0
    private var decimateCount = 0

    private val window = FloatArray(WINDOW_SIZE)
    private var windowPos = 0
    private val hann = FloatArray(WINDOW_SIZE) { i -> (0.5 * (1.0 - cos(2.0 * PI * i / (WINDOW_SIZE - 1)))).toFloat() }

    // 36 pitch bins: C2 (MIDI 36) .. B4 (MIDI 71).
    private val pitchCoeffs = DoubleArray(36)
    private val pitchWeights = DoubleArray(36)
    private val chromaAccum = DoubleArray(12)
    private var analyzedFrames = 0

    init {
        for (i in 0 until 36) {
            val midi = 36 + i
            val freq = 440.0 * 2.0.pow((midi - 69) / 12.0)
            val omega = 2.0 * PI * (freq / effectiveRate)
            pitchCoeffs[i] = 2.0 * cos(omega)
            pitchWeights[i] =
                when {
                    i < 12 -> LOW_OCTAVE_WEIGHT
                    i < 24 -> MID_OCTAVE_WEIGHT
                    else -> HIGH_OCTAVE_WEIGHT
                }
        }
    }

    fun consumePcm16(
        samples: ShortArray,
        sampleCount: Int,
    ) {
        val frames = sampleCount / ch
        var idx = 0
        for (f in 0 until frames) {
            var mono = 0f
            for (c in 0 until ch) {
                mono += samples[idx++] / 32768f
            }
            decimateSum += (mono / ch).toDouble()
            decimateCount++
            if (decimateCount >= decimateStep) {
                val decimatedSample = (decimateSum / decimateStep).toFloat()
                decimateSum = 0.0
                decimateCount = 0
                pushSample(decimatedSample)
            }
        }
    }

    private fun pushSample(s: Float) {
        window[windowPos++] = s
        if (windowPos >= WINDOW_SIZE) {
            processWindow()
            // 50% overlap keeps chord transitions well-sampled at low CPU cost.
            window.copyInto(window, destinationOffset = 0, startIndex = HOP_SIZE, endIndex = WINDOW_SIZE)
            windowPos = WINDOW_SIZE - HOP_SIZE
        }
    }

    private fun processWindow() {
        var energy = 0.0
        for (i in 0 until WINDOW_SIZE) {
            val v = window[i]
            energy += v * v
        }
        val rms = sqrt(energy / WINDOW_SIZE).toFloat()
        if (rms < MIN_SILENCE_RMS) return

        val weightByRms = rms.toDouble().coerceAtMost(0.5)
        for (b in 0 until 36) {
            val coeff = pitchCoeffs[b]
            var s0 = 0.0
            var s1 = 0.0
            var s2 = 0.0
            for (i in 0 until WINDOW_SIZE) {
                s0 = window[i] * hann[i] + coeff * s1 - s2
                s2 = s1
                s1 = s0
            }
            val magSq = max(0.0, s1 * s1 + s2 * s2 - coeff * s1 * s2)
            chromaAccum[b % 12] += sqrt(magSq) * pitchWeights[b] * weightByRms
        }
        analyzedFrames++
    }

    fun buildEstimate(): AutomixCachedKey? {
        if (analyzedFrames < MIN_FRAMES_REQUIRED) return null
        return AutomixKeyAnalyzer.estimateFromChroma(
            chroma = chromaAccum,
            analyzedFrames = analyzedFrames,
            source = source,
        )
    }
}

object AutomixKeyAnalyzer {
    private val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    // Krumhansl-Schmuckler major and minor key profiles (index 0 = tonic).
    private val MAJOR_PROFILE =
        doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR_PROFILE =
        doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    // Camelot wheel numbers by pitch class index (0=C, 1=C#, ..., 11=B).
    private val MAJOR_CAMELOT = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)
    private val MINOR_CAMELOT = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)

    fun estimateFromChroma(
        chroma: DoubleArray,
        analyzedFrames: Int,
        source: AutomixTempoSource = AutomixTempoSource.PRE_SCANNED,
    ): AutomixCachedKey? {
        if (chroma.size < 12) return null
        val total = chroma.sum()
        if (total <= 1e-9 || !total.isFinite()) return null
        val norm = DoubleArray(12) { chroma[it] / total }

        var bestPitch = 0
        var bestIsMinor = false
        var bestCorr = Double.NEGATIVE_INFINITY
        var secondCorr = Double.NEGATIVE_INFINITY

        for (tonic in 0 until 12) {
            val majCorr = pearsonRotated(norm, MAJOR_PROFILE, tonic)
            if (majCorr > bestCorr) {
                secondCorr = bestCorr
                bestCorr = majCorr
                bestPitch = tonic
                bestIsMinor = false
            } else if (majCorr > secondCorr) {
                secondCorr = majCorr
            }

            val minCorr = pearsonRotated(norm, MINOR_PROFILE, tonic)
            if (minCorr > bestCorr) {
                secondCorr = bestCorr
                bestCorr = minCorr
                bestPitch = tonic
                bestIsMinor = true
            } else if (minCorr > secondCorr) {
                secondCorr = minCorr
            }
        }

        if (!bestCorr.isFinite() || bestCorr <= 0.05) return null
        val margin = (bestCorr - secondCorr.coerceAtLeast(0.0)).coerceIn(0.0, 0.5)
        // Combine absolute profile correlation with margin over runner-up key.
        val confidence = (0.55 * bestCorr.coerceIn(0.0, 1.0) + 0.45 * (margin / 0.22).coerceIn(0.0, 1.0)).coerceIn(0.0, 1.0)
        val keyName = "${NOTE_NAMES[bestPitch]} ${if (bestIsMinor) "min" else "maj"}"
        val camelotNum = if (bestIsMinor) MINOR_CAMELOT[bestPitch] else MAJOR_CAMELOT[bestPitch]
        val camelotCode = "$camelotNum${if (bestIsMinor) "A" else "B"}"

        return AutomixCachedKey(
            keyName = keyName,
            camelotCode = camelotCode,
            camelotNumber = camelotNum,
            isMinor = bestIsMinor,
            confidence = (confidence * 100.0).roundToInt() / 100.0,
            analyzedFrames = analyzedFrames,
            source = source,
        )
    }

    /** Compute harmonic mixing compatibility between two Camelot keys. */
    fun compatibility(
        outgoing: AutomixCachedKey?,
        incoming: AutomixCachedKey?,
        enabled: Boolean,
    ): AutomixKeyCompatibility {
        if (!enabled || outgoing == null || incoming == null) return AutomixKeyCompatibility.UNKNOWN
        if (outgoing.confidence < 0.22 || incoming.confidence < 0.22) return AutomixKeyCompatibility.UNKNOWN
        val rawDiff = abs(outgoing.camelotNumber - incoming.camelotNumber)
        val wheelDist = min(rawDiff, 12 - rawDiff)
        return when {
            wheelDist == 0 && outgoing.isMinor == incoming.isMinor -> AutomixKeyCompatibility.PERFECT_MATCH
            wheelDist == 0 && outgoing.isMinor != incoming.isMinor -> AutomixKeyCompatibility.RELATIVE_MATCH
            wheelDist == 1 && outgoing.isMinor == incoming.isMinor -> AutomixKeyCompatibility.HARMONIC
            wheelDist == 2 && outgoing.isMinor == incoming.isMinor -> AutomixKeyCompatibility.ENERGY_SHIFT
            else -> AutomixKeyCompatibility.CLASH
        }
    }

    private fun pearsonRotated(
        chroma: DoubleArray,
        profile: DoubleArray,
        tonic: Int,
    ): Double {
        var meanC = 0.0
        var meanP = 0.0
        for (i in 0 until 12) {
            meanC += chroma[i]
            meanP += profile[i]
        }
        meanC /= 12.0
        meanP /= 12.0
        var num = 0.0
        var denC = 0.0
        var denP = 0.0
        for (i in 0 until 12) {
            val dc = chroma[(i + tonic) % 12] - meanC
            val dp = profile[i] - meanP
            num += dc * dp
            denC += dc * dc
            denP += dp * dp
        }
        val den = sqrt(denC * denP)
        return if (den > 1e-12) num / den else 0.0
    }
}
