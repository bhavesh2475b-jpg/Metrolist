package com.metrolist.android.playback

import com.metrolist.shared.playback.automix.AnalysisCoverage
import com.metrolist.shared.playback.automix.AnalysisRequest
import com.metrolist.shared.playback.automix.AutomixPcmSource
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AndroidAutomixPcmProviderTest {
    private val samplePcm = ShortArray(1024) { 100 }

    @Test
    fun prioritizesCachedFullPcmOverDecodedAndPartial() =
        runTest {
            val provider =
                AndroidAutomixPcmProvider(
                    cachedFullPcm = {
                        AutomixPcmSource(samplePcm, 22_050, 1, 180_000L, AnalysisCoverage.FULL_TRACK, sourceLabel = "cache")
                    },
                    decodedBufferPcm = {
                        AutomixPcmSource(samplePcm, 22_050, 1, 180_000L, AnalysisCoverage.FULL_TRACK, sourceLabel = "decoded")
                    },
                    partialWindowPcm = { _, _ ->
                        AutomixPcmSource(samplePcm, 22_050, 1, 180_000L, AnalysisCoverage.PARTIAL_WINDOW, sourceLabel = "partial")
                    },
                )

            val result = provider.loadPcm(AnalysisRequest("song-1", 180_000L))
            assertNotNull(result)
            assertEquals("cache", result!!.sourceLabel)
            assertEquals(AnalysisCoverage.FULL_TRACK, result.coverage)
        }

    @Test
    fun fallsBackToPartialWindowAndThenDeferredNullWithoutThrowing() =
        runTest {
            val partialProvider =
                AndroidAutomixPcmProvider(
                    cachedFullPcm = { throw IllegalStateException("disk busy") },
                    decodedBufferPcm = { null },
                    partialWindowPcm = { _, _ ->
                        AutomixPcmSource(samplePcm, 22_050, 1, 180_000L, AnalysisCoverage.PARTIAL_WINDOW, sourceLabel = "unknown")
                    },
                    hasSabrCapture = { true },
                )

            val partial = partialProvider.loadPcm(AnalysisRequest("song-2", 180_000L))
            assertNotNull(partial)
            assertEquals(AnalysisCoverage.PARTIAL_WINDOW, partial!!.coverage)
            assertEquals("sabr_capture_partial", partial.sourceLabel)

            val emptyProvider = AndroidAutomixPcmProvider()
            assertNull(emptyProvider.loadPcm(AnalysisRequest("song-3", 180_000L)))
        }
}
