/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.automix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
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
    private var currentEchoFeedback = 0f
    private var currentReverbSend = 0f
    private var currentLowPassMix = 0f
    private var currentHighPassMix = 0f
    private var currentPitchGlideRate = 1f
    private var currentDubFeedbackTone = 0f
    private var currentLoopAmount = 0f
    private var currentRewindAmount = 0f

    // Beat-synced vocal/full echo ring buffer (~2.2s max mono delay).
    private val maxEchoSamples = (sr * 2.2).toInt().coerceAtLeast(1)
    private val echoBuffer = FloatArray(maxEchoSamples)
    private var echoWriteIdx = 0
    private var echoFbLpState = 0f

    // Distance / air-absorption 1-pole low-pass and rising tension high-pass state per channel.
    private val distanceLpState = FloatArray(ch)
    private val tensionHpLpState = FloatArray(ch)

    // Lazily allocated Schroeder reverb (~30 KB) and shared loop/rewind/pitch-glide buffer (~480 KB).
    private var reverb: SchroederReverb? = null
    private val maxLoopSamples = (sr * 2.5).toInt().coerceAtLeast(1024)
    private var loopBuffer: FloatArray? = null
    private var loopWriteIdx = 0
    private var loopFilled = 0
    private var loopLocked = false
    private var loopAnchor = 0
    private var loopReadPos = 0
    private var rewindLocked = false
    private var rewindAnchor = 0
    private var rewindCursor = 0.0
    private var rewindSpeed = 1.15
    private var pitchGlideLag = 0.0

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
        echoFbLpState = 0f
        distanceLpState.fill(0f)
        tensionHpLpState.fill(0f)
        reverb?.reset()
        loopBuffer?.fill(0f)
        loopWriteIdx = 0
        loopFilled = 0
        loopLocked = false
        loopAnchor = 0
        loopReadPos = 0
        rewindLocked = false
        rewindAnchor = 0
        rewindCursor = 0.0
        rewindSpeed = 1.15
        pitchGlideLag = 0.0
        currentLowGain = 1f
        currentMidGain = 1f
        currentHighGain = 1f
        currentLoudnessGain = 1f
        currentEchoSend = 0f
        currentEchoFeedback = 0f
        currentReverbSend = 0f
        currentLowPassMix = 0f
        currentHighPassMix = 0f
        currentPitchGlideRate = 1f
        currentDubFeedbackTone = 0f
        currentLoopAmount = 0f
        currentRewindAmount = 0f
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
     * Apply real-time 3-band frequency staging, outgoing darkness/distance low-pass,
     * regenerative beat-synced echo, Schroeder reverb wash, beat-locked loop/roll,
     * vinyl rewind backspin, and loudness correction in-place on PCM16 samples.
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
        targetEchoFeedback: Float = 0f,
        targetReverbSend: Float = 0f,
        targetLowPassMix: Float = 0f,
        targetLoopAmount: Float = 0f,
        loopBeatFraction: Float = 1f,
        targetRewindAmount: Float = 0f,
        recordLoopBuffer: Boolean = false,
        targetHighPassMix: Float = 0f,
        targetPitchGlideRate: Float = 1f,
        rewindMaxSpeed: Float = 2.6f,
        targetDubFeedbackTone: Float = 0f,
    ) {
        val frames = sampleCount / ch
        if (frames <= 0) return
        val rampDenom = max(frames, 1).toFloat()
        val lowStep = (targetLowGain - currentLowGain) / rampDenom
        val midStep = (targetMidGain - currentMidGain) / rampDenom
        val highStep = (targetHighGain - currentHighGain) / rampDenom
        val loudStep = (targetLoudnessGain - currentLoudnessGain) / rampDenom
        val echoStep = (targetEchoSend - currentEchoSend) / rampDenom
        val fbStep = (targetEchoFeedback.coerceIn(0f, 0.74f) - currentEchoFeedback) / rampDenom
        val revStep = (targetReverbSend.coerceIn(0f, 1f) - currentReverbSend) / rampDenom
        val lpStep = (targetLowPassMix.coerceIn(0f, 1f) - currentLowPassMix) / rampDenom
        val hpStep = (targetHighPassMix.coerceIn(0f, 1f) - currentHighPassMix) / rampDenom
        val glideTarget = targetPitchGlideRate.coerceIn(0.72f, 1.0f)
        val glideStep = (glideTarget - currentPitchGlideRate) / rampDenom
        val dubToneStep = (targetDubFeedbackTone.coerceIn(0f, 1f) - currentDubFeedbackTone) / rampDenom
        val loopStep = (targetLoopAmount.coerceIn(0f, 1f) - currentLoopAmount) / rampDenom
        val rewindStep = (targetRewindAmount.coerceIn(0f, 1f) - currentRewindAmount) / rampDenom
        val safeRewindMax = rewindMaxSpeed.coerceIn(1.5f, 4.0f).toDouble()
        val rewindAccel = if (safeRewindMax > 3.0f) 0.000085 else 0.000045

        val maxD1 = max(1, maxEchoSamples / 3 - 1)
        val d1 = beatDelaySamples.coerceIn(1, maxD1)
        val d2 = (d1 * 2).coerceAtMost(maxEchoSamples - 1)
        val d3 = (d1 * 3).coerceAtMost(maxEchoSamples - 1)

        val needReverb = targetReverbSend > 0.001f || currentReverbSend > 0.001f
        val activeReverb =
            if (needReverb) {
                reverb ?: SchroederReverb(sr).also { reverb = it }
            } else {
                null
            }

        val needPitchGlide = glideTarget < 0.995f || currentPitchGlideRate < 0.995f
        val needLoopBuf = recordLoopBuffer || targetLoopAmount > 0.001f || targetRewindAmount > 0.001f || needPitchGlide
        val activeLoopBuf =
            if (needLoopBuf) {
                loopBuffer ?: FloatArray(maxLoopSamples).also { loopBuffer = it }
            } else {
                loopBuffer
            }
        val minLoopLen = max(128, (sr * 0.05).toInt())
        val maxLoopLen = max(minLoopLen, maxLoopSamples - 1)
        val loopLen =
            (beatDelaySamples * loopBeatFraction.coerceIn(0.0625f, 4f))
                .roundToInt()
                .coerceIn(minLoopLen, maxLoopLen)
        val loopFadeLen = min(loopLen / 6, (sr * 0.006).toInt()).coerceAtLeast(16)

        if (targetLoopAmount <= 0.001f && currentLoopAmount <= 0.001f) {
            loopLocked = false
            loopReadPos = 0
        }
        if (targetRewindAmount <= 0.001f && currentRewindAmount <= 0.001f) {
            rewindLocked = false
            rewindCursor = 0.0
            rewindSpeed = if (safeRewindMax > 3.0) 1.45 else 1.15
        }
        if (!needPitchGlide) {
            pitchGlideLag = 0.0
        }

        var idx = 0
        for (f in 0 until frames) {
            currentLowGain += lowStep
            currentMidGain += midStep
            currentHighGain += highStep
            currentLoudnessGain += loudStep
            currentEchoSend += echoStep
            currentEchoFeedback += fbStep
            currentReverbSend += revStep
            currentLowPassMix += lpStep
            currentHighPassMix += hpStep
            currentPitchGlideRate += glideStep
            currentDubFeedbackTone += dubToneStep
            currentLoopAmount += loopStep
            currentRewindAmount += rewindStep

            // Update dynamic distance low-pass coefficient (8 kHz -> 600 Hz).
            val lpCoeff =
                if (currentLowPassMix > 0.001f) {
                    val cutoffHz = 8_000.0 * exp(-currentLowPassMix * 2.59)
                    (1.0 - exp(-2.0 * PI * cutoffHz / sr)).toFloat().coerceIn(0.01f, 0.99f)
                } else {
                    1f
                }

            // Update dynamic rising tension high-pass coefficient (80 Hz -> 2.4 kHz).
            val hpCoeff =
                if (currentHighPassMix > 0.001f) {
                    val cutoffHz = 80.0 * exp(currentHighPassMix * 3.40)
                    (1.0 - exp(-2.0 * PI * cutoffHz / sr)).toFloat().coerceIn(0.005f, 0.95f)
                } else {
                    0f
                }

            var loopSample = 0f
            val loopReady = activeLoopBuf != null && loopFilled >= minLoopLen
            if (currentLoopAmount > 0.001f && loopReady) {
                if (!loopLocked) {
                    loopLocked = true
                    loopAnchor = loopWriteIdx
                    loopReadPos = 0
                }
                val usableLen = min(loopLen, loopFilled)
                val pos = loopReadPos % usableLen
                val startIdx = (loopAnchor - usableLen + maxLoopSamples) % maxLoopSamples
                val raw = activeLoopBuf[(startIdx + pos) % maxLoopSamples]
                val env =
                    when {
                        pos < loopFadeLen -> pos.toFloat() / loopFadeLen
                        pos > usableLen - loopFadeLen -> (usableLen - pos).toFloat() / loopFadeLen
                        else -> 1f
                    }.coerceIn(0f, 1f)
                loopSample = raw * env
                loopReadPos = (pos + 1) % usableLen
            }

            var rewindSample = 0f
            if (currentRewindAmount > 0.001f && loopReady) {
                if (!rewindLocked) {
                    rewindLocked = true
                    rewindAnchor = loopWriteIdx
                    rewindCursor = 0.0
                    rewindSpeed = if (safeRewindMax > 3.0) 1.45 else 1.15
                }
                val maxRead = (loopFilled - 2).coerceAtLeast(1).toDouble()
                val readOffset = rewindCursor.coerceIn(0.0, maxRead)
                val baseIdx = floor(readOffset).toInt()
                val frac = (readOffset - baseIdx).toFloat()
                val iA = (rewindAnchor - 1 - baseIdx + maxLoopSamples * 2) % maxLoopSamples
                val iB = (rewindAnchor - 2 - baseIdx + maxLoopSamples * 2) % maxLoopSamples
                val raw = activeLoopBuf[iA] + (activeLoopBuf[iB] - activeLoopBuf[iA]) * frac
                val tailFade = ((maxRead - readOffset) / max(1.0, sr * 0.12)).toFloat().coerceIn(0f, 1f)
                rewindSample = raw * tailFade
                rewindCursor += rewindSpeed
                rewindSpeed = (rewindSpeed + rewindAccel).coerceAtMost(safeRewindMax)
            }

            // Tape-style pitch/speed drop reading smoothly behind the live write head.
            var glideSample = 0f
            val glideBlend = ((1f - currentPitchGlideRate) / 0.06f).coerceIn(0f, 1f)
            if (glideBlend > 0.001f && loopReady && !loopLocked && !rewindLocked) {
                pitchGlideLag = (pitchGlideLag + (1.0 - currentPitchGlideRate)).coerceIn(0.0, (loopFilled - 3).coerceAtLeast(1).toDouble())
                val baseIdx = floor(pitchGlideLag).toInt()
                val frac = (pitchGlideLag - baseIdx).toFloat()
                val iA = (loopWriteIdx - 1 - baseIdx + maxLoopSamples * 2) % maxLoopSamples
                val iB = (loopWriteIdx - 2 - baseIdx + maxLoopSamples * 2) % maxLoopSamples
                val raw = activeLoopBuf[iA] + (activeLoopBuf[iB] - activeLoopBuf[iA]) * frac
                val edgeFade = (((loopFilled - 3) - pitchGlideLag) / max(1.0, sr * 0.15)).toFloat().coerceIn(0f, 1f)
                glideSample = raw * edgeFade
            }

            var mono = 0f
            var vocalMono = 0f
            var fullEchoMono = 0f
            var echoWetMono = 0f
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
                fullEchoMono += (0.2f * low + mid + 0.8f * high)

                if (collector != null) {
                    sumLowSq += (low * low).toDouble()
                    sumVocalSq += (vocal * vocal).toDouble()
                    sumHighSq += (high * high).toDouble()
                }

                var out = (low * currentLowGain + mid * currentMidGain + high * currentHighGain)
                if (glideBlend > 0.001f && loopReady && !loopLocked && !rewindLocked) {
                    out = out * (1f - glideBlend) + glideSample * glideBlend
                }
                if (currentLoopAmount > 0.001f && loopReady) {
                    out = out * (1f - currentLoopAmount) + loopSample * currentLoopAmount
                }
                if (currentRewindAmount > 0.001f && loopReady) {
                    out = out * (1f - currentRewindAmount) + rewindSample * currentRewindAmount
                }
                if (currentHighPassMix > 0.001f) {
                    tensionHpLpState[c] += hpCoeff * (out - tensionHpLpState[c])
                    val hpOut = out - tensionHpLpState[c]
                    out = out * (1f - currentHighPassMix) + hpOut * currentHighPassMix
                } else {
                    tensionHpLpState[c] = out
                }
                if (currentLowPassMix > 0.001f) {
                    distanceLpState[c] += lpCoeff * (out - distanceLpState[c])
                    out = out * (1f - currentLowPassMix) + distanceLpState[c] * currentLowPassMix
                } else {
                    distanceLpState[c] = out
                }
                if (currentEchoSend > 0.001f || currentEchoFeedback > 0.001f) {
                    val i1 = (echoWriteIdx - d1 + maxEchoSamples) % maxEchoSamples
                    val i2 = (echoWriteIdx - d2 + maxEchoSamples) % maxEchoSamples
                    val i3 = (echoWriteIdx - d3 + maxEchoSamples) % maxEchoSamples
                    val wet =
                        echoBuffer[i1] * ECHO_TAP1_GAIN +
                            echoBuffer[i2] * ECHO_TAP2_GAIN +
                            echoBuffer[i3] * ECHO_TAP3_GAIN
                    echoWetMono += wet
                    val wetScale = if (currentEchoFeedback > 0.05f) 0.78f else 0.6f
                    val sendAmount = max(currentEchoSend, if (currentEchoFeedback > 0.05f) 0.85f else 0f)
                    out += wet * sendAmount * wetScale
                }
                out *= currentLoudnessGain
                samples[base] = (out.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            }

            val monoDry = mono / ch
            if (activeLoopBuf != null && (recordLoopBuffer || needPitchGlide) && !loopLocked && !rewindLocked) {
                activeLoopBuf[loopWriteIdx] = monoDry
                loopWriteIdx = (loopWriteIdx + 1) % maxLoopSamples
                if (loopFilled < maxLoopSamples) loopFilled++
            }

            if (activeReverb != null && currentReverbSend > 0.001f) {
                val revSource =
                    when {
                        currentRewindAmount > 0.05f && loopReady -> rewindSample
                        currentLoopAmount > 0.05f && loopReady -> loopSample
                        glideBlend > 0.05f && loopReady -> glideSample
                        else -> monoDry
                    }
                val revWet = activeReverb.process(revSource * currentReverbSend) * 0.55f
                for (c in 0 until ch) {
                    val base = idx + c
                    val mixed = (samples[base] / 32768f) + revWet * currentLoudnessGain
                    samples[base] = (mixed.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                }
            }
            idx += ch

            val echoSource = if (currentEchoFeedback > 0.05f) fullEchoMono / ch else vocalMono / ch
            val echoFbSample =
                if (currentEchoFeedback > 0.001f) {
                    val rawFb = (echoWetMono / ch) * currentEchoFeedback
                    if (currentDubFeedbackTone > 0.001f) {
                        val fbLpCoeff = (0.45f - 0.34f * currentDubFeedbackTone).coerceIn(0.08f, 0.5f)
                        echoFbLpState += fbLpCoeff * (rawFb - echoFbLpState)
                        rawFb * (1f - currentDubFeedbackTone) + echoFbLpState * currentDubFeedbackTone
                    } else {
                        echoFbLpState = rawFb
                        rawFb
                    }
                } else {
                    echoFbLpState = 0f
                    0f
                }
            echoBuffer[echoWriteIdx] = (echoSource * currentEchoSend + echoFbSample).coerceIn(-1.2f, 1.2f)
            echoWriteIdx = (echoWriteIdx + 1) % maxEchoSamples

            if (collector != null) {
                sumFullSq += (monoDry * monoDry).toDouble()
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
        currentEchoFeedback = targetEchoFeedback.coerceIn(0f, 0.74f)
        currentReverbSend = targetReverbSend.coerceIn(0f, 1f)
        currentLowPassMix = targetLowPassMix.coerceIn(0f, 1f)
        currentHighPassMix = targetHighPassMix.coerceIn(0f, 1f)
        currentPitchGlideRate = glideTarget
        currentDubFeedbackTone = targetDubFeedbackTone.coerceIn(0f, 1f)
        currentLoopAmount = targetLoopAmount.coerceIn(0f, 1f)
        currentRewindAmount = targetRewindAmount.coerceIn(0f, 1f)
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

    /** 4 damped parallel comb filters + 2 series all-pass filters (~30 KB at 48 kHz). */
    private class SchroederReverb(sampleRate: Double) {
        private val combDelays =
            intArrayOf(
                (sampleRate * 0.0297).roundToInt().coerceAtLeast(32),
                (sampleRate * 0.0371).roundToInt().coerceAtLeast(32),
                (sampleRate * 0.0411).roundToInt().coerceAtLeast(32),
                (sampleRate * 0.0437).roundToInt().coerceAtLeast(32),
            )
        private val combs = Array(combDelays.size) { FloatArray(combDelays[it]) }
        private val combIdx = IntArray(combDelays.size)
        private val combLp = FloatArray(combDelays.size)
        private val combFeedback = 0.86f
        private val combDamp = 0.30f

        private val apDelays =
            intArrayOf(
                (sampleRate * 0.0050).roundToInt().coerceAtLeast(16),
                (sampleRate * 0.0017).roundToInt().coerceAtLeast(16),
            )
        private val allPasses = Array(apDelays.size) { FloatArray(apDelays[it]) }
        private val apIdx = IntArray(apDelays.size)
        private val apGain = 0.5f

        fun process(input: Float): Float {
            var acc = 0f
            for (i in combs.indices) {
                val buf = combs[i]
                val idx = combIdx[i]
                val delayed = buf[idx]
                val lp = delayed * (1f - combDamp) + combLp[i] * combDamp
                combLp[i] = lp
                buf[idx] = (input + lp * combFeedback).coerceIn(-1.5f, 1.5f)
                combIdx[i] = (idx + 1) % buf.size
                acc += delayed
            }
            var y = acc * 0.25f
            for (i in allPasses.indices) {
                val buf = allPasses[i]
                val idx = apIdx[i]
                val delayed = buf[idx]
                val out = delayed - apGain * y
                buf[idx] = (y + apGain * delayed).coerceIn(-1.5f, 1.5f)
                apIdx[i] = (idx + 1) % buf.size
                y = out
            }
            return y.coerceIn(-1.2f, 1.2f)
        }

        fun reset() {
            combs.forEach { it.fill(0f) }
            combIdx.fill(0)
            combLp.fill(0f)
            allPasses.forEach { it.fill(0f) }
            apIdx.fill(0)
        }
    }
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
