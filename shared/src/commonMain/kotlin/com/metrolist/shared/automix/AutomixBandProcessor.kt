/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Real-time zero-allocation PCM16 2nd-order Butterworth biquad 3-band crossover and acoustic
 * envelope collector. Isolates kick/bass (< 150 Hz), vocal/mid (320 Hz - 3.6 kHz), and
 * hi-hat/snare (> 3.6 kHz) cleanly at 12 dB/oct with configurable envelope hop (10 ms default
 * for crisp transient timing and sub-BPM autocorrelation resolution).
 */
class AutomixBandProcessor(
    sampleRate: Int,
    channels: Int,
    frameDurationSeconds: Double = 0.01,
) {
    companion object {
        const val LOW_CROSSOVER_HZ = 150.0
        const val MID_LOW_HZ = 320.0
        const val HIGH_CROSSOVER_HZ = 3_600.0
        private const val ECHO_TAP1_GAIN = 0.26f
        private const val ECHO_TAP2_GAIN = 0.16f
        private const val ECHO_TAP3_GAIN = 0.09f
        private const val BUTTERWORTH_Q = 0.70710678
    }

    private val ch = channels.coerceIn(1, 2)
    private val sr = sampleRate.coerceAtLeast(8_000).toDouble()

    // 2nd-order Butterworth biquads (12 dB/oct) for clean kick/vocal/hat separation.
    private val lpLow = BiquadFilter(biquadLowPass(LOW_CROSSOVER_HZ), ch)
    private val hpMid = BiquadFilter(biquadHighPass(MID_LOW_HZ), ch)
    private val lpHigh = BiquadFilter(biquadLowPass(HIGH_CROSSOVER_HZ), ch)

    // Smooth gain tracking to avoid clicks across AudioProcessor blocks.
    private var currentLowGain = 1f
    private var currentMidGain = 1f
    private var currentHighGain = 1f
    private var currentLoudnessGain = 1f
    private var currentEchoSend = 0f

    // Beat-synced vocal echo ring buffer (~2.2s max mono delay).
    private val maxEchoSamples = (sr * 2.2).toInt().coerceAtLeast(1)
    private val echoBuffer = FloatArray(maxEchoSamples)
    private var echoWriteIdx = 0

    // Envelope collection (10 ms default = 100 Hz for accurate BPM and beat phase tracking).
    val hopFrames: Int = (sr * frameDurationSeconds.coerceIn(0.005, 0.05)).toInt().coerceAtLeast(1)
    val frameSeconds: Double = hopFrames.toDouble() / sr
    private var envFrameCount = 0
    private var sumFullSq = 0.0
    private var sumLowSq = 0.0
    private var sumVocalSq = 0.0
    private var sumHighSq = 0.0
    private var prevFullRms = 0.0

    fun reset() {
        lpLow.reset()
        hpMid.reset()
        lpHigh.reset()
        echoBuffer.fill(0f)
        echoWriteIdx = 0
        currentLowGain = 1f
        currentMidGain = 1f
        currentHighGain = 1f
        currentLoudnessGain = 1f
        currentEchoSend = 0f
        resetEnvelopeAccumulator()
    }

    private fun resetEnvelopeAccumulator() {
        envFrameCount = 0
        sumFullSq = 0.0
        sumLowSq = 0.0
        sumVocalSq = 0.0
        sumHighSq = 0.0
        prevFullRms = 0.0
    }

    /**
     * Collect compact acoustic envelope frames without modifying audio samples.
     */
    fun analyzePcm16(
        samples: ShortArray,
        sampleCount: Int,
        collector: AutomixEnvelopeCollector,
    ) {
        val frames = sampleCount / ch
        var idx = 0
        for (f in 0 until frames) {
            var mono = 0f
            for (c in 0 until ch) {
                val s = samples[idx++] / 32768f
                mono += s
                val low = lpLow.process(s, c)
                val highLp = lpHigh.process(s, c)
                val high = s - highLp
                val vocal = hpMid.process(highLp, c)
                sumLowSq += (low * low).toDouble()
                sumVocalSq += (vocal * vocal).toDouble()
                sumHighSq += (high * high).toDouble()
            }
            val monoAvg = mono / ch
            sumFullSq += (monoAvg * monoAvg).toDouble()
            envFrameCount++
            if (envFrameCount >= hopFrames) {
                flushEnvelopeFrame(collector)
            }
        }
    }

    /**
     * Apply real-time 3-band frequency staging, outgoing darkness low-pass, incoming bass reveal,
     * loudness correction, and optional beat-synced vocal echo directly in-place on PCM16 samples.
     */
    fun processPcm16(
        samples: ShortArray,
        sampleCount: Int,
        targetLowGain: Float,
        targetMidGain: Float,
        targetHighGain: Float,
        targetLoudnessGain: Float,
        targetEchoSend: Float,
        beatDelaySamples: Int,
        collector: AutomixEnvelopeCollector?,
    ) {
        val frames = sampleCount / ch
        if (frames <= 0) return
        val rampDenom = max(frames, 1).toFloat()
        val lowStep = (targetLowGain - currentLowGain) / rampDenom
        val midStep = (targetMidGain - currentMidGain) / rampDenom
        val highStep = (targetHighGain - currentHighGain) / rampDenom
        val loudStep = (targetLoudnessGain - currentLoudnessGain) / rampDenom
        val echoStep = (targetEchoSend - currentEchoSend) / rampDenom

        val d1 = beatDelaySamples.coerceIn(1, maxEchoSamples / 3 - 1)
        val d2 = (d1 * 2).coerceAtMost(maxEchoSamples - 1)
        val d3 = (d1 * 3).coerceAtMost(maxEchoSamples - 1)

        var idx = 0
        for (f in 0 until frames) {
            currentLowGain += lowStep
            currentMidGain += midStep
            currentHighGain += highStep
            currentLoudnessGain += loudStep
            currentEchoSend += echoStep

            var mono = 0f
            var vocalMono = 0f
            for (c in 0 until ch) {
                val base = idx + c
                val s = samples[base] / 32768f
                mono += s

                val low = lpLow.process(s, c)
                val highLp = lpHigh.process(s, c)
                val high = s - highLp
                val mid = highLp - low
                val vocal = hpMid.process(highLp, c)
                vocalMono += vocal

                if (collector != null) {
                    sumLowSq += (low * low).toDouble()
                    sumVocalSq += (vocal * vocal).toDouble()
                    sumHighSq += (high * high).toDouble()
                }

                var out = (low * currentLowGain + mid * currentMidGain + high * currentHighGain)
                if (currentEchoSend > 0.001f) {
                    val i1 = (echoWriteIdx - d1 + maxEchoSamples) % maxEchoSamples
                    val i2 = (echoWriteIdx - d2 + maxEchoSamples) % maxEchoSamples
                    val i3 = (echoWriteIdx - d3 + maxEchoSamples) % maxEchoSamples
                    val wet =
                        echoBuffer[i1] * ECHO_TAP1_GAIN +
                            echoBuffer[i2] * ECHO_TAP2_GAIN +
                            echoBuffer[i3] * ECHO_TAP3_GAIN
                    out += wet * currentEchoSend * 0.6f
                }
                out *= currentLoudnessGain
                val clamped = out.coerceIn(-1f, 1f)
                samples[base] = (clamped * 32767f).toInt().toShort()
            }
            idx += ch

            val echoIn = (vocalMono / ch) * currentEchoSend
            echoBuffer[echoWriteIdx] = echoIn
            echoWriteIdx = (echoWriteIdx + 1) % maxEchoSamples

            if (collector != null) {
                val monoAvg = mono / ch
                sumFullSq += (monoAvg * monoAvg).toDouble()
                envFrameCount++
                if (envFrameCount >= hopFrames) {
                    flushEnvelopeFrame(collector)
                }
            }
        }

        currentLowGain = targetLowGain
        currentMidGain = targetMidGain
        currentHighGain = targetHighGain
        currentLoudnessGain = targetLoudnessGain
        currentEchoSend = targetEchoSend
    }

    private fun flushEnvelopeFrame(collector: AutomixEnvelopeCollector) {
        val denom = max(1, envFrameCount).toDouble()
        val fullRms = sqrt(sumFullSq / denom)
        val lowRms = sqrt(sumLowSq / (denom * ch))
        val vocalRms = sqrt(sumVocalSq / (denom * ch))
        val highRms = sqrt(sumHighSq / (denom * ch))
        val onset = max(0.0, fullRms - prevFullRms).toFloat()
        prevFullRms = fullRms
        collector.append(
            onset = onset,
            fullDb = linearToDb(fullRms),
            lowDb = linearToDb(lowRms),
            vocalDb = linearToDb(vocalRms),
            highDb = linearToDb(highRms),
        )
        envFrameCount = 0
        sumFullSq = 0.0
        sumLowSq = 0.0
        sumVocalSq = 0.0
        sumHighSq = 0.0
    }

    private data class BiquadCoeffs(
        val b0: Float,
        val b1: Float,
        val b2: Float,
        val a1: Float,
        val a2: Float,
    )

    private class BiquadFilter(
        private val c: BiquadCoeffs,
        channels: Int,
    ) {
        private val z1 = FloatArray(channels)
        private val z2 = FloatArray(channels)

        fun process(
            x: Float,
            ch: Int,
        ): Float {
            // Transposed Direct Form II for numerical stability with Float precision.
            val y = c.b0 * x + z1[ch]
            z1[ch] = c.b1 * x - c.a1 * y + z2[ch]
            z2[ch] = c.b2 * x - c.a2 * y
            return y
        }

        fun reset() {
            z1.fill(0f)
            z2.fill(0f)
        }
    }

    private fun biquadLowPass(cutoffHz: Double): BiquadCoeffs {
        val w0 = 2.0 * PI * (cutoffHz / sr).coerceIn(0.001, 0.45)
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * BUTTERWORTH_Q)
        val a0 = 1.0 + alpha
        return BiquadCoeffs(
            b0 = (((1.0 - cosW0) * 0.5) / a0).toFloat(),
            b1 = ((1.0 - cosW0) / a0).toFloat(),
            b2 = (((1.0 - cosW0) * 0.5) / a0).toFloat(),
            a1 = ((-2.0 * cosW0) / a0).toFloat(),
            a2 = ((1.0 - alpha) / a0).toFloat(),
        )
    }

    private fun biquadHighPass(cutoffHz: Double): BiquadCoeffs {
        val w0 = 2.0 * PI * (cutoffHz / sr).coerceIn(0.001, 0.45)
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * BUTTERWORTH_Q)
        val a0 = 1.0 + alpha
        return BiquadCoeffs(
            b0 = (((1.0 + cosW0) * 0.5) / a0).toFloat(),
            b1 = (-(1.0 + cosW0) / a0).toFloat(),
            b2 = (((1.0 + cosW0) * 0.5) / a0).toFloat(),
            a1 = ((-2.0 * cosW0) / a0).toFloat(),
            a2 = ((1.0 - alpha) / a0).toFloat(),
        )
    }

    private fun linearToDb(rms: Double): Float = (20.0 * log10(max(rms, 1e-6))).toFloat().coerceIn(-96f, 6f)
}

