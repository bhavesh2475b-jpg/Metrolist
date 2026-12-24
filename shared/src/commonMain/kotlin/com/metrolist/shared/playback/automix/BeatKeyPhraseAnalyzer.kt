package com.metrolist.shared.playback.automix

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deterministic, pure-Kotlin PCM analyzer for Phase 1 Automix.
 *
 * Implemented and tested:
 * - Mono downmixing & linear resampling
 * - Radix-2 Cooley–Tukey FFT with Hann windowing
 * - Half-wave-rectified spectral flux onset detection
 * - Autocorrelation BPM estimation (with parabolic interpolation)
 * - Beat-grid phase alignment & 4/4 downbeat estimation
 * - Overall & windowed RMS energy analysis
 *
 * Intentionally unimplemented in Phase 1 (always returned as `null` / empty with
 * [AnalysisConfidence.NONE]):
 * - Musical key detection (Camelot Wheel)
 * - Structural phrase segmentation
 */
class BeatKeyPhraseAnalyzer(
    private val targetSampleRateHz: Int = DEFAULT_TARGET_SAMPLE_RATE_HZ,
    private val fftSize: Int = DEFAULT_FFT_SIZE,
    private val hopSize: Int = DEFAULT_HOP_SIZE,
    private val minBpm: Float = DEFAULT_MIN_BPM,
    private val maxBpm: Float = DEFAULT_MAX_BPM,
    private val beatsPerBar: Int = DEFAULT_BEATS_PER_BAR,
    private val energyWindowMs: Long = DEFAULT_ENERGY_WINDOW_MS,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    init {
        require(targetSampleRateHz > 0) { "targetSampleRateHz must be positive" }
        require(fftSize >= 2 && (fftSize and (fftSize - 1)) == 0) { "fftSize must be a power of 2 >= 2, got $fftSize" }
        require(hopSize in 1..fftSize) { "hopSize must be in 1..$fftSize, got $hopSize" }
        require(minBpm > 0f && maxBpm > minBpm) { "Invalid BPM range: $minBpm..$maxBpm" }
        require(beatsPerBar > 0) { "beatsPerBar must be positive" }
        require(energyWindowMs > 0L) { "energyWindowMs must be positive" }
    }

    /**
     * Analyzes interleaved PCM16 samples off the calling/main thread.
     */
    suspend fun analyzePcm16(
        songId: String,
        samples: ShortArray,
        sampleRateHz: Int,
        channelCount: Int,
    ): TrackAnalysis =
        withContext(dispatcher) {
            analyzePcm16Sync(songId, samples, sampleRateHz, channelCount)
        }

    /**
     * Analyzes interleaved normalized float PCM samples (`-1f..1f`) off the calling/main thread.
     */
    suspend fun analyzeFloatPcm(
        songId: String,
        samples: FloatArray,
        sampleRateHz: Int,
        channelCount: Int,
    ): TrackAnalysis =
        withContext(dispatcher) {
            analyzeFloatPcmSync(songId, samples, sampleRateHz, channelCount)
        }

    fun analyzePcm16Sync(
        songId: String,
        samples: ShortArray,
        sampleRateHz: Int,
        channelCount: Int,
    ): TrackAnalysis {
        require(sampleRateHz > 0) { "sampleRateHz must be positive, got $sampleRateHz" }
        require(channelCount > 0) { "channelCount must be positive, got $channelCount" }
        val normalized = FloatArray(samples.size) { index -> samples[index] / 32768f }
        return analyzeFloatPcmSync(songId, normalized, sampleRateHz, channelCount)
    }

    fun analyzeFloatPcmSync(
        songId: String,
        samples: FloatArray,
        sampleRateHz: Int,
        channelCount: Int,
    ): TrackAnalysis {
        require(sampleRateHz > 0) { "sampleRateHz must be positive, got $sampleRateHz" }
        require(channelCount > 0) { "channelCount must be positive, got $channelCount" }

        val frameCount = samples.size / channelCount
        val durationMs = if (frameCount == 0) 0L else (frameCount * 1000L) / sampleRateHz
        if (frameCount == 0) {
            return TrackAnalysis(
                songId = songId,
                durationMs = 0L,
                sampleRateHz = sampleRateHz,
            )
        }

        val monoOriginal = downmixToMono(samples, channelCount)
        val mono =
            if (sampleRateHz == targetSampleRateHz) {
                monoOriginal
            } else {
                resampleLinear(monoOriginal, sampleRateHz, targetSampleRateHz)
            }

        val (averageRms, energyContour) = computeRmsEnergy(mono, targetSampleRateHz, energyWindowMs)

        // Silence or near-silence cannot produce a meaningful tempo or beat grid.
        if (averageRms < SILENCE_RMS_THRESHOLD || mono.size < fftSize * 4) {
            return TrackAnalysis(
                songId = songId,
                durationMs = durationMs,
                sampleRateHz = sampleRateHz,
                averageRms = averageRms,
                energyContour = energyContour,
                energyWindowMs = energyWindowMs,
            )
        }

        val onsetResult = computeSpectralFlux(mono, targetSampleRateHz, fftSize, hopSize)
        val onsetEnvelope = normalizeOnsetEnvelope(onsetResult.flux)
        val lowBandEnvelope = normalizeOnsetEnvelope(onsetResult.lowBandFlux)
        val frameRateHz = targetSampleRateHz.toDouble() / hopSize.toDouble()

        val tempo = estimateTempo(onsetEnvelope, frameRateHz, minBpm, maxBpm)
        val beatGrid =
            tempo?.let { estimate ->
                estimateBeatGrid(
                    onsetEnvelope = onsetEnvelope,
                    lowBandEnvelope = lowBandEnvelope,
                    frameRateHz = frameRateHz,
                    durationMs = durationMs,
                    bpm = estimate.bpm,
                    confidenceScore = estimate.confidenceScore,
                    beatsPerBar = beatsPerBar,
                )
            }

        return TrackAnalysis(
            songId = songId,
            durationMs = durationMs,
            sampleRateHz = sampleRateHz,
            beatGrid = beatGrid,
            bpmConfidence = beatGrid?.confidence ?: AnalysisConfidence.NONE,
            // Key detection and structural phrase detection are intentionally deferred beyond Phase 1.
            key = null,
            keyConfidence = AnalysisConfidence.NONE,
            phrases = emptyList(),
            phraseConfidence = AnalysisConfidence.NONE,
            averageRms = averageRms,
            energyContour = energyContour,
            energyWindowMs = energyWindowMs,
        )
    }

    internal data class OnsetResult(
        val flux: FloatArray,
        val lowBandFlux: FloatArray,
    )

    internal data class TempoEstimate(
        val bpm: Float,
        val confidenceScore: Float,
    )

    internal companion object {
        const val DEFAULT_TARGET_SAMPLE_RATE_HZ = 22_050
        const val DEFAULT_FFT_SIZE = 1024
        const val DEFAULT_HOP_SIZE = 256
        const val DEFAULT_MIN_BPM = 60f
        const val DEFAULT_MAX_BPM = 200f
        const val DEFAULT_BEATS_PER_BAR = 4
        const val DEFAULT_ENERGY_WINDOW_MS = 500L

        private const val SILENCE_RMS_THRESHOLD = 1e-4f
        private const val LOW_BAND_CUTOFF_HZ = 200.0
        private const val LOG_COMPRESSION_FACTOR = 10.0

        internal fun downmixToMono(
            interleaved: FloatArray,
            channelCount: Int,
        ): FloatArray {
            val frames = interleaved.size / channelCount
            if (channelCount == 1) return interleaved.copyOf(frames)
            val mono = FloatArray(frames)
            val invChannels = 1f / channelCount
            var src = 0
            for (i in 0 until frames) {
                var sum = 0f
                for (ch in 0 until channelCount) {
                    sum += interleaved[src++]
                }
                mono[i] = sum * invChannels
            }
            return mono
        }

        internal fun resampleLinear(
            input: FloatArray,
            sourceRateHz: Int,
            targetRateHz: Int,
        ): FloatArray {
            if (input.isEmpty() || sourceRateHz == targetRateHz) return input.copyOf()
            val ratio = sourceRateHz.toDouble() / targetRateHz.toDouble()
            val outputLength = max(1, (input.size / ratio).roundToInt())
            val output = FloatArray(outputLength)
            val lastIndex = input.lastIndex
            for (i in 0 until outputLength) {
                val srcPos = i * ratio
                val idx = srcPos.toInt().coerceIn(0, lastIndex)
                val nextIdx = (idx + 1).coerceAtMost(lastIndex)
                val frac = (srcPos - idx).toFloat()
                output[i] = input[idx] * (1f - frac) + input[nextIdx] * frac
            }
            return output
        }

        internal fun computeRmsEnergy(
            mono: FloatArray,
            sampleRateHz: Int,
            windowMs: Long,
        ): Pair<Float, FloatArray> {
            if (mono.isEmpty()) return 0f to FloatArray(0)
            var totalSumSq = 0.0
            for (s in mono) {
                val d = s.toDouble()
                totalSumSq += d * d
            }
            val averageRms = sqrt(totalSumSq / mono.size).toFloat()

            val windowSamples = max(1, ((sampleRateHz * windowMs) / 1000L).toInt())
            val windowCount = (mono.size + windowSamples - 1) / windowSamples
            val contour = FloatArray(windowCount)
            var offset = 0
            for (w in 0 until windowCount) {
                val end = (offset + windowSamples).coerceAtMost(mono.size)
                var sumSq = 0.0
                for (i in offset until end) {
                    val d = mono[i].toDouble()
                    sumSq += d * d
                }
                contour[w] = sqrt(sumSq / (end - offset)).toFloat()
                offset = end
            }
            return averageRms to contour
        }

        /**
         * In-place iterative Radix-2 Cooley–Tukey FFT.
         * [real] and [imag] must have the same power-of-two length.
         */
        internal fun fft(
            real: DoubleArray,
            imag: DoubleArray,
        ) {
            val n = real.size
            require(n == imag.size) { "real and imag must have equal length" }
            require(n > 0 && (n and (n - 1)) == 0) { "FFT length must be a power of 2, got $n" }
            if (n == 1) return

            // Bit-reversal permutation.
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while ((j and bit) != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    val tmpR = real[i]
                    real[i] = real[j]
                    real[j] = tmpR
                    val tmpI = imag[i]
                    imag[i] = imag[j]
                    imag[j] = tmpI
                }
            }

            var len = 2
            while (len <= n) {
                val half = len shr 1
                val angleStep = -2.0 * PI / len
                val wStepR = cos(angleStep)
                val wStepI = sin(angleStep)
                var start = 0
                while (start < n) {
                    var wR = 1.0
                    var wI = 0.0
                    for (k in 0 until half) {
                        val even = start + k
                        val odd = even + half
                        val tR = wR * real[odd] - wI * imag[odd]
                        val tI = wR * imag[odd] + wI * real[odd]
                        real[odd] = real[even] - tR
                        imag[odd] = imag[even] - tI
                        real[even] += tR
                        imag[even] += tI
                        val nextWR = wR * wStepR - wI * wStepI
                        wI = wR * wStepI + wI * wStepR
                        wR = nextWR
                    }
                    start += len
                }
                len = len shl 1
            }
        }

        internal fun hannWindow(size: Int): DoubleArray = DoubleArray(size) { i -> 0.5 * (1.0 - cos((2.0 * PI * i) / (size - 1))) }

        internal fun computeSpectralFlux(
            mono: FloatArray,
            sampleRateHz: Int,
            fftSize: Int,
            hopSize: Int,
        ): OnsetResult {
            val frameCount = if (mono.size < fftSize) 0 else 1 + (mono.size - fftSize) / hopSize
            if (frameCount <= 1) return OnsetResult(FloatArray(0), FloatArray(0))

            val bins = (fftSize / 2) + 1
            val lowBinLimit = max(1, ((LOW_BAND_CUTOFF_HZ * fftSize) / sampleRateHz).roundToInt()).coerceAtMost(bins - 1)
            val window = hannWindow(fftSize)
            val real = DoubleArray(fftSize)
            val imag = DoubleArray(fftSize)
            val prevMag = DoubleArray(bins)
            val flux = FloatArray(frameCount)
            val lowFlux = FloatArray(frameCount)

            for (frame in 0 until frameCount) {
                val offset = frame * hopSize
                for (i in 0 until fftSize) {
                    real[i] = mono[offset + i].toDouble() * window[i]
                    imag[i] = 0.0
                }
                fft(real, imag)

                var totalDiff = 0.0
                var lowDiff = 0.0
                for (k in 0 until bins) {
                    val mag = ln1p(LOG_COMPRESSION_FACTOR * sqrt(real[k] * real[k] + imag[k] * imag[k]))
                    val diff = mag - prevMag[k]
                    if (frame > 0 && diff > 0.0) {
                        totalDiff += diff
                        if (k <= lowBinLimit) lowDiff += diff
                    }
                    prevMag[k] = mag
                }
                flux[frame] = totalDiff.toFloat()
                lowFlux[frame] = lowDiff.toFloat()
            }
            return OnsetResult(flux, lowFlux)
        }

        internal fun normalizeOnsetEnvelope(raw: FloatArray): FloatArray {
            if (raw.isEmpty()) return raw
            var maxVal = 0f
            for (v in raw) if (v > maxVal) maxVal = v
            if (maxVal <= 1e-6f) return FloatArray(raw.size)

            val halfWindow = 16
            val out = FloatArray(raw.size)
            for (i in raw.indices) {
                val start = (i - halfWindow).coerceAtLeast(0)
                val end = (i + halfWindow).coerceAtMost(raw.lastIndex)
                var sum = 0f
                for (j in start..end) sum += raw[j]
                val mean = sum / (end - start + 1)
                val value = (raw[i] - mean * 0.5f).coerceAtLeast(0f)
                out[i] = value
            }

            var outMax = 0f
            for (v in out) if (v > outMax) outMax = v
            if (outMax <= 1e-6f) return FloatArray(raw.size)
            val inv = 1f / outMax
            for (i in out.indices) out[i] *= inv
            return out
        }

        internal fun estimateTempo(
            onsetEnvelope: FloatArray,
            frameRateHz: Double,
            minBpm: Float,
            maxBpm: Float,
        ): TempoEstimate? {
            if (onsetEnvelope.size < 32) return null

            var mean = 0.0
            for (v in onsetEnvelope) mean += v
            mean /= onsetEnvelope.size
            var variance = 0.0
            val centered = DoubleArray(onsetEnvelope.size) { i ->
                val d = onsetEnvelope[i] - mean
                variance += d * d
                d
            }
            if (variance <= 1e-9) return null

            val minLag = max(2, ((60.0 * frameRateHz) / maxBpm).roundToInt())
            val maxLag = ((60.0 * frameRateHz) / minBpm).roundToInt().coerceAtMost(onsetEnvelope.size / 2)
            if (minLag >= maxLag) return null

            val acf = DoubleArray(maxLag + 1)
            var bestLag = -1
            var bestWeightedScore = Double.NEGATIVE_INFINITY
            var rawBestScore = 0.0

            for (lag in minLag..maxLag) {
                var sum = 0.0
                val limit = centered.size - lag
                for (i in 0 until limit) {
                    sum += centered[i] * centered[i + lag]
                }
                val normalized = (sum / variance) * (centered.size.toDouble() / limit.toDouble())
                acf[lag] = normalized

                // Gentle log-normal prior centered around 120 BPM reduces spurious half/double-time errors.
                val bpm = (60.0 * frameRateHz) / lag
                val octavePrior = 1.0 - 0.12 * abs(ln(bpm / 120.0))
                val weighted = normalized * octavePrior.coerceIn(0.65, 1.0)
                if (weighted > bestWeightedScore) {
                    bestWeightedScore = weighted
                    rawBestScore = normalized
                    bestLag = lag
                }
            }

            if (bestLag < 0 || rawBestScore <= 0.1) return null

            // Guard against half-time octave errors (e.g., 128 BPM locking to 64 BPM when bar accents or
            // lag-normalization boost 2*T slightly above T).
            val halfLagCenter = (bestLag / 2.0).roundToInt()
            if (halfLagCenter in minLag..maxLag) {
                var bestHalfLag = -1
                var bestHalfAcf = Double.NEGATIVE_INFINITY
                val searchStart = (halfLagCenter - 1).coerceAtLeast(minLag)
                val searchEnd = (halfLagCenter + 1).coerceAtMost(maxLag)
                for (candidate in searchStart..searchEnd) {
                    if (acf[candidate] > bestHalfAcf) {
                        bestHalfAcf = acf[candidate]
                        bestHalfLag = candidate
                    }
                }
                if (bestHalfLag > 0) {
                    val halfLagBpm = (60.0 * frameRateHz) / bestHalfLag
                    if (halfLagBpm <= 165.0 && bestHalfAcf >= rawBestScore * 0.80) {
                        bestLag = bestHalfLag
                        rawBestScore = bestHalfAcf
                    }
                }
            }

            // Parabolic interpolation for sub-frame lag accuracy.
            val refinedLag =
                if (bestLag in (minLag + 1) until maxLag) {
                    val left = acf[bestLag - 1]
                    val center = acf[bestLag]
                    val right = acf[bestLag + 1]
                    val denom = left - 2.0 * center + right
                    if (abs(denom) > 1e-9) {
                        val delta = (0.5 * (left - right) / denom).coerceIn(-0.5, 0.5)
                        bestLag + delta
                    } else {
                        bestLag.toDouble()
                    }
                } else {
                    bestLag.toDouble()
                }

            val estimatedBpm = ((60.0 * frameRateHz) / refinedLag).toFloat()
            if (!estimatedBpm.isFinite() || estimatedBpm !in minBpm..maxBpm) return null

            val confidence = ((rawBestScore - 0.08) / 0.55).toFloat().coerceIn(0f, 1f)
            return TempoEstimate(bpm = estimatedBpm, confidenceScore = confidence)
        }

        internal fun estimateBeatGrid(
            onsetEnvelope: FloatArray,
            lowBandEnvelope: FloatArray,
            frameRateHz: Double,
            durationMs: Long,
            bpm: Float,
            confidenceScore: Float,
            beatsPerBar: Int,
        ): BeatGrid {
            val periodFrames = (60.0 * frameRateHz) / bpm
            val maxPhaseSteps = max(1, periodFrames.roundToInt())

            // Pick the phase offset with highest average onset energy across all beat locations.
            var bestPhase = 0.0
            var bestPhaseScore = Double.NEGATIVE_INFINITY
            for (phaseStep in 0 until maxPhaseSteps) {
                var pos = phaseStep.toDouble()
                var score = 0.0
                var count = 0
                while (pos < onsetEnvelope.size) {
                    val idx = pos.roundToInt().coerceIn(0, onsetEnvelope.lastIndex)
                    score += onsetEnvelope[idx]
                    count++
                    pos += periodFrames
                }
                val avg = if (count > 0) score / count else 0.0
                if (avg > bestPhaseScore) {
                    bestPhaseScore = avg
                    bestPhase = phaseStep.toDouble()
                }
            }

            // Build beat frame positions.
            val beatFrames = mutableListOf<Int>()
            var pos = bestPhase
            while (pos < onsetEnvelope.size) {
                beatFrames += pos.roundToInt().coerceIn(0, onsetEnvelope.lastIndex)
                pos += periodFrames
            }

            // Score each bar-phase candidate using combined low-band + full-band onset strength.
            val downbeatPhase =
                if (beatFrames.size >= beatsPerBar) {
                    var bestBarOffset = 0
                    var bestBarScore = Double.NEGATIVE_INFINITY
                    for (offset in 0 until beatsPerBar) {
                        var sum = 0.0
                        var count = 0
                        var idx = offset
                        while (idx < beatFrames.size) {
                            val frame = beatFrames[idx]
                            val low = if (frame < lowBandEnvelope.size) lowBandEnvelope[frame] else 0f
                            sum += 0.65 * low + 0.35 * onsetEnvelope[frame]
                            count++
                            idx += beatsPerBar
                        }
                        val avg = if (count > 0) sum / count else 0.0
                        if (avg > bestBarScore) {
                            bestBarScore = avg
                            bestBarOffset = offset
                        }
                    }
                    bestBarOffset
                } else {
                    0
                }

            val periodMs = (60_000.0 / bpm)
            val beats =
                beatFrames.mapIndexed { index, frame ->
                    val timestampMs = ((frame * 1000.0) / frameRateHz).roundToLong().coerceIn(0L, durationMs)
                    val beatInBar = (index - downbeatPhase).mod(beatsPerBar)
                    BeatPosition(
                        timestampMs = timestampMs,
                        beatInBar = beatInBar,
                        isDownbeat = beatInBar == 0,
                        confidence = onsetEnvelope[frame].coerceIn(0f, 1f),
                    )
                }

            val firstDownbeatMs =
                beats.firstOrNull { it.isDownbeat }?.timestampMs
                    ?: ((bestPhase * 1000.0) / frameRateHz).roundToLong().coerceIn(0L, durationMs)

            // Guard against spurious confidence when the duration is too short for multiple bars.
            val durationFactor = (durationMs / (periodMs * beatsPerBar * 2.0)).toFloat().coerceIn(0.35f, 1f)
            val finalScore = (confidenceScore * durationFactor).coerceIn(0f, 1f)
            return BeatGrid(
                bpm = bpm,
                beatsPerBar = beatsPerBar,
                firstDownbeatMs = firstDownbeatMs,
                beats = beats,
                confidence = AnalysisConfidence.fromScore(finalScore),
                confidenceScore = finalScore,
            )
        }
    }
}
