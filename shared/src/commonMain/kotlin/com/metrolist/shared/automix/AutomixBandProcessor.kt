/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.automix

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Lightweight zero-allocation real-time PCM16 3-band filter bank and acoustic envelope collector.
 * Splits audio into low (< 170 Hz kick/bass), vocal/mid (320 Hz - 3.6 kHz), and high (> 3.6 kHz),
 * matching the crossover frequencies in VertexSelection/automix-engine's frequency staging.
 */
class AutomixBandProcessor(
    private val sampleRate: Int,
    private val channels: Int,
) {
    companion object {
        const val LOW_CROSSOVER_HZ = 170.0
        const val MID_LOW_HZ = 320.0
        const val HIGH_CROSSOVER_HZ = 3_600.0
        private const val ECHO_TAP1_GAIN = 0.26f
        private const val ECHO_TAP2_GAIN = 0.16f
        private const val ECHO_TAP3_GAIN = 0.09f
    }

    private val ch = channels.coerceIn(1, 2)
    private val sr = sampleRate.coerceAtLeast(8_000).toDouble()

    // 1-pole crossover state per channel (low-pass at 170 Hz and 3.6 kHz, high-pass at 320 Hz).
    private val lpLowAlpha = onePoleAlpha(LOW_CROSSOVER_HZ)
    private val lpHighAlpha = onePoleAlpha(HIGH_CROSSOVER_HZ)
    private val hpMidAlpha = onePoleHpAlpha(MID_LOW_HZ)

    private val lowState = FloatArray(ch)
    private val highLpState = FloatArray(ch)
    private val midPrevIn = FloatArray(ch)
    private val midPrevOut = FloatArray(ch)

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

    // Envelope collection (25 ms frames for sharper tempo lag and beat-phase resolution).
    val hopFrames: Int = (sr * 0.025).toInt().coerceAtLeast(1)
    val frameSeconds: Double = hopFrames.toDouble() / sr
    private var envFrameCount = 0
    private var sumFullSq = 0.0
    private var sumLowSq = 0.0
    private var sumVocalSq = 0.0
    private var sumHighSq = 0.0
    private var prevFullRms = 0.0

    fun reset() {
        lowState.fill(0f)
        highLpState.fill(0f)
        midPrevIn.fill(0f)
        midPrevOut.fill(0f)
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
                lowState[c] += lpLowAlpha * (s - lowState[c])
                highLpState[c] += lpHighAlpha * (s - highLpState[c])
                val hpMid = hpMidAlpha * (midPrevOut[c] + s - midPrevIn[c])
                midPrevIn[c] = s
                midPrevOut[c] = hpMid
                val low = lowState[c]
                val high = s - highLpState[c]
                val vocal = hpMid - high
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

                lowState[c] += lpLowAlpha * (s - lowState[c])
                highLpState[c] += lpHighAlpha * (s - highLpState[c])
                val hpMid = hpMidAlpha * (midPrevOut[c] + s - midPrevIn[c])
                midPrevIn[c] = s
                midPrevOut[c] = hpMid

                val low = lowState[c]
                val high = s - highLpState[c]
                val mid = s - low - high
                val vocal = hpMid - high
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
                // Soft saturation clamp avoids harsh digital clipping when bands boost or echo sums.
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

    private fun onePoleAlpha(cutoffHz: Double): Float {
        val rc = 1.0 / (2.0 * PI * cutoffHz)
        val dt = 1.0 / sr
        return (dt / (rc + dt)).toFloat()
    }

    private fun onePoleHpAlpha(cutoffHz: Double): Float {
        val rc = 1.0 / (2.0 * PI * cutoffHz)
        val dt = 1.0 / sr
        return (rc / (rc + dt)).toFloat()
    }

    private fun linearToDb(rms: Double): Float = (20.0 * log10(max(rms, 1e-6))).toFloat().coerceIn(-96f, 6f)
}

/**
 * Bounded per-track envelope buffer (stores up to 180 seconds of 50ms acoustic frames = ~70 KB).
 */
class AutomixEnvelopeCollector(
    val songId: String,
    val sampleRate: Int,
    val hopLength: Int,
    private val maxFrames: Int = 7_200,
) {
    private val onset = FloatArray(maxFrames)
    private val fullDb = FloatArray(maxFrames)
    private val lowDb = FloatArray(maxFrames)
    private val vocalDb = FloatArray(maxFrames)
    private val highDb = FloatArray(maxFrames)
    private var size = 0

    val capturedFrames: Int
        @Synchronized get() = size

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
        )
}

/** Helper to compute smooth trig-free envelope interpolation for UI canvas charts. */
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
