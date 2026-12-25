package com.metrolist.android.playback

import com.metrolist.shared.playback.automix.AnalysisCoverage
import com.metrolist.shared.playback.automix.BeatKeyPhraseAnalyzer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

class AutomixPcmCaptureStoreTest {
    @Test
    fun capturesStereo48kHzDownmixesAndDecimatesAndDistinguishesPlayerRoles() {
        val store = AutomixPcmCaptureStore(maxTracks = 2, maxDurationSeconds = 10, targetMaxSampleRateHz = 24_000)

        // Write 8 seconds of stereo 48 kHz PCM16 for PRIMARY and NEXT.
        val frames = 48_000 * 8
        val stereo = ShortArray(frames * 2) { i -> ((i % 200) * 50).toShort() }
        store.writeInterleavedPcm16(
            trackId = "out_track",
            playerRole = "PRIMARY",
            samples = stereo,
            sampleCount = stereo.size,
            sampleRateHz = 48_000,
            channelCount = 2,
            timestampUs = 1_000_000L,
        )
        store.writeInterleavedPcm16(
            trackId = "in_track",
            playerRole = "NEXT",
            samples = stereo,
            sampleCount = stereo.size,
            sampleRateHz = 48_000,
            channelCount = 2,
            timestampUs = 0L,
        )

        val outResult = store.snapshot("out_track", minDurationMs = 6_000L, expectedTrackDurationMs = 180_000L)
        assertTrue(outResult is AutomixPcmCaptureStore.CaptureResult.Hit)
        outResult as AutomixPcmCaptureStore.CaptureResult.Hit
        assertEquals(24_000, outResult.source.sampleRateHz)
        assertEquals(1, outResult.source.channelCount)
        assertEquals(AnalysisCoverage.PARTIAL_WINDOW, outResult.source.coverage)
        assertEquals("media3_pcm_tap_primary", outResult.source.sourceLabel)
        assertEquals(8_000L, outResult.capturedDurationMs)

        val inResult = store.snapshot("in_track", minDurationMs = 6_000L, expectedTrackDurationMs = 200_000L)
        assertTrue(inResult is AutomixPcmCaptureStore.CaptureResult.Hit)
        inResult as AutomixPcmCaptureStore.CaptureResult.Hit
        assertEquals("NEXT", inResult.playerRole)
        assertEquals("media3_pcm_tap_next", inResult.source.sourceLabel)
    }

    @Test
    fun reportsExactMissReasonsAndEnforcesLruBound() {
        val store = AutomixPcmCaptureStore(maxTracks = 2, maxDurationSeconds = 10, targetMaxSampleRateHz = 24_000)

        val missing = store.snapshot("unknown")
        assertTrue(missing is AutomixPcmCaptureStore.CaptureResult.Miss)
        assertEquals("no_capture_entry", (missing as AutomixPcmCaptureStore.CaptureResult.Miss).reason)

        store.recordUnsupportedEncoding("float_track", "PRIMARY", encoding = 4)
        val unsupported = store.snapshot("float_track")
        assertTrue(unsupported is AutomixPcmCaptureStore.CaptureResult.Miss)
        assertTrue((unsupported as AutomixPcmCaptureStore.CaptureResult.Miss).reason.startsWith("unsupported_encoding:4:PRIMARY"))

        val shortPcm = ShortArray(22_050 * 2)
        store.writeInterleavedPcm16("short_track", "PRIMARY", shortPcm, shortPcm.size, 22_050, 1)
        val tooShort = store.snapshot("short_track", minDurationMs = 6_000L)
        assertTrue(tooShort is AutomixPcmCaptureStore.CaptureResult.Miss)
        assertTrue((tooShort as AutomixPcmCaptureStore.CaptureResult.Miss).reason.startsWith("insufficient_pcm:"))

        // LRU bound check: writing 3 tracks with maxTracks = 2 retains only 2.
        store.writeInterleavedPcm16("t2", "PRIMARY", shortPcm, shortPcm.size, 22_050, 1)
        store.writeInterleavedPcm16("t3", "NEXT", shortPcm, shortPcm.size, 22_050, 1)
        assertEquals(2, store.size())
    }

    @Test
    fun ringBufferWraparoundFeedsAccurateRealBpmAnalysis() =
        runTest {
            val store = AutomixPcmCaptureStore(maxTracks = 2, maxDurationSeconds = 12, targetMaxSampleRateHz = 24_000)
            val sr = 48_000
            val durationSeconds = 15 // Intentionally exceeds 12s buffer to exercise wraparound.
            val totalFrames = sr * durationSeconds
            val beatInterval = (sr * 60.0 / 120.0).toInt()
            val clickLen = (sr * 0.08).toInt()
            val stereo = ShortArray(totalFrames * 2)
            var frame = beatInterval / 2
            var beatIdx = 0
            while (frame < totalFrames) {
                val freq = if (beatIdx % 4 == 0) 95.0 else 180.0
                val amp = if (beatIdx % 4 == 0) 0.9 else 0.55
                val end = (frame + clickLen).coerceAtMost(totalFrames)
                for (f in frame until end) {
                    val t = (f - frame).toDouble() / sr
                    val v =
                        (sin(2.0 * PI * freq * t) * exp(-t * 45.0) * amp * Short.MAX_VALUE)
                            .toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            .toShort()
                    stereo[f * 2] = v
                    stereo[f * 2 + 1] = v
                }
                frame += beatInterval
                beatIdx++
            }

            store.writeInterleavedPcm16("wrap_120", "PRIMARY", stereo, stereo.size, sr, 2)
            val hit = store.snapshot("wrap_120", minDurationMs = 8_000L, expectedTrackDurationMs = 180_000L)
            assertTrue(hit is AutomixPcmCaptureStore.CaptureResult.Hit)
            hit as AutomixPcmCaptureStore.CaptureResult.Hit
            assertEquals(12_000L, hit.capturedDurationMs)

            val analysis =
                BeatKeyPhraseAnalyzer().analyze(
                    songId = "wrap_120",
                    pcmSamples = hit.source.samples,
                    sampleRateHz = hit.source.sampleRateHz,
                    channelCount = hit.source.channelCount,
                    durationMs = hit.capturedDurationMs,
                )
            val bpm = analysis.beatGrid?.bpm ?: 0f
            assertTrue("Expected ~120 BPM from wrapped 48kHz stereo ring buffer, got $bpm", abs(bpm - 120f) <= 2.5f)
        }
}
