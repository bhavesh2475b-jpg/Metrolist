package com.metrolist.shared.playback.automix

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AutomixQueueLookaheadTest {
    @Test
    fun analyzesNextTrackAndPromotesVerifiedCandidate() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val pcm120 = generateClickTrack(120f, 22_050, durationSeconds = 10)
            val pcm124 = generateClickTrack(124f, 22_050, durationSeconds = 10)
            val manager =
                AutomixAnalysisManager(
                    scope = backgroundScope,
                    analyzer = BeatKeyPhraseAnalyzer(dispatcher = dispatcher),
                    pcmProvider = { request ->
                        val samples =
                            when (request.trackId) {
                                "a" -> pcm120
                                "b" -> pcm124
                                else -> null
                            }
                        samples?.let {
                            AutomixPcmSource(
                                samples = it,
                                sampleRateHz = 22_050,
                                channelCount = 1,
                                totalTrackDurationMs = 10_000L,
                                coverage = AnalysisCoverage.FULL_TRACK,
                                sourceLabel = "synthetic",
                            )
                        }
                    },
                    dispatcher = dispatcher,
                )

            val lookahead = AutomixQueueLookahead(backgroundScope, manager)
            lookahead.startObserving()

            lookahead.onQueueUpdated(
                LookaheadQueueSnapshot(
                    entries =
                        listOf(
                            LookaheadTrack(1L, "a", 10_000L),
                            LookaheadTrack(2L, "b", 10_000L),
                        ),
                    currentIndex = 0,
                    repeatMode = LookaheadRepeatMode.OFF,
                    shuffleEnabled = false,
                ),
            )
            advanceUntilIdle()
            testScheduler.runCurrent()

            val candidate = assertNotNull(lookahead.transitionCandidate.value)
            assertEquals("a", candidate.outgoingSongId)
            assertEquals("b", candidate.incomingSongId)
            val aEntry = manager.cache.get("a")
            val bEntry = manager.cache.get("b")
            assertTrue(
                candidate.isVerifiedPlan,
                "Expected verified plan, got candidate=$candidate, state=${manager.state.value}, " +
                    "a=${aEntry?.status}/${aEntry?.coverage}/${aEntry?.bpm}/${aEntry?.bpmConfidence}, " +
                    "b=${bEntry?.status}/${bEntry?.coverage}/${bEntry?.bpm}/${bEntry?.bpmConfidence}",
            )
            assertEquals(TransitionType.BEATMATCH_EQ_SWAP, candidate.plan.type)
            lookahead.stopObserving()
        }
    }

    @Test
    fun respectsRepeatOneStopAfterCurrentAndRepeatAllWrap() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val manager =
                AutomixAnalysisManager(
                    scope = backgroundScope,
                    analyzer = BeatKeyPhraseAnalyzer(dispatcher = dispatcher),
                    pcmProvider = { null },
                    dispatcher = dispatcher,
                )
            val lookahead = AutomixQueueLookahead(backgroundScope, manager)
            val tracks =
                listOf(
                    LookaheadTrack(1L, "a", 180_000L),
                    LookaheadTrack(2L, "b", 180_000L),
                )

            lookahead.onQueueUpdated(
                LookaheadQueueSnapshot(tracks, currentIndex = 0, repeatMode = LookaheadRepeatMode.ONE),
            )
            assertNull(lookahead.transitionCandidate.value)

            lookahead.onQueueUpdated(
                LookaheadQueueSnapshot(tracks, currentIndex = 0, repeatMode = LookaheadRepeatMode.OFF, stopAfterCurrentSong = true),
            )
            assertNull(lookahead.transitionCandidate.value)

            lookahead.onQueueUpdated(
                LookaheadQueueSnapshot(tracks, currentIndex = 1, repeatMode = LookaheadRepeatMode.ALL),
            )
            val wrapped = assertNotNull(lookahead.transitionCandidate.value)
            assertEquals("b", wrapped.outgoingSongId)
            assertEquals("a", wrapped.incomingSongId)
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
