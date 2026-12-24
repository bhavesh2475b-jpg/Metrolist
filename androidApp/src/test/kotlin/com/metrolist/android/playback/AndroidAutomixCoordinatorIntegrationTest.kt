package com.metrolist.android.playback

import com.metrolist.shared.playback.automix.AnalysisCoverage
import com.metrolist.shared.playback.automix.AutomixPcmSource
import com.metrolist.shared.playback.automix.DualDeckEqState
import com.metrolist.shared.playback.automix.LookaheadQueueSnapshot
import com.metrolist.shared.playback.automix.LookaheadRepeatMode
import com.metrolist.shared.playback.automix.LookaheadTrack
import com.metrolist.shared.playback.automix.TransitionType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidAutomixCoordinatorIntegrationTest {
    private val pcm120 = generateClickTrack(120f, 22_050, durationSeconds = 12)
    private val pcm124 = generateClickTrack(124f, 22_050, durationSeconds = 12)

    @Test
    fun schedulesVerifiedTransitionAndDrivesEqAndTempoSync() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            var enabled = true
            var casting = false
            val coordinator =
                AndroidAutomixCoordinator(
                    scope = backgroundScope,
                    pcmProvider =
                        AndroidAutomixPcmProvider(
                            cachedFullPcm = { id ->
                                when (id) {
                                    "a" -> AutomixPcmSource(pcm120, 22_050, 1, 12_000L, AnalysisCoverage.FULL_TRACK, sourceLabel = "cache")
                                    "b" -> AutomixPcmSource(pcm124, 22_050, 1, 12_000L, AnalysisCoverage.FULL_TRACK, sourceLabel = "cache")
                                    else -> null
                                }
                            },
                        ),
                    automixEnabled = { enabled },
                    isCasting = { casting },
                    analyzerDispatcher = dispatcher,
                )

            coordinator.start()
            coordinator.onQueueChanged(
                LookaheadQueueSnapshot(
                    entries = listOf(LookaheadTrack(1L, "a", 12_000L), LookaheadTrack(2L, "b", 12_000L)),
                    currentIndex = 0,
                    repeatMode = LookaheadRepeatMode.OFF,
                ),
            )
            advanceUntilIdle()
            testScheduler.runCurrent()

            val plan = assertNotNullAndReturn(coordinator.activePlanFor("a", "b"))
            assertEquals(TransitionType.BEATMATCH_EQ_SWAP, plan.type)
            assertTrue(plan.transitionDurationMs > 0L)

            // Before cue point -> does not trigger; paused -> does not trigger; at cue point -> triggers.
            assertFalse(
                coordinator.shouldStartTransition(
                    "a", "b", outgoingPositionMs = (plan.outgoingCueMs - 100L).coerceAtLeast(501L), outgoingDurationMs = 12_000L,
                    isPlaying = true, isCrossfading = false, isGapless = false,
                    repeatMode = LookaheadRepeatMode.OFF, stopAfterCurrentSong = false,
                    fallbackCrossfadeEnabled = false, fallbackCrossfadeDurationMs = 0L,
                ),
            )
            assertFalse(
                coordinator.shouldStartTransition(
                    "a", "b", outgoingPositionMs = plan.outgoingCueMs, outgoingDurationMs = 12_000L,
                    isPlaying = false, isCrossfading = false, isGapless = false,
                    repeatMode = LookaheadRepeatMode.OFF, stopAfterCurrentSong = false,
                    fallbackCrossfadeEnabled = false, fallbackCrossfadeDurationMs = 0L,
                ),
            )
            assertTrue(
                coordinator.shouldStartTransition(
                    "a", "b", outgoingPositionMs = plan.outgoingCueMs, outgoingDurationMs = 12_000L,
                    isPlaying = true, isCrossfading = false, isGapless = false,
                    repeatMode = LookaheadRepeatMode.OFF, stopAfterCurrentSong = false,
                    fallbackCrossfadeEnabled = false, fallbackCrossfadeDurationMs = 0L,
                ),
            )

            // EQ automation applies bass cut on incoming start and gain compensation mid-transition.
            val eqStart = coordinator.eqStateAt(plan, 0f)
            val eqMid = coordinator.eqStateAt(plan, 0.5f)
            assertTrue(eqStart.incoming.lowDb <= -17.5)
            assertTrue(eqMid.outgoing.compensationDb < -2.5)

            // Incoming tempo sync matches ratio early and relaxes at tail.
            val speedEarly = coordinator.incomingPlaybackSpeed(plan, 0.25f, userSpeed = 1f)
            val speedEnd = coordinator.incomingPlaybackSpeed(plan, 1f, userSpeed = 1f)
            assertTrue(abs(speedEarly - plan.incomingTempoRatio!!) < 1e-3f)
            assertTrue(abs(speedEnd - 1f) < 1e-3f)

            // Phase drift measurement returns a finite value without claiming sample lock.
            assertNotNull(coordinator.measurePhaseDriftMs("a", "b", 4_000L, 1_000L, plan.incomingTempoRatio!!))

            // Duplicate transition guard + manual skip cleanup.
            assertTrue(coordinator.tryBeginTransition(10L, "b"))
            assertFalse(coordinator.tryBeginTransition(10L, "b"))
            coordinator.clearTransition()
            assertTrue(coordinator.tryBeginTransition(10L, "b"))

            // Casting bypass disables active plan & EQ.
            casting = true
            assertNull(coordinator.activePlanFor("a", "b"))
            assertEquals(DualDeckEqState.IDENTITY, coordinator.eqStateAt(plan, 0.5f))

            // Disabled Automix bypasses everything.
            casting = false
            enabled = false
            assertNull(coordinator.activePlanFor("a", "b"))
            assertEquals(DualDeckEqState.IDENTITY, coordinator.eqStateAt(plan, 0.5f))
            coordinator.stop()
        }
    }

    @Test
    fun fallsBackToStandardCrossfadeOnFailedStreamOrUnavailablePcmAndHandlesQueueChanges() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val coordinator =
                AndroidAutomixCoordinator(
                    scope = backgroundScope,
                    pcmProvider =
                        AndroidAutomixPcmProvider(
                            cachedFullPcm = { id ->
                                if (id == "fail") throw IllegalStateException("stream unavailable") else null
                            },
                        ),
                    automixEnabled = { true },
                    analyzerDispatcher = dispatcher,
                )

            coordinator.start()
            coordinator.onQueueChanged(
                LookaheadQueueSnapshot(
                    entries = listOf(LookaheadTrack(1L, "ok", 180_000L), LookaheadTrack(2L, "fail", 180_000L)),
                    currentIndex = 0,
                    repeatMode = LookaheadRepeatMode.OFF,
                ),
            )
            advanceUntilIdle()
            testScheduler.runCurrent()

            // No verified plan -> falls back to standard crossfade when enabled.
            assertTrue(
                coordinator.shouldStartTransition(
                    "ok", "fail", outgoingPositionMs = 175_000L, outgoingDurationMs = 180_000L,
                    isPlaying = true, isCrossfading = false, isGapless = false,
                    repeatMode = LookaheadRepeatMode.OFF, stopAfterCurrentSong = false,
                    fallbackCrossfadeEnabled = true, fallbackCrossfadeDurationMs = 10_000L,
                ),
            )
            // Gapless and REPEAT_MODE_ONE always block transitions.
            assertFalse(
                coordinator.shouldStartTransition(
                    "ok", "fail", outgoingPositionMs = 175_000L, outgoingDurationMs = 180_000L,
                    isPlaying = true, isCrossfading = false, isGapless = true,
                    repeatMode = LookaheadRepeatMode.OFF, stopAfterCurrentSong = false,
                    fallbackCrossfadeEnabled = true, fallbackCrossfadeDurationMs = 10_000L,
                ),
            )
            assertFalse(
                coordinator.shouldStartTransition(
                    "ok", "fail", outgoingPositionMs = 175_000L, outgoingDurationMs = 180_000L,
                    isPlaying = true, isCrossfading = false, isGapless = false,
                    repeatMode = LookaheadRepeatMode.ONE, stopAfterCurrentSong = false,
                    fallbackCrossfadeEnabled = true, fallbackCrossfadeDurationMs = 10_000L,
                ),
            )

            // Queue change swaps upcoming track and invalidates stale pair.
            coordinator.onQueueChanged(
                LookaheadQueueSnapshot(
                    entries = listOf(LookaheadTrack(1L, "ok", 180_000L), LookaheadTrack(3L, "new-next", 180_000L)),
                    currentIndex = 0,
                    repeatMode = LookaheadRepeatMode.OFF,
                ),
            )
            advanceUntilIdle()
            assertNull(coordinator.activePlanFor("ok", "fail"))
            coordinator.stop()
        }
    }

    @Test
    fun automixDisabledNeverSchedulesAnalysis() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            var loadCalls = 0
            val coordinator =
                AndroidAutomixCoordinator(
                    scope = backgroundScope,
                    pcmProvider =
                        AndroidAutomixPcmProvider(
                            cachedFullPcm = {
                                loadCalls++
                                AutomixPcmSource(pcm120, 22_050, 1, 12_000L, AnalysisCoverage.FULL_TRACK, sourceLabel = "cache")
                            },
                        ),
                    automixEnabled = { false },
                    analyzerDispatcher = dispatcher,
                )

            coordinator.start()
            coordinator.onQueueChanged(
                LookaheadQueueSnapshot(
                    entries = listOf(LookaheadTrack(1L, "a", 12_000L), LookaheadTrack(2L, "b", 12_000L)),
                    currentIndex = 0,
                ),
            )
            advanceUntilIdle()
            assertEquals(0, loadCalls)
            assertNull(coordinator.activePlanFor("a", "b"))
            coordinator.stop()
        }
    }

    private fun <T> assertNotNullAndReturn(value: T?): T {
        assertNotNull(value)
        return value!!
    }

    private fun generateClickTrack(
        bpm: Float,
        sampleRateHz: Int,
        durationSeconds: Int,
    ): ShortArray {
        val totalFrames = sampleRateHz * durationSeconds
        val beatIntervalSamples = (sampleRateHz * 60.0 / bpm).toInt()
        val clickLength = (sampleRateHz * 0.08).toInt()
        val output = ShortArray(totalFrames)
        var beatIndex = 0
        var startFrame = beatIntervalSamples / 2
        while (startFrame < totalFrames) {
            val isDownbeat = beatIndex % 4 == 0
            val freq = if (isDownbeat) 95.0 else 180.0
            val amplitude = if (isDownbeat) 0.9 else 0.55
            val endFrame = (startFrame + clickLength).coerceAtMost(totalFrames)
            for (f in startFrame until endFrame) {
                val t = (f - startFrame).toDouble() / sampleRateHz
                output[f] =
                    (sin(2.0 * PI * freq * t) * exp(-t * 45.0) * amplitude * Short.MAX_VALUE)
                        .toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
            }
            startFrame += beatIntervalSamples
            beatIndex++
        }
        return output
    }
}
