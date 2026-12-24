package com.metrolist.shared.playback.automix

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AutomixAnalysisManagerTest {
    @Test
    fun deduplicatesConcurrentRequestsForSameTrack() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var loadCalls = 0
            val clickPcm = generateClickTrack(120f, 22_050, durationSeconds = 10)
            val manager =
                AutomixAnalysisManager(
                    scope = backgroundScope,
                    analyzer = BeatKeyPhraseAnalyzer(dispatcher = dispatcher),
                    pcmProvider = { request ->
                        loadCalls++
                        delay(50)
                        AutomixPcmSource(
                            samples = clickPcm,
                            sampleRateHz = 22_050,
                            channelCount = 1,
                            totalTrackDurationMs = 10_000L,
                            coverage = AnalysisCoverage.FULL_TRACK,
                            sourceLabel = "synthetic",
                        )
                    },
                    maxConcurrentJobs = 2,
                    dispatcher = dispatcher,
                )

            val results =
                listOf(
                    async { manager.analyzeAndAwait(AnalysisRequest("same-track", 10_000L)) },
                    async { manager.analyzeAndAwait(AnalysisRequest("same-track", 10_000L)) },
                    async { manager.analyzeAndAwait(AnalysisRequest("same-track", 10_000L)) },
                ).awaitAll()

            assertEquals(1, loadCalls, "Expected duplicate concurrent requests to share one analysis job")
            results.forEach { result ->
                assertEquals(AnalysisStatus.COMPLETE, result.status)
                assertTrue(result.isVerified())
                assertNotNull(result.bpm)
                assertTrue(abs(result.bpm - 120f) <= 1.5f)
            }
        }

    @Test
    fun enforcesMaxConcurrentJobLimit() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var active = 0
            var maxObserved = 0
            val clickPcm = generateClickTrack(120f, 22_050, durationSeconds = 8)

            val manager =
                AutomixAnalysisManager(
                    scope = backgroundScope,
                    analyzer = BeatKeyPhraseAnalyzer(dispatcher = dispatcher),
                    pcmProvider = {
                        val nowActive = ++active
                        if (nowActive > maxObserved) maxObserved = nowActive
                        delay(40)
                        active--
                        AutomixPcmSource(
                            samples = clickPcm,
                            sampleRateHz = 22_050,
                            channelCount = 1,
                            totalTrackDurationMs = 8_000L,
                            coverage = AnalysisCoverage.FULL_TRACK,
                            sourceLabel = "synthetic",
                        )
                    },
                    maxConcurrentJobs = 2,
                    dispatcher = dispatcher,
                )

            val results =
                (1..5)
                    .map { index ->
                        async { manager.analyzeAndAwait(AnalysisRequest("track-$index", 8_000L)) }
                    }.awaitAll()

            assertTrue(maxObserved <= 2, "Expected max concurrency <= 2, observed $maxObserved")
            assertEquals(5, results.count { it.status == AnalysisStatus.COMPLETE })
        }

    @Test
    fun handlesDeferredFailedIncompleteAndPartialAnalysisGracefully() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val clickPcm = generateClickTrack(120f, 22_050, durationSeconds = 10)
            val manager =
                AutomixAnalysisManager(
                    scope = backgroundScope,
                    analyzer = BeatKeyPhraseAnalyzer(dispatcher = dispatcher),
                    pcmProvider = { request ->
                        when (request.trackId) {
                            "deferred" -> null
                            "failed" -> throw IllegalStateException("corrupt stream header")
                            "silence" ->
                                AutomixPcmSource(
                                    samples = ShortArray(22_050 * 4),
                                    sampleRateHz = 22_050,
                                    channelCount = 1,
                                    totalTrackDurationMs = 4_000L,
                                    coverage = AnalysisCoverage.FULL_TRACK,
                                    sourceLabel = "silence",
                                )

                            "partial" ->
                                AutomixPcmSource(
                                    samples = clickPcm,
                                    sampleRateHz = 22_050,
                                    channelCount = 1,
                                    totalTrackDurationMs = 180_000L,
                                    coverage = AnalysisCoverage.PARTIAL_WINDOW,
                                    rangeStartMs = 0L,
                                    rangeEndMs = 10_000L,
                                    sourceLabel = "intro_window",
                                )

                            else -> null
                        }
                    },
                    dispatcher = dispatcher,
                )

            val deferred = manager.analyzeAndAwait(AnalysisRequest("deferred", 180_000L))
            assertEquals(AnalysisStatus.DEFERRED, deferred.status)
            assertEquals(AnalysisCoverage.NONE, deferred.coverage)
            assertNull(manager.cache.getVerified("deferred"))

            val failed = manager.analyzeAndAwait(AnalysisRequest("failed", 180_000L))
            assertEquals(AnalysisStatus.FAILED, failed.status)
            assertEquals("corrupt stream header", failed.errorReason)
            assertNull(manager.cache.getVerified("failed"))

            val incomplete = manager.analyzeAndAwait(AnalysisRequest("silence", 4_000L))
            assertEquals(AnalysisStatus.INCOMPLETE, incomplete.status)
            assertFalse(incomplete.isVerified())
            assertNull(manager.cache.getVerified("silence"))

            val partial = manager.analyzeAndAwait(AnalysisRequest("partial", 180_000L))
            assertEquals(AnalysisStatus.PARTIAL, partial.status)
            assertEquals(AnalysisCoverage.PARTIAL_WINDOW, partial.coverage)
            assertFalse(partial.isVerified())
            assertNull(manager.cache.getVerified("partial"))
        }

    @Test
    fun cancelsObsoleteJobsCleanly() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val manager =
                AutomixAnalysisManager(
                    scope = backgroundScope,
                    analyzer = BeatKeyPhraseAnalyzer(dispatcher = dispatcher),
                    pcmProvider = {
                        delay(5_000)
                        null
                    },
                    maxConcurrentJobs = 1,
                    dispatcher = dispatcher,
                )

            manager.enqueue(
                requests =
                    listOf(
                        AnalysisRequest("keep", 180_000L),
                        AnalysisRequest("drop-1", 180_000L),
                        AnalysisRequest("drop-2", 180_000L),
                    ),
                priorityTrackId = "keep",
            )
            testScheduler.runCurrent()

            manager.cancelObsolete(retainTrackIds = setOf("keep"))
            testScheduler.runCurrent()

            assertTrue(manager.state.value.cancelledCount >= 2)
            assertNull(manager.cache.get("drop-1"))
            assertNull(manager.cache.get("drop-2"))
            manager.cancelAll()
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
