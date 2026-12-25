package com.metrolist.android.playback

import com.metrolist.shared.playback.automix.AnalysisCoverage
import com.metrolist.shared.playback.automix.AutomixPcmSource
import kotlin.math.max

/**
 * Bounded, in-memory LRU ring-buffer store capturing real decoded mono PCM16 samples
 * from Metrolist's Media3 [AutomixPcmTapAudioProcessor] instances on `exo` and `nextPlayer`.
 *
 * Guarantees:
 * - Zero disk bloat and zero extra network requests.
 * - Strict RAM ceiling (`maxTracks * maxSamplesPerTrack * 2 bytes` ≈ 7.9 MB max).
 * - Decimates high sample rates (e.g. 44.1/48 kHz) by integer factor into mono ≤ 24 kHz
 *   so 30 seconds of audio fits inside ~1.3–1.4 MB per track without losing beat onsets.
 * - Never fabricates PCM, BPM, or `FULL_TRACK` coverage for a bounded ring-buffer window.
 */
internal class AutomixPcmCaptureStore(
    private val maxTracks: Int = DEFAULT_MAX_TRACKS,
    private val maxDurationSeconds: Int = DEFAULT_MAX_DURATION_SECONDS,
    private val targetMaxSampleRateHz: Int = DEFAULT_TARGET_MAX_SAMPLE_RATE_HZ,
) {
    sealed class CaptureResult {
        data class Hit(
            val source: AutomixPcmSource,
            val playerRole: String,
            val capturedDurationMs: Long,
        ) : CaptureResult()

        data class Miss(
            val reason: String,
            val capturedSamples: Int = 0,
            val sampleRateHz: Int = 0,
            val playerRole: String? = null,
        ) : CaptureResult()
    }

    private class TrackRingBuffer(
        val trackId: String,
        var playerRole: String,
        val outputSampleRateHz: Int,
        val inputSampleRateHz: Int,
        val inputChannelCount: Int,
        val decimationFactor: Int,
        val capacitySamples: Int,
    ) {
        val buffer = ShortArray(capacitySamples)
        var writeIndex = 0
        var totalSamplesWritten = 0L
        var lastTimestampUs = -1L
        var unsupportedEncodingSeen = false
        var decimationCounter = 0

        fun appendInterleavedPcm16(
            samples: ShortArray,
            sampleCount: Int,
            channelCount: Int,
            timestampUs: Long,
        ) {
            if (channelCount <= 0 || sampleCount < channelCount) return
            if (timestampUs >= 0L) lastTimestampUs = timestampUs
            val frames = sampleCount / channelCount
            var frame = 0
            while (frame < frames) {
                val keep = decimationCounter == 0
                decimationCounter++
                if (decimationCounter >= decimationFactor) decimationCounter = 0
                if (keep) {
                    val base = frame * channelCount
                    var sum = 0
                    for (ch in 0 until channelCount) {
                        sum += samples[base + ch].toInt()
                    }
                    val mono = (sum / channelCount).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    buffer[writeIndex] = mono
                    writeIndex++
                    if (writeIndex >= capacitySamples) writeIndex = 0
                    totalSamplesWritten++
                }
                frame++
            }
        }

        fun validSampleCount(): Int = totalSamplesWritten.coerceAtMost(capacitySamples.toLong()).toInt()

        fun snapshotChronological(): ShortArray {
            val count = validSampleCount()
            val out = ShortArray(count)
            if (count == 0) return out
            if (totalSamplesWritten <= capacitySamples.toLong()) {
                buffer.copyInto(out, destinationOffset = 0, startIndex = 0, endIndex = count)
            } else {
                val tailLen = capacitySamples - writeIndex
                buffer.copyInto(out, destinationOffset = 0, startIndex = writeIndex, endIndex = capacitySamples)
                buffer.copyInto(out, destinationOffset = tailLen, startIndex = 0, endIndex = writeIndex)
            }
            return out
        }
    }

    private val lock = Any()
    private val entries =
        object : LinkedHashMap<String, TrackRingBuffer>(maxTracks + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TrackRingBuffer>?): Boolean =
                size > maxTracks
        }
    private val unsupportedTracks = LinkedHashMap<String, String>()

    fun recordUnsupportedEncoding(
        trackId: String,
        playerRole: String,
        encoding: Int,
    ) {
        if (trackId.isBlank()) return
        synchronized(lock) {
            unsupportedTracks[trackId] = "unsupported_encoding:$encoding:$playerRole"
            if (unsupportedTracks.size > maxTracks * 2) {
                val first = unsupportedTracks.entries.iterator()
                if (first.hasNext()) {
                    first.next()
                    first.remove()
                }
            }
        }
    }

    /**
     * Writes interleaved PCM16 samples decoded from Media3 into the bounded mono ring buffer.
     */
    fun writeInterleavedPcm16(
        trackId: String,
        playerRole: String,
        samples: ShortArray,
        sampleCount: Int,
        sampleRateHz: Int,
        channelCount: Int,
        timestampUs: Long = -1L,
    ) {
        if (trackId.isBlank() || sampleCount <= 0 || sampleRateHz <= 0 || channelCount <= 0) return
        val decimation = max(1, (sampleRateHz + targetMaxSampleRateHz - 1) / targetMaxSampleRateHz)
        val outRate = max(1, sampleRateHz / decimation)
        val capacity = outRate * maxDurationSeconds

        synchronized(lock) {
            unsupportedTracks.remove(trackId)
            val existing = entries[trackId]
            val ring =
                if (existing != null && existing.inputSampleRateHz == sampleRateHz && existing.inputChannelCount == channelCount) {
                    existing.playerRole = playerRole
                    existing
                } else {
                    TrackRingBuffer(
                        trackId = trackId,
                        playerRole = playerRole,
                        outputSampleRateHz = outRate,
                        inputSampleRateHz = sampleRateHz,
                        inputChannelCount = channelCount,
                        decimationFactor = decimation,
                        capacitySamples = capacity,
                    ).also { entries[trackId] = it }
                }
            ring.appendInterleavedPcm16(samples, sampleCount, channelCount, timestampUs)
        }
    }

    /**
     * Returns a real decoded PCM snapshot for [trackId] if at least [minDurationMs] of audio
     * has been captured; otherwise returns an explicit [CaptureResult.Miss] reason.
     */
    fun snapshot(
        trackId: String,
        minDurationMs: Long = DEFAULT_MIN_CAPTURE_DURATION_MS,
        expectedTrackDurationMs: Long = 0L,
    ): CaptureResult {
        if (trackId.isBlank()) return CaptureResult.Miss(reason = "blank_track_id")
        synchronized(lock) {
            val ring = entries[trackId]
            if (ring == null) {
                val unsupported = unsupportedTracks[trackId]
                return CaptureResult.Miss(reason = unsupported ?: "no_capture_entry")
            }
            val count = ring.validSampleCount()
            val capturedDurationMs = (count * 1_000L) / ring.outputSampleRateHz
            if (capturedDurationMs < minDurationMs) {
                return CaptureResult.Miss(
                    reason = "insufficient_pcm:${capturedDurationMs}ms<${minDurationMs}ms",
                    capturedSamples = count,
                    sampleRateHz = ring.outputSampleRateHz,
                    playerRole = ring.playerRole,
                )
            }
            val samples = ring.snapshotChronological()
            val sourceLabel = "media3_pcm_tap_${ring.playerRole.lowercase()}"
            return CaptureResult.Hit(
                source =
                    AutomixPcmSource(
                        samples = samples,
                        sampleRateHz = ring.outputSampleRateHz,
                        channelCount = 1,
                        totalTrackDurationMs = if (expectedTrackDurationMs > 0L) expectedTrackDurationMs else capturedDurationMs,
                        coverage = AnalysisCoverage.PARTIAL_WINDOW,
                        sourceLabel = sourceLabel,
                    ),
                playerRole = ring.playerRole,
                capturedDurationMs = capturedDurationMs,
            )
        }
    }

    fun evict(trackId: String) {
        synchronized(lock) {
            entries.remove(trackId)
            unsupportedTracks.remove(trackId)
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            unsupportedTracks.clear()
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    companion object {
        const val DEFAULT_MAX_TRACKS = 6
        const val DEFAULT_MAX_DURATION_SECONDS = 30
        const val DEFAULT_TARGET_MAX_SAMPLE_RATE_HZ = 24_000
        const val DEFAULT_MIN_CAPTURE_DURATION_MS = 6_000L

        val shared = AutomixPcmCaptureStore()
    }
}
