package com.metrolist.shared.playback.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BeatKeyPhraseAnalyzerTest {
    private val analyzer = BeatKeyPhraseAnalyzer()

    @Test
    fun detectsSynthetic90BpmAndBeatGrid() {
        val sampleRateHz = 22_050
        val bpm = 90f
        val durationSeconds = 16
        val pcm = generateClickTrack(bpm, sampleRateHz, durationSeconds, channels = 1)

        val analysis = analyzer.analyzePcm16Sync("track-90", pcm, sampleRateHz, channelCount = 1)

        val grid = assertNotNull(analysis.beatGrid, "Expected a BeatGrid for 90 BPM synthetic audio")
        assertTrue(
            abs(grid.bpm - bpm) <= 1.5f,
            "Expected BPM near $bpm, got ${grid.bpm}",
        )
        assertTrue(
            analysis.bpmConfidence.isAtLeast(AnalysisConfidence.MEDIUM),
            "Expected at least MEDIUM confidence, got ${analysis.bpmConfidence}",
        )
        assertBeatSpacingMatches(grid, bpm, toleranceMs = 30L)
        assertTrue(grid.downbeats.isNotEmpty(), "Expected detected downbeats")
        assertNotNull(analysis.averageRms)
        assertTrue(analysis.energyContour.isNotEmpty())

        // Phase 1 honesty guard: key and phrase detection are not yet implemented.
        assertNull(analysis.key)
        assertEquals(AnalysisConfidence.NONE, analysis.keyConfidence)
        assertTrue(analysis.phrases.isEmpty())
        assertEquals(AnalysisConfidence.NONE, analysis.phraseConfidence)
    }

    @Test
    fun detectsSynthetic120BpmStereoResampledFrom44100Hz() {
        val sampleRateHz = 44_100
        val bpm = 120f
        val durationSeconds = 12
        val pcm = generateClickTrack(bpm, sampleRateHz, durationSeconds, channels = 2)

        val analysis = analyzer.analyzePcm16Sync("track-120", pcm, sampleRateHz, channelCount = 2)

        val grid = assertNotNull(analysis.beatGrid, "Expected a BeatGrid for 120 BPM stereo audio")
        assertTrue(
            abs(grid.bpm - bpm) <= 1.5f,
            "Expected BPM near $bpm, got ${grid.bpm}",
        )
        assertTrue(
            analysis.bpmConfidence.isAtLeast(AnalysisConfidence.MEDIUM),
            "Expected at least MEDIUM confidence, got ${analysis.bpmConfidence}",
        )
        assertBeatSpacingMatches(grid, bpm, toleranceMs = 25L)
        assertEquals(sampleRateHz, analysis.sampleRateHz)
        assertEquals(durationSeconds * 1000L, analysis.durationMs)
    }

    @Test
    fun silenceAndEmptyPcmReturnIncompleteAnalysisWithoutFailing() {
        val empty = analyzer.analyzePcm16Sync("empty", ShortArray(0), 44_100, channelCount = 2)
        assertNull(empty.beatGrid)
        assertEquals(AnalysisConfidence.NONE, empty.bpmConfidence)
        assertEquals(0L, empty.durationMs)

        val silence = ShortArray(22_050 * 4)
        val silentAnalysis = analyzer.analyzePcm16Sync("silence", silence, 22_050, channelCount = 1)
        assertNull(silentAnalysis.beatGrid)
        assertEquals(AnalysisConfidence.NONE, silentAnalysis.bpmConfidence)
        assertEquals(0f, silentAnalysis.averageRms)
    }

    @Test
    fun analysisIsDeterministic() {
        val pcm = generateClickTrack(120f, 22_050, durationSeconds = 10, channels = 1)
        val first = analyzer.analyzePcm16Sync("det", pcm, 22_050, channelCount = 1)
        val second = analyzer.analyzePcm16Sync("det", pcm, 22_050, channelCount = 1)
        assertEquals(first, second)
    }

    private fun assertBeatSpacingMatches(
        grid: BeatGrid,
        expectedBpm: Float,
        toleranceMs: Long,
    ) {
        val expectedIntervalMs = 60_000f / expectedBpm
        assertTrue(grid.beats.size >= 8, "Expected at least 8 detected beats, got ${grid.beats.size}")
        val intervals = grid.beats.zipWithNext { a, b -> b.timestampMs - a.timestampMs }
        val avgIntervalMs = intervals.average()
        assertTrue(
            abs(avgIntervalMs - expectedIntervalMs) <= toleranceMs,
            "Expected mean beat interval near $expectedIntervalMs ms, got $avgIntervalMs ms",
        )
    }

    private fun generateClickTrack(
        bpm: Float,
        sampleRateHz: Int,
        durationSeconds: Int,
        channels: Int,
    ): ShortArray {
        val totalFrames = sampleRateHz * durationSeconds
        val beatIntervalSamples = (sampleRateHz * 60.0 / bpm).toInt()
        val clickLength = (sampleRateHz * 0.08).toInt()
        val output = ShortArray(totalFrames * channels)

        var beatIndex = 0
        var startFrame = beatIntervalSamples / 2
        while (startFrame < totalFrames) {
            val isDownbeat = beatIndex % 4 == 0
            val freq = if (isDownbeat) 95.0 else 180.0
            val amplitude = if (isDownbeat) 0.9 else 0.55
            val endFrame = (startFrame + clickLength).coerceAtMost(totalFrames)
            for (f in startFrame until endFrame) {
                val local = f - startFrame
                val t = local.toDouble() / sampleRateHz
                val envelope = exp(-t * 45.0)
                val sample = (sin(2.0 * PI * freq * t) * envelope * amplitude * Short.MAX_VALUE)
                    .toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
                val base = f * channels
                for (ch in 0 until channels) {
                    output[base + ch] = sample
                }
            }
            startFrame += beatIntervalSamples
            beatIndex++
        }
        return output
    }
}
