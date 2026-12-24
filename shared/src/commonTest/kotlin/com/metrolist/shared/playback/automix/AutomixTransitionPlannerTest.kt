package com.metrolist.shared.playback.automix

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutomixTransitionPlannerTest {
    private val planner = AutomixTransitionPlanner()

    @Test
    fun plansBeatmatchEqSwapWithinEightPercentTempoWindow() {
        val outgoing = track(id = "a", bpm = 120f, key = CamelotKey(8, CamelotMode.A), rms = 0.28f)
        val incoming = track(id = "b", bpm = 126f, key = CamelotKey(9, CamelotMode.A), rms = 0.30f)

        val plan = planner.plan(outgoing, incoming)

        assertEquals(TransitionType.BEATMATCH_EQ_SWAP, plan.type)
        assertEquals(TempoMatchMode.DIRECT, plan.tempoMatchMode)
        val ratio = assertNotNull(plan.incomingTempoRatio)
        assertTrue(abs(ratio - (120f / 126f)) < 1e-4f)
        assertNotNull(plan.eqBassSwapProgress)
        assertNull(plan.fallbackReason)
        assertEquals(0.85f, plan.camelotScore)
        val delta = assertNotNull(plan.energyDelta)
        assertTrue(abs(delta - 0.02f) < 1e-4f)
    }

    @Test
    fun supportsHalfTimeAndDoubleTimeDetection() {
        val halfTime = AutomixTransitionPlanner.evaluateTempoCompatibility(outgoingBpm = 64f, incomingBpm = 128f)
        assertEquals(TempoMatchMode.HALF_TIME, halfTime.mode)
        assertTrue(halfTime.isEligible)
        assertTrue(abs(halfTime.ratio - 1f) < 1e-4f)

        val doubleTime = AutomixTransitionPlanner.evaluateTempoCompatibility(outgoingBpm = 124f, incomingBpm = 64f)
        assertEquals(TempoMatchMode.DOUBLE_TIME, doubleTime.mode)
        assertTrue(doubleTime.isEligible)
        assertTrue(abs(doubleTime.ratio - (124f / 128f)) < 1e-4f)
    }

    @Test
    fun rejectsTempoMatchingBeyondEightPercent() {
        val outgoing = track(id = "a", bpm = 120f, rms = null)
        val incoming = track(id = "b", bpm = 140f, rms = null)

        val plan = planner.plan(outgoing, incoming)

        assertEquals(TransitionType.STANDARD_CROSSFADE, plan.type)
        assertEquals(TempoMatchMode.NONE, plan.tempoMatchMode)
        assertNull(plan.incomingTempoRatio)
        assertEquals("tempo_delta_exceeds_limit", plan.fallbackReason)
        assertNull(plan.camelotScore)
        assertNull(plan.energyDelta)
    }

    @Test
    fun missingAnalysisNeverInventsValuesAndFallsBackCleanly() {
        val outgoing = TrackAnalysis(songId = "a", durationMs = 180_000L, sampleRateHz = 44_100)
        val incoming = TrackAnalysis(songId = "b", durationMs = 200_000L, sampleRateHz = 44_100)

        val plan = planner.plan(outgoing, incoming)

        assertEquals(TransitionType.STANDARD_CROSSFADE, plan.type)
        assertEquals(AnalysisConfidence.NONE, plan.confidence)
        assertEquals(TempoMatchMode.NONE, plan.tempoMatchMode)
        assertNull(plan.incomingTempoRatio)
        assertNull(plan.effectiveOutgoingBpm)
        assertNull(plan.effectiveIncomingBpm)
        assertNull(plan.camelotScore)
        assertNull(plan.energyDelta)
        assertFalse(plan.phraseAligned)
        assertEquals("missing_bpm_analysis", plan.fallbackReason)
    }

    @Test
    fun lowConfidenceBpmTriggersFallback() {
        val outgoing = track(id = "a", bpm = 120f, bpmConfidence = AnalysisConfidence.LOW, rms = 0.25f)
        val incoming = track(id = "b", bpm = 120f, bpmConfidence = AnalysisConfidence.HIGH, rms = 0.25f)

        val plan = planner.plan(outgoing, incoming)

        assertEquals(TransitionType.ENERGY_CROSSFADE, plan.type)
        assertEquals(AnalysisConfidence.LOW, plan.confidence)
        assertEquals(TempoMatchMode.NONE, plan.tempoMatchMode)
        assertNull(plan.incomingTempoRatio)
        assertEquals("low_bpm_confidence", plan.fallbackReason)
    }

    @Test
    fun harmonicKeyClashAvoidsLongBeatmatchEqSwap() {
        val outgoing = track(id = "a", bpm = 122f, key = CamelotKey(8, CamelotMode.A), rms = 0.3f)
        val incoming = track(id = "b", bpm = 122f, key = CamelotKey(2, CamelotMode.A), rms = 0.3f)

        val plan = planner.plan(outgoing, incoming)

        assertEquals(TransitionType.ENERGY_CROSSFADE, plan.type)
        assertEquals(0.1f, plan.camelotScore)
        assertNull(plan.eqBassSwapProgress)
        assertEquals("harmonic_key_clash", plan.fallbackReason)
    }

    @Test
    fun phraseAlignedHarmonicBlendSelectedWhenTempoIneligible() {
        val outPhrases = listOf(PhraseSegment(164_000L, 180_000L, PhraseType.OUTRO, 0.15f, AnalysisConfidence.HIGH))
        val inPhrases = listOf(PhraseSegment(2_000L, 18_000L, PhraseType.INTRO, 0.12f, AnalysisConfidence.HIGH))
        val outgoing = track(id = "a", bpm = 100f, key = CamelotKey(5, CamelotMode.A), phrases = outPhrases)
        val incoming = track(id = "b", bpm = 128f, key = CamelotKey(5, CamelotMode.B), phrases = inPhrases)

        val plan = planner.plan(outgoing, incoming)

        assertEquals(TransitionType.HARMONIC_PHRASE_BLEND, plan.type)
        assertTrue(plan.phraseAligned)
        assertEquals(164_000L, plan.outgoingCueMs)
        assertEquals(2_000L, plan.incomingCueMs)
        assertEquals(0.9f, plan.camelotScore)
        assertNull(plan.incomingTempoRatio)
    }

    private fun track(
        id: String,
        bpm: Float,
        durationMs: Long = 180_000L,
        bpmConfidence: AnalysisConfidence = AnalysisConfidence.HIGH,
        key: CamelotKey? = null,
        keyConfidence: AnalysisConfidence = if (key != null) AnalysisConfidence.HIGH else AnalysisConfidence.NONE,
        phrases: List<PhraseSegment> = emptyList(),
        phraseConfidence: AnalysisConfidence = if (phrases.isNotEmpty()) AnalysisConfidence.HIGH else AnalysisConfidence.NONE,
        rms: Float? = null,
    ): TrackAnalysis {
        val beatIntervalMs = 60_000.0 / bpm
        val beats =
            generateSequence(0) { it + 1 }
                .map { index ->
                    BeatPosition(
                        timestampMs = (index * beatIntervalMs).toLong(),
                        beatInBar = index % 4,
                        isDownbeat = index % 4 == 0,
                        confidence = 0.9f,
                    )
                }.takeWhile { it.timestampMs < durationMs }
                .toList()
        val grid =
            BeatGrid(
                bpm = bpm,
                beatsPerBar = 4,
                firstDownbeatMs = 0L,
                beats = beats,
                confidence = bpmConfidence,
                confidenceScore = 0.9f,
            )
        return TrackAnalysis(
            songId = id,
            durationMs = durationMs,
            sampleRateHz = 44_100,
            beatGrid = grid,
            bpmConfidence = bpmConfidence,
            key = key,
            keyConfidence = keyConfidence,
            phrases = phrases,
            phraseConfidence = phraseConfidence,
            averageRms = rms,
        )
    }
}
