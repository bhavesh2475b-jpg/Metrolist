package com.metrolist.shared.playback.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutomixDjEqTest {
    @Test
    fun beatmatchEqSwapPerformsBassSwapAndGainCompensation() {
        val plan =
            TransitionPlan(
                outgoingSongId = "a",
                incomingSongId = "b",
                type = TransitionType.BEATMATCH_EQ_SWAP,
                confidence = AnalysisConfidence.HIGH,
                outgoingCueMs = 170_000L,
                incomingCueMs = 0L,
                transitionDurationMs = 10_000L,
                eqBassSwapProgress = 0.5f,
            )

        val start = AutomixDjEqCurves.stateAt(plan, 0f)
        val mid = AutomixDjEqCurves.stateAt(plan, 0.5f)
        val end = AutomixDjEqCurves.stateAt(plan, 1f)

        // Incoming starts bass-cut; outgoing starts full bass.
        assertTrue(start.incoming.lowDb <= -17.5)
        assertEquals(0.0, start.outgoing.lowDb)
        assertEquals(0.0, start.outgoing.compensationDb)

        // Mid-transition applies overlap headroom compensation and swaps low shelves.
        assertTrue(mid.outgoing.compensationDb < -2.5)
        assertTrue(mid.incoming.compensationDb < -2.5)
        assertTrue(abs(mid.outgoing.lowDb - mid.incoming.lowDb) < 0.5)

        // End brings incoming bass to unity and cuts outgoing lows/mids/highs.
        assertEquals(0.0, end.incoming.lowDb)
        assertTrue(end.outgoing.lowDb <= -17.5)
        assertTrue(end.outgoing.midDb <= -11.5)
        assertTrue(end.outgoing.highDb <= -9.5)
    }

    @Test
    fun standardAndEnergyCrossfadesReturnIdentityEq() {
        val standard =
            TransitionPlan(
                outgoingSongId = "a",
                incomingSongId = "b",
                type = TransitionType.STANDARD_CROSSFADE,
                confidence = AnalysisConfidence.NONE,
                outgoingCueMs = 170_000L,
                incomingCueMs = 0L,
                transitionDurationMs = 10_000L,
            )
        assertEquals(DualDeckEqState.IDENTITY, AutomixDjEqCurves.stateAt(standard, 0.5f))
        assertEquals(DualDeckEqState.IDENTITY, AutomixDjEqCurves.stateAt(null, 0.5f))
    }

    @Test
    fun filterBypassesIdentityAndSmoothlyAttenuatesLowEndWithoutClipping() {
        val filter = AutomixDjEqFilter(sampleRateHz = 44_100, channelCount = 1)
        val identitySamples = ShortArray(512) { i -> (sin(2.0 * PI * 80.0 * i / 44_100.0) * 10_000).toInt().toShort() }
        val original = identitySamples.copyOf()

        assertTrue(filter.canBypassPcm16(DjEqGains.IDENTITY))
        filter.processPcm16(identitySamples, targetGains = DjEqGains.IDENTITY)
        assertTrue(identitySamples.contentEquals(original))

        // Process repeated blocks with heavy bass cut and verify attenuation + finite PCM16 bounds.
        val bassCut = DjEqGains(lowDb = -18.0, midDb = 0.0, highDb = 0.0, compensationDb = -3.0)
        assertFalse(filter.canBypassPcm16(bassCut))
        var peakAfter = 0
        repeat(10) {
            val block = ShortArray(1024) { i -> (sin(2.0 * PI * 80.0 * i / 44_100.0) * 28_000).toInt().toShort() }
            filter.processPcm16(block, targetGains = bassCut, smoothingAlpha = 0.5)
            peakAfter = block.maxOf { abs(it.toInt()) }
        }
        assertTrue(peakAfter < 18_000, "Expected bass-cut output attenuated well below input peak 28000, got $peakAfter")
        assertTrue(filter.currentState().lowDb < -17.0)

        filter.reset()
        assertEquals(DjEqGains.IDENTITY, filter.currentState())
    }

    @Test
    fun respectsDjEqBassSwapAndMixStyleSettings() {
        val plan =
            TransitionPlan(
                outgoingSongId = "a",
                incomingSongId = "b",
                type = TransitionType.BEATMATCH_EQ_SWAP,
                confidence = AnalysisConfidence.HIGH,
                outgoingCueMs = 170_000L,
                incomingCueMs = 0L,
                transitionDurationMs = 10_000L,
                eqBassSwapProgress = 0.5f,
            )
        // Disabling DJ EQ always returns identity across the transition.
        assertEquals(DualDeckEqState.IDENTITY, AutomixDjEqCurves.stateAt(plan, 0.2f, djEqEnabled = false))

        // Disabling bass swap leaves low-end flat while still shaping overlap headroom.
        val noBassSwap = AutomixDjEqCurves.stateAt(plan, 0.1f, djEqEnabled = true, bassSwapEnabled = false)
        assertEquals(0.0, noBassSwap.incoming.lowDb)
        assertEquals(0.0, noBassSwap.outgoing.lowDb)

        // Smooth style uses gentler low-cut than balanced style at transition entry.
        val balancedStart = AutomixDjEqCurves.stateAt(plan, 0.0f, mixStyle = AutomixMixStyle.BALANCED)
        val smoothStart = AutomixDjEqCurves.stateAt(plan, 0.0f, mixStyle = AutomixMixStyle.SMOOTH)
        assertTrue(smoothStart.incoming.lowDb > balancedStart.incoming.lowDb)
    }
}
