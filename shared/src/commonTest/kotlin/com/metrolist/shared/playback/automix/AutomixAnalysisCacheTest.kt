package com.metrolist.shared.playback.automix

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutomixAnalysisCacheTest {
    @Test
    fun cacheHitMissAndVerifiedLookup() =
        runTest {
            val cache = AutomixAnalysisCache(maxEntries = 4)
            assertNull(cache.get("missing"))
            assertNull(cache.getVerified("missing"))

            val verified = completeEntry("song-1", bpm = 120f)
            cache.put(verified)

            assertEquals(verified, cache.get("song-1"))
            assertEquals(verified, cache.getVerified("song-1"))
            assertTrue(verified.isVerified())
        }

    @Test
    fun invalidatesIncompatibleAnalysisVersionOnGet() =
        runTest {
            val cache = AutomixAnalysisCache(currentVersion = 2)
            val stale = completeEntry("old-song", bpm = 124f, version = 1)
            cache.put(stale)

            assertNull(cache.get("old-song"))
            assertNull(cache.getVerified("old-song"))
            assertEquals(0, cache.size())
        }

    @Test
    fun partialIncompleteDeferredAndFailedEntriesAreNeverVerified() =
        runTest {
            val cache = AutomixAnalysisCache()

            val partial =
                completeEntry("partial", bpm = 120f).copy(
                    status = AnalysisStatus.PARTIAL,
                    coverage = AnalysisCoverage.PARTIAL_WINDOW,
                    analyzedRangeStartMs = 0L,
                    analyzedRangeEndMs = 30_000L,
                )
            val incomplete =
                completeEntry("incomplete", bpm = 120f).copy(
                    status = AnalysisStatus.INCOMPLETE,
                    bpmConfidence = AnalysisConfidence.LOW,
                )
            val deferred =
                CachedTrackAnalysis.unavailable(
                    trackId = "deferred",
                    status = AnalysisStatus.DEFERRED,
                    durationMs = 180_000L,
                    reason = "no_local_pcm_available",
                )
            val failed =
                CachedTrackAnalysis.unavailable(
                    trackId = "failed",
                    status = AnalysisStatus.FAILED,
                    durationMs = 180_000L,
                    reason = "decode_error",
                )

            listOf(partial, incomplete, deferred, failed).forEach { cache.put(it) }

            for (id in listOf("partial", "incomplete", "deferred", "failed")) {
                assertNotNull(cache.get(id), "Expected raw entry present for $id")
                assertNull(cache.getVerified(id), "Expected $id NOT to be treated as verified")
                assertFalse(cache.get(id)!!.isVerified())
            }
        }

    @Test
    fun lruEvictionAndSerializationRoundTripPreserveConsistency() =
        runTest {
            var persisted: String? = null
            val storage =
                object : AutomixAnalysisCacheStorage {
                    override suspend fun load(): String? = persisted

                    override suspend fun save(serializedJson: String) {
                        persisted = serializedJson
                    }
                }
            val cache = AutomixAnalysisCache(maxEntries = 2, currentVersion = 1, storage = storage)
            cache.put(completeEntry("a", bpm = 100f))
            cache.put(completeEntry("b", bpm = 110f))
            // Touch "a" so "b" becomes least-recently-used.
            assertNotNull(cache.get("a"))
            cache.put(completeEntry("c", bpm = 120f))

            assertEquals(2, cache.size())
            assertNull(cache.get("b"))
            assertNotNull(cache.get("a"))
            assertNotNull(cache.get("c"))
            assertNotNull(persisted)

            val restored = AutomixAnalysisCache(maxEntries = 4, currentVersion = 1, storage = storage)
            assertEquals(2, restored.hydrateFromStorage())
            assertNotNull(restored.getVerified("a"))
            assertNotNull(restored.getVerified("c"))

            // Malformed payload is rejected without corrupting existing cache.
            assertEquals(0, restored.restore("{not valid json"))
            assertEquals(2, restored.size())

            // Incompatible version entries inside JSON are skipped.
            val staleJson =
                """[{"trackId":"stale","analysisVersion":99,"status":"COMPLETE","coverage":"FULL_TRACK","durationMs":180000,"sampleRateHz":44100}]"""
            assertEquals(0, restored.restore(staleJson))
            assertNull(restored.get("stale"))
        }

    private fun completeEntry(
        trackId: String,
        bpm: Float,
        version: Int = AUTOMIX_ANALYSIS_VERSION,
    ): CachedTrackAnalysis =
        CachedTrackAnalysis(
            trackId = trackId,
            analysisVersion = version,
            status = AnalysisStatus.COMPLETE,
            coverage = AnalysisCoverage.FULL_TRACK,
            durationMs = 180_000L,
            sampleRateHz = 22_050,
            bpm = bpm,
            bpmConfidence = AnalysisConfidence.HIGH,
            beatGrid =
                CachedBeatGrid(
                    bpm = bpm,
                    beatsPerBar = 4,
                    firstDownbeatMs = 0L,
                    beats =
                        listOf(
                            CachedBeatPosition(0L, 0, true, 0.95f),
                            CachedBeatPosition(500L, 1, false, 0.8f),
                        ),
                    confidence = AnalysisConfidence.HIGH,
                    confidenceScore = 0.9f,
                ),
            averageRms = 0.25f,
            energyContour = listOf(0.2f, 0.3f),
            energyWindowMs = 500L,
            sourceLabel = "synthetic_fixture",
        )
}