/**
 * Bounded per-track envelope buffer (stores up to 90 seconds of 10 ms frames = ~180 KB).
 */
class AutomixEnvelopeCollector(
    val songId: String,
    val sampleRate: Int,
    val hopLength: Int,
    val source: AutomixTempoSource = AutomixTempoSource.LIVE_CAPTURE,
    private val maxFrames: Int = 9_000,
) {
    private val onset = FloatArray(maxFrames)
    private val fullDb = FloatArray(maxFrames)
    private val lowDb = FloatArray(maxFrames)
    private val vocalDb = FloatArray(maxFrames)
    private val highDb = FloatArray(maxFrames)
    private var size = 0

    val capturedFrames: Int
        @Synchronized get() = size

    val isFull: Boolean
        @Synchronized get() = size >= maxFrames

    @Synchronized
    fun append(
        onset: Float,
        fullDb: Float,
        lowDb: Float,
        vocalDb: Float,
        highDb: Float,
    ) {
        if (size >= maxFrames) return
        this.onset[size] = onset
        this.fullDb[size] = fullDb
        this.lowDb[size] = lowDb
        this.vocalDb[size] = vocalDb
        this.highDb[size] = highDb
        size++
    }

    @Synchronized
    fun snapshot(durationSeconds: Double): AutomixTrackProfile =
        AutomixTrackProfile(
            songId = songId,
            durationSeconds = durationSeconds,
            sampleRate = sampleRate,
            hopLength = hopLength,
            onsetStrength = onset.copyOf(size),
            fullRmsDb = fullDb.copyOf(size),
            lowBandDb = lowDb.copyOf(size),
            vocalBandDb = vocalDb.copyOf(size),
            highBandDb = highDb.copyOf(size),
            capturedFrames = size,
            source = source,
        )
}

/** Helper to compute smooth envelope interpolation for UI canvas charts. */
internal fun automixPreviewGainAt(
    bar: Float,
    report: AutomixAnalysisReport,
): AutomixBandGains =
    AutomixEngine.computeBandGains(
        bar = bar,
        totalBars = report.transitionBars,
        report = report,
        vocalAware = true,
        frequencyStaging = true,
        outgoingFillEnabled = true,
        loudnessControlEnabled = true,
    )
