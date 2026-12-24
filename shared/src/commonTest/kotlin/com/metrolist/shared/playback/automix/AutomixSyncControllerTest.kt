package com.metrolist.shared.playback.automix

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutomixSyncControllerTest {
    @Test
    fun computesTransitionProgressFromPlayoutTimestamps() {
        assertEquals(0f, AutomixSyncController.progressFromPlayoutUs(10_000_000L, 20_000_000L, 5_000_000L))
        assertEquals(0.5f, AutomixSyncController.progressFromPlayoutUs(10_000_000L, 20_000_000L, 15_000_000L))
        assertEquals(1f, AutomixSyncController.progressFromPlayoutUs(10_000_000L, 20_000_000L, 25_000_000L))
        assertEquals(1f, AutomixSyncController.progressFromPlayoutUs(10_000_000L, 20_000_000L, 12_000_000L, outgoingEnded = true))
    }

    @Test
    fun rampsIncomingPlaybackSpeedBackToUserSpeed() {
        val plan =
            TransitionPlan(
                outgoingSongId = "a",
                incomingSongId = "b",
                type = TransitionType.BEATMATCH_EQ_SWAP,
                confidence = AnalysisConfidence.HIGH,
                outgoingCueMs = 170_000L,
                incomingCueMs = 0L,
                transitionDurationMs = 10_000L,
                tempoMatchMode = TempoMatchMode.DIRECT,
                incomingTempoRatio = 0.96f,
            )

        assertTrue(abs(AutomixSyncController.incomingPlaybackSpeed(plan, 0.2f, userSpeed = 1f) - 0.96f) < 1e-4f)
        assertTrue(abs(AutomixSyncController.incomingPlaybackSpeed(plan, 0.75f, userSpeed = 1f) - 0.96f) < 1e-4f)
        assertTrue(abs(AutomixSyncController.incomingPlaybackSpeed(plan, 0.875f, userSpeed = 1f) - 0.98f) < 1e-4f)
        assertTrue(abs(AutomixSyncController.incomingPlaybackSpeed(plan, 1f, userSpeed = 1f) - 1f) < 1e-4f)
        assertEquals(1.1f, AutomixSyncController.incomingPlaybackSpeed(null, 0.5f, userSpeed = 1.1f))
    }

    @Test
    fun alignsCuesToBeatBoundariesAndComputesPhaseDrift() {
        val grid =
            BeatGrid(
                bpm = 120f,
                beatsPerBar = 4,
                firstDownbeatMs = 0L,
                beats =
                    listOf(
                        BeatPosition(0L, 0, true, 1f),
                        BeatPosition(500L, 1, false, 0.8f),
                        BeatPosition(1_000L, 2, false, 0.8f),
                        BeatPosition(1_500L, 3, false, 0.8f),
                        BeatPosition(2_000L, 0, true, 1f),
                    ),
                confidence = AnalysisConfidence.HIGH,
                confidenceScore = 0.9f,
            )

        assertEquals(2_000L, AutomixSyncController.alignToNearestBeatMs(1_600L, grid, preferDownbeat = true))
        assertEquals(1_500L, AutomixSyncController.alignToNearestBeatMs(1_600L, grid, preferDownbeat = false))
        assertEquals(0L, AutomixSyncController.phaseDriftMs(1_000L, grid, 1_000L, grid, 1f))
        val drift = assertNotNull(AutomixSyncController.phaseDriftMs(1_000L, grid, 1_050L, grid, 1f))
        assertTrue(abs(drift - 50L) <= 1L)
        assertNull(AutomixSyncController.phaseDriftMs(1_000L, grid, 1_000L, null, 1f))

        val plan =
            TransitionPlan(
                outgoingSongId = "a",
                incomingSongId = "b",
                type = TransitionType.BEATMATCH_EQ_SWAP,
                confidence = AnalysisConfidence.HIGH,
                outgoingCueMs = 2_000L,
                incomingCueMs = 0L,
                transitionDurationMs = 8_000L,
            )
        assertFalse(AutomixSyncController.shouldBeginTransition(1_999L, plan))
        assertTrue(AutomixSyncController.shouldBeginTransition(2_000L, plan))
    }
}
