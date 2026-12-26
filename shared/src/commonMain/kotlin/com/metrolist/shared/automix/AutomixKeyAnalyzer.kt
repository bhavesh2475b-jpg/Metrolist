/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin musical key analyzer using:
 * - 4th-order Butterworth anti-aliased adaptive decimation (~5.5-6 kHz effective rate)
 * - Hann-windowed 4096-pt in-place radix-2 FFT with spectral flatness gating
 * - Local tonal peak picking with log-magnitude parabolic frequency interpolation
 * - Greedy harmonic-series overtone suppression (H2..H5) to suppress false fifth/major-third bleed
 * - Circular-mean A4 tuning estimation and tuning-corrected 36-bin -> 12-bin raised-cosine folding
 * - Separate harmonic (A2..B5) and bass (C2..E3) chromagrams with frame-level triad & segment voting
 * - Modern-music ensemble key profiles (EDMA + Sha'ath + Krumhansl-Schmuckler) mapped to Camelot wheel
 */
class AutomixKeyCollector(
    val songId: String,
    sampleRate: Int,
    channels: Int,
    val source: AutomixTempoSource = AutomixTempoSource.PRE_SCANNED,
) {
    companion object {
        private const val WINDOW_SIZE = 4_096
        private const val HOP_SIZE = 2_048
        private const val CHROMA_BINS = 36
        private const val MIN_SILENCE_RMS = 0.006f
        private const val MAX_SPECTRAL_FLATNESS = 0.65
        private const val MIN_FREQ_HZ = 55.0
        private const val MAX_FREQ_HZ = 1_150.0
        private const val MAX_PEAKS = 256
        private const val MIN_PEAK_PROMINENCE = 1.35
        private const val MIN_FRAMES_REQUIRED = 6
        private const val MAX_STORED_FRAMES = 240
        private const val BUTTERWORTH_Q1 = 0.541196100146197
        private const val BUTTERWORTH_Q2 = 1.3065629648763765
        private const val LN2 = 0.6931471805599453
        private const val MIN_TUNING_RESULTANT = 0.15
    }

    private val ch = channels.coerceIn(1, 2)
    private val inputRate = sampleRate.coerceAtLeast(8_000).toDouble()
    private val decimateStep =
        when {
            sampleRate >= 40_000 -> 8
            sampleRate >= 20_000 -> 4
            else -> 2
        }
    private val effectiveRate = inputRate / decimateStep
    private val antiAliasCutoff = min(effectiveRate * 0.23, 1_250.0)
    private val lpf1 = BiquadLowPass(antiAliasCutoff, inputRate, BUTTERWORTH_Q1)
    private val lpf2 = BiquadLowPass(antiAliasCutoff, inputRate, BUTTERWORTH_Q2)
    private var decimateCount = 0

    private val window = FloatArray(WINDOW_SIZE)
    private var windowPos = 0
    private val hann = DoubleArray(WINDOW_SIZE) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / (WINDOW_SIZE - 1))) }
    private val bitRev = IntArray(WINDOW_SIZE)

    private val minBin = max(3, floor(MIN_FREQ_HZ * WINDOW_SIZE / effectiveRate).toInt())
    private val maxBin = min(WINDOW_SIZE / 2 - 4, ceil(MAX_FREQ_HZ * WINDOW_SIZE / effectiveRate).toInt())

    // Reusable per-frame DSP buffers to avoid GC pressure during headless pre-scans.
    private val fftReal = DoubleArray(WINDOW_SIZE)
    private val fftImag = DoubleArray(WINDOW_SIZE)
    private val mag = DoubleArray(maxBin + 4)
    private val peakFreqs = DoubleArray(MAX_PEAKS)
    private val peakMags = DoubleArray(MAX_PEAKS)
    private val cleanedFreqs = DoubleArray(MAX_PEAKS)
    private val cleanedMags = DoubleArray(MAX_PEAKS)
    private val frameHarm36 = DoubleArray(CHROMA_BINS)
    private val frameBass36 = DoubleArray(CHROMA_BINS)

    private val harmAccum36 = DoubleArray(CHROMA_BINS)
    private val bassAccum36 = DoubleArray(CHROMA_BINS)
    private val storedHarmFrames = ArrayList<DoubleArray>(64)
    private val storedBassFrames = ArrayList<DoubleArray>(64)

    private var tuningCos = 0.0
    private var tuningSin = 0.0
    private var tuningWeight = 0.0
    private var analyzedFrames = 0

    init {
        var j = 0
        for (i in 1 until WINDOW_SIZE) {
            var bit = WINDOW_SIZE shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            bitRev[i] = j
        }
    }

    fun consumePcm16(
        samples: ShortArray,
        sampleCount: Int,
    ) {
        val frames = sampleCount / ch
        var idx = 0
        for (f in 0 until frames) {
            var mono = 0.0
            for (c in 0 until ch) {
                mono += samples[idx++] / 32768.0
            }
            val filtered = lpf2.process(lpf1.process(mono / ch))
            decimateCount++
            if (decimateCount >= decimateStep) {
                decimateCount = 0
                pushSample(filtered.toFloat())
            }
        }
    }

    private fun pushSample(s: Float) {
        window[windowPos++] = s
        if (windowPos >= WINDOW_SIZE) {
            processWindow()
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

        for (i in 0 until WINDOW_SIZE) {
            fftReal[i] = window[i] * hann[i]
            fftImag[i] = 0.0
        }
        fftRadix2InPlace(fftReal, fftImag)

        for (k in 0..maxBin + 3) {
            mag[k] = hypot(fftReal[k], fftImag[k])
        }

        // Skip broadband/percussive frames (drums, applause, noise bursts) using spectral flatness.
        var logSum = 0.0
        var linSum = 0.0
        val binCount = maxBin - minBin + 1
        for (k in minBin..maxBin) {
            val power = mag[k] * mag[k] + 1e-12
            logSum += ln(power)
            linSum += power
        }
        val flatness = exp(logSum / binCount) / (linSum / binCount)
        if (!flatness.isFinite() || flatness > MAX_SPECTRAL_FLATNESS) return
        val harmonicity = (1.0 - flatness).coerceIn(0.15, 1.0)

        // Local tonal peak picking with log-magnitude parabolic frequency interpolation.
        var peakCount = 0
        var frameMax = 0.0
        for (k in minBin..maxBin) {
            val mk = mag[k]
            if (mk <= mag[k - 1] || mk < mag[k + 1] || mk < 1e-5) continue
            val lo = max(1, k - 6)
            val hi = min(mag.lastIndex, k + 6)
            var localSum = 0.0
            var localCount = 0
            for (n in lo..hi) {
                if (abs(n - k) >= 2) {
                    localSum += mag[n]
                    localCount++
                }
            }
            val localMean = localSum / max(1, localCount)
            if (mk < localMean * MIN_PEAK_PROMINENCE) continue

            val la = ln(max(1e-9, mag[k - 1]))
            val lb = ln(max(1e-9, mk))
            val lc = ln(max(1e-9, mag[k + 1]))
            val denom = la - 2.0 * lb + lc
            val delta =
                if (abs(denom) > 1e-9) {
                    (0.5 * (la - lc) / denom).coerceIn(-0.5, 0.5)
                } else {
                    0.0
                }
            val pFreq = (k + delta) * effectiveRate / WINDOW_SIZE
            val pMag = exp(lb - 0.25 * (la - lc) * delta)
            if (!pFreq.isFinite() || !pMag.isFinite()) continue
            if (peakCount < MAX_PEAKS) {
                peakFreqs[peakCount] = pFreq
                peakMags[peakCount] = pMag
                peakCount++
                if (pMag > frameMax) frameMax = pMag
            }
        }
        if (peakCount == 0 || frameMax <= 1e-6) return

        // Suppress expected H2..H5 overtone energy contributed by stronger lower fundamentals.
        var cleanedCount = 0
        var cleanedMax = 0.0
        for (i in 0 until peakCount) {
            val f = peakFreqs[i]
            val m = peakMags[i]
            var residual = m
            for (h in 2..5) {
                val fFund = f / h
                if (fFund < MIN_FREQ_HZ) continue
                val tol = fFund * 0.025
                for (j in 0 until i) {
                    val ff = peakFreqs[j]
                    if (ff > fFund + tol) break
                    if (abs(ff - fFund) <= tol && peakMags[j] > m * 0.35) {
                        val atten =
                            when (h) {
                                3 -> 0.85
                                5 -> 0.90
                                2 -> 0.60
                                else -> 0.50
                            }
                        residual -= min(residual * 0.88, (peakMags[j] / h) * atten)
                        break
                    }
                }
            }
            if (residual > frameMax * 0.02) {
                cleanedFreqs[cleanedCount] = f
                cleanedMags[cleanedCount] = max(0.0, residual)
                if (residual > cleanedMax) cleanedMax = residual
                cleanedCount++
            }
        }
        if (cleanedCount == 0 || cleanedMax <= 1e-6) return

        frameHarm36.fill(0.0)
        frameBass36.fill(0.0)
        for (i in 0 until cleanedCount) {
            val pFreq = cleanedFreqs[i]
            val pMag = cleanedMags[i]
            val midi = 69.0 + 12.0 * (ln(pFreq / 440.0) / LN2)
            if (midi < 35.5 || midi > 83.5) continue
            val wMag = ln(1.0 + 5.0 * (pMag / cleanedMax))
            val pos36 = (((midi % 12.0) + 12.0) % 12.0) * 3.0
            val b0 = floor(pos36).toInt() % CHROMA_BINS
            val b1 = (b0 + 1) % CHROMA_BINS
            val frac = pos36 - floor(pos36)

            // Full bass range (C2..E3) keeps basslines intact instead of splitting at C3.
            if (midi <= 52.5) {
                val bassWeight = if (midi >= 40.0) 1.0 else 0.80
                frameBass36[b0] += wMag * bassWeight * (1.0 - frac)
                frameBass36[b1] += wMag * bassWeight * frac
            }
            if (midi >= 45.0) {
                val octWeight = if (midi < 72.0) 1.15 else 0.85
                frameHarm36[b0] += wMag * octWeight * (1.0 - frac)
                frameHarm36[b1] += wMag * octWeight * frac
                if (midi >= 48.0 && midi < 80.0) {
                    val dev = midi - midi.roundToInt()
                    val angle = 2.0 * PI * dev
                    tuningCos += cos(angle) * wMag
                    tuningSin += sin(angle) * wMag
                    tuningWeight += wMag
                }
            }
        }

        var hNormSq = 0.0
        var bNormSq = 0.0
        for (i in 0 until CHROMA_BINS) {
            hNormSq += frameHarm36[i] * frameHarm36[i]
            bNormSq += frameBass36[i] * frameBass36[i]
        }
        val hNorm = sqrt(hNormSq)
        val bNorm = sqrt(bNormSq)
        if (hNorm <= 1e-6) return

        val frameWeight = harmonicity * min(0.7, sqrt(rms.toDouble()))
        val normHarmCopy = if (storedHarmFrames.size < MAX_STORED_FRAMES) DoubleArray(CHROMA_BINS) else null
        val normBassCopy =
            if (normHarmCopy != null && bNorm > 1e-6) DoubleArray(CHROMA_BINS) else null

        for (i in 0 until CHROMA_BINS) {
            val hv = (frameHarm36[i] / hNorm) * frameWeight
            harmAccum36[i] += hv
            normHarmCopy?.set(i, hv)
            if (bNorm > 1e-6) {
                val bv = (frameBass36[i] / bNorm) * frameWeight
                bassAccum36[i] += bv
                normBassCopy?.set(i, bv)
            }
        }
        if (normHarmCopy != null) {
            storedHarmFrames.add(normHarmCopy)
            storedBassFrames.add(normBassCopy ?: DoubleArray(0))
        }
        analyzedFrames++
    }

    private fun fftRadix2InPlace(
        real: DoubleArray,
        imag: DoubleArray,
    ) {
        val n = real.size
        for (i in 0 until n) {
            val j = bitRev[i]
            if (i < j) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }
        var length = 2
        while (length <= n) {
            val half = length shr 1
            val angle = -2.0 * PI / length
            val wLenR = cos(angle)
            val wLenI = sin(angle)
            var i = 0
            while (i < n) {
                var wr = 1.0
                var wi = 0.0
                for (k in 0 until half) {
                    val idx1 = i + k
                    val idx2 = idx1 + half
                    val vr = real[idx2] * wr - imag[idx2] * wi
                    val vi = real[idx2] * wi + imag[idx2] * wr
                    real[idx2] = real[idx1] - vr
                    imag[idx2] = imag[idx1] - vi
                    real[idx1] += vr
                    imag[idx1] += vi
                    val nextWr = wr * wLenR - wi * wLenI
                    wi = wr * wLenI + wi * wLenR
                    wr = nextWr
                }
                i += length
            }
            length = length shl 1
        }
    }

    fun buildEstimate(): AutomixCachedKey? {
        if (analyzedFrames < MIN_FRAMES_REQUIRED) return null
        val resultant = if (tuningWeight > 1e-9) hypot(tuningCos, tuningSin) / tuningWeight else 0.0
        val tuningSemitones =
            if (resultant >= MIN_TUNING_RESULTANT) {
                atan2(tuningSin, tuningCos) / (2.0 * PI)
            } else {
                0.0
            }
        val tuningShiftBins = tuningSemitones * 3.0
        val harm12 = AutomixKeyAnalyzer.fold36To12(harmAccum36, tuningShiftBins, power = 0.85)
        val bass12 = AutomixKeyAnalyzer.fold36To12(bassAccum36, tuningShiftBins, power = 1.0)
        return AutomixKeyAnalyzer.estimateFromFeatures(
            harm12 = harm12,
            bass12 = bass12,
            harmFrames36 = storedHarmFrames,
            bassFrames36 = storedBassFrames,
            tuningShiftBins = tuningShiftBins,
            analyzedFrames = analyzedFrames,
            source = source,
        )
    }

    private class BiquadLowPass(
        cutoffHz: Double,
        sampleRateHz: Double,
        q: Double,
    ) {
        private val b0: Double
        private val b1: Double
        private val b2: Double
        private val a1: Double
        private val a2: Double
        private var z1 = 0.0
        private var z2 = 0.0

        init {
            val w0 = 2.0 * PI * cutoffHz / sampleRateHz
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = ((1.0 - cosW) * 0.5) / a0
            b1 = (1.0 - cosW) / a0
            b2 = b0
            a1 = (-2.0 * cosW) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun process(input: Double): Double {
            val out = b0 * input + z1
            z1 = b1 * input - a1 * out + z2
            z2 = b2 * input - a2 * out
            return out
        }
    }
}

object AutomixKeyAnalyzer {
    private const val CHROMA_BINS = 36
    private const val SEGMENT_FRAMES = 12
    private const val MIN_TRAILING_SEGMENT_FRAMES = 4

    private val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    // Krumhansl-Schmuckler (1990) major/minor profiles.
    private val KS_MAJOR =
        doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val KS_MINOR =
        doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    // EDMA (Faraldo et al., 2017) electronic/pop natural-minor-aware profiles.
    private val EDMA_MAJOR =
        doubleArrayOf(1.0, 0.29, 0.50, 0.23, 0.65, 0.49, 0.29, 0.78, 0.29, 0.55, 0.26, 0.45)
    private val EDMA_MINOR =
        doubleArrayOf(1.0, 0.25, 0.47, 0.68, 0.24, 0.52, 0.22, 0.68, 0.50, 0.28, 0.58, 0.29)

    // Sha'ath (2011) KeyFinder profiles tuned for contemporary pop/EDM.
    private val SHAATH_MAJOR =
        doubleArrayOf(6.6, 2.0, 3.5, 2.3, 4.6, 4.0, 2.5, 5.2, 2.4, 3.7, 2.3, 3.4)
    private val SHAATH_MINOR =
        doubleArrayOf(6.5, 2.7, 3.5, 5.4, 2.6, 3.5, 2.5, 5.2, 4.0, 2.7, 4.3, 3.2)

    // Camelot wheel numbers by pitch class index (0=C, 1=C#, ..., 11=B).
    private val MAJOR_CAMELOT = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)
    private val MINOR_CAMELOT = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)

    internal fun fold36To12(
        chroma36: DoubleArray,
        tuningShiftBins: Double,
        power: Double = 0.85,
    ): DoubleArray {
        val out = DoubleArray(12)
        for (i in 0 until CHROMA_BINS) {
            val semi = (i - tuningShiftBins) / 3.0
            val nearest = semi.roundToInt()
            val dist = abs(semi - nearest)
            if (dist <= 0.6) {
                val c = cos(PI * dist / 1.2)
                val w = c * c
                val pc = ((nearest % 12) + 12) % 12
                out[pc] += chroma36[i] * w
            }
        }
        if (power != 1.0) {
            for (pc in 0 until 12) {
                out[pc] = if (out[pc] > 0.0) out[pc].pow(power) else 0.0
            }
        }
        return out
    }

    internal fun estimateFromFeatures(
        harm12: DoubleArray,
        bass12: DoubleArray,
        harmFrames36: List<DoubleArray>,
        bassFrames36: List<DoubleArray>,
        tuningShiftBins: Double,
        analyzedFrames: Int,
        source: AutomixTempoSource = AutomixTempoSource.PRE_SCANNED,
    ): AutomixCachedKey? {
        if (harm12.size < 12) return null
        val hSum = harm12.sum()
        if (hSum <= 1e-9 || !hSum.isFinite()) return null
        val hNorm = DoubleArray(12) { harm12[it] / hSum }
        val bSum = bass12.sum()
        val hasBass = bSum > hSum * 0.04 && bSum.isFinite()
        val bNorm = if (hasBass) DoubleArray(12) { bass12[it] / bSum } else null

        val rawScores = DoubleArray(24)
        for (tonic in 0 until 12) {
            rawScores[tonic * 2] = ensembleCorrelation(hNorm, tonic, isMinor = false)
            rawScores[tonic * 2 + 1] = ensembleCorrelation(hNorm, tonic, isMinor = true)
        }

        // Frame-level triad matching rewards keys whose actual tonic triad is played cleanly.
        val triadShare = computeTriadVoteShare(harmFrames36, tuningShiftBins)
        val segmentVotes = computeSegmentVotes(harmFrames36, bassFrames36, tuningShiftBins)

        var bestIdx = 0
        var bestScore = Double.NEGATIVE_INFINITY
        var secondScore = Double.NEGATIVE_INFINITY
        for (idx in 0 until 24) {
            val tonic = idx / 2
            var score = rawScores[idx]
            if (bNorm != null) {
                score +=
                    ((bNorm[tonic] - 1.0 / 12.0) * 1.3 + (bNorm[(tonic + 7) % 12] - 1.0 / 12.0) * 0.2)
                        .coerceIn(-0.10, 0.20)
            }
            if (triadShare != null) {
                score += 0.10 * triadShare[idx]
            }
            if (segmentVotes != null) {
                score += 0.05 * segmentVotes[idx]
            }
            if (score > bestScore) {
                secondScore = bestScore
                bestScore = score
                bestIdx = idx
            } else if (score > secondScore) {
                secondScore = score
            }
        }

        val baseCorr = rawScores[bestIdx]
        if (!baseCorr.isFinite() || baseCorr <= 0.05) return null
        val margin = (bestScore - secondScore.coerceAtLeast(0.0)).coerceIn(0.0, 0.5)
        val bestPitch = bestIdx / 2
        val bestIsMinor = (bestIdx % 2) == 1
        val camelotNum = if (bestIsMinor) MINOR_CAMELOT[bestPitch] else MAJOR_CAMELOT[bestPitch]

        val agreement =
            if (segmentVotes != null) {
                val relIdx = relativeKeyIndex(bestPitch, bestIsMinor)
                (segmentVotes[bestIdx] + 0.45 * segmentVotes[relIdx]).coerceIn(0.0, 1.0)
            } else {
                0.5
            }

        val confidence =
            (0.45 * baseCorr.coerceIn(0.0, 1.0) +
                0.35 * (margin / 0.18).coerceIn(0.0, 1.0) +
                0.20 * agreement)
                .coerceIn(0.0, 1.0)

        val keyName = "${NOTE_NAMES[bestPitch]} ${if (bestIsMinor) "min" else "maj"}"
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

    fun estimateFromChroma(
        chroma: DoubleArray,
        analyzedFrames: Int,
        source: AutomixTempoSource = AutomixTempoSource.PRE_SCANNED,
    ): AutomixCachedKey? =
        estimateFromFeatures(
            harm12 = chroma,
            bass12 = DoubleArray(12),
            harmFrames36 = emptyList(),
            bassFrames36 = emptyList(),
            tuningShiftBins = 0.0,
            analyzedFrames = analyzedFrames,
            source = source,
        )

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
            wheelDist == 1 && outgoing.isMinor != incoming.isMinor -> AutomixKeyCompatibility.ENERGY_SHIFT
            wheelDist == 2 && outgoing.isMinor == incoming.isMinor -> AutomixKeyCompatibility.ENERGY_SHIFT
            else -> AutomixKeyCompatibility.CLASH
        }
    }

    private fun ensembleCorrelation(
        chromaNorm: DoubleArray,
        tonic: Int,
        isMinor: Boolean,
    ): Double =
        if (isMinor) {
            0.20 * pearsonRotated(chromaNorm, KS_MINOR, tonic) +
                0.45 * pearsonRotated(chromaNorm, EDMA_MINOR, tonic) +
                0.35 * pearsonRotated(chromaNorm, SHAATH_MINOR, tonic)
        } else {
            0.20 * pearsonRotated(chromaNorm, KS_MAJOR, tonic) +
                0.45 * pearsonRotated(chromaNorm, EDMA_MAJOR, tonic) +
                0.35 * pearsonRotated(chromaNorm, SHAATH_MAJOR, tonic)
        }

    private fun computeTriadVoteShare(
        harmFrames36: List<DoubleArray>,
        tuningShiftBins: Double,
    ): DoubleArray? {
        if (harmFrames36.isEmpty()) return null
        val counts = DoubleArray(24)
        var total = 0.0
        for (frame36 in harmFrames36) {
            val c12 = fold36To12(frame36, tuningShiftBins, power = 1.0)
            val sum = c12.sum()
            if (sum <= 1e-9) continue
            val cn = DoubleArray(12) { c12[it] / sum }
            var bestIdx = 0
            var bestVal = -1.0
            for (t in 0 until 12) {
                val majVal = cn[t] + 0.6 * cn[(t + 4) % 12] + 0.5 * cn[(t + 7) % 12]
                if (majVal > bestVal) {
                    bestVal = majVal
                    bestIdx = t * 2
                }
                val minVal = cn[t] + 0.6 * cn[(t + 3) % 12] + 0.5 * cn[(t + 7) % 12]
                if (minVal > bestVal) {
                    bestVal = minVal
                    bestIdx = t * 2 + 1
                }
            }
            counts[bestIdx] += 1.0
            total += 1.0
        }
        if (total <= 0.0) return null
        for (i in 0 until 24) counts[i] /= total
        return counts
    }

    private fun computeSegmentVotes(
        harmFrames36: List<DoubleArray>,
        bassFrames36: List<DoubleArray>,
        tuningShiftBins: Double,
    ): DoubleArray? {
        if (harmFrames36.size < SEGMENT_FRAMES) return null
        val votes = DoubleArray(24)
        var totalVotes = 0.0
        val segH = DoubleArray(CHROMA_BINS)
        val segB = DoubleArray(CHROMA_BINS)
        var start = 0
        while (start < harmFrames36.size) {
            val end = min(start + SEGMENT_FRAMES, harmFrames36.size)
            if (end - start < MIN_TRAILING_SEGMENT_FRAMES) break
            segH.fill(0.0)
            segB.fill(0.0)
            for (f in start until end) {
                val hf = harmFrames36[f]
                for (i in 0 until CHROMA_BINS) segH[i] += hf[i]
                val bf = bassFrames36.getOrNull(f)
                if (bf != null && bf.size == CHROMA_BINS) {
                    for (i in 0 until CHROMA_BINS) segB[i] += bf[i]
                }
            }
            val sh12 = fold36To12(segH, tuningShiftBins, power = 0.85)
            val shSum = sh12.sum()
            if (shSum > 1e-9) {
                val shNorm = DoubleArray(12) { sh12[it] / shSum }
                val sb12 = fold36To12(segB, tuningShiftBins, power = 1.0)
                val sbSum = sb12.sum()
                val sbNorm = if (sbSum > shSum * 0.04) DoubleArray(12) { sb12[it] / sbSum } else null
                var bestIdx = 0
                var bestSc = Double.NEGATIVE_INFINITY
                for (t in 0 until 12) {
                    for (m in 0..1) {
                        val idx = t * 2 + m
                        var sc = ensembleCorrelation(shNorm, t, isMinor = m == 1)
                        if (sbNorm != null) {
                            sc +=
                                ((sbNorm[t] - 1.0 / 12.0) * 1.1 + (sbNorm[(t + 7) % 12] - 1.0 / 12.0) * 0.2)
                                    .coerceIn(-0.08, 0.14)
                        }
                        if (sc > bestSc) {
                            bestSc = sc
                            bestIdx = idx
                        }
                    }
                }
                votes[bestIdx] += 1.0
                totalVotes += 1.0
            }
            start = end
        }
        if (totalVotes <= 0.0) return null
        for (i in 0 until 24) votes[i] /= totalVotes
        return votes
    }

    private fun relativeKeyIndex(
        pitch: Int,
        isMinor: Boolean,
    ): Int =
        if (isMinor) {
            // Minor -> relative major is +3 semitones.
            ((pitch + 3) % 12) * 2
        } else {
            // Major -> relative minor is -3 (+9) semitones.
            ((pitch + 9) % 12) * 2 + 1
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
