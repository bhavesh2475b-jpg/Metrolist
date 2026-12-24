package com.metrolist.android.playback

import com.metrolist.shared.playback.automix.AnalysisCoverage
import com.metrolist.shared.playback.automix.AnalysisRequest
import com.metrolist.shared.playback.automix.AutomixAnalysisManager
import com.metrolist.shared.playback.automix.AutomixPcmProvider
import com.metrolist.shared.playback.automix.AutomixPcmSource
import kotlinx.coroutines.CancellationException

/**
 * Android-safe [AutomixPcmProvider] that never interferes with active playback and never
 * performs network downloads for analysis.
 *
 * Resolution priority:
 * 1. Existing cached full-track PCM.
 * 2. Existing decoded audio buffer snapshots (if accessible).
 * 3. Partial-window PCM when complete audio is unavailable.
 * 4. Returns `null` so [AutomixAnalysisManager] records `DEFERRED` safely.
 */
internal class AndroidAutomixPcmProvider(
    private val cachedFullPcm: suspend (trackId: String) -> AutomixPcmSource? = { null },
    private val decodedBufferPcm: suspend (trackId: String) -> AutomixPcmSource? = { null },
    private val partialWindowPcm: suspend (trackId: String, expectedDurationMs: Long) -> AutomixPcmSource? = { _, _ -> null },
    private val hasSabrCapture: (trackId: String) -> Boolean = { false },
) : AutomixPcmProvider {
    override suspend fun loadPcm(request: AnalysisRequest): AutomixPcmSource? {
        if (request.trackId.isBlank()) return null

        val cached =
            safeLoad { cachedFullPcm(request.trackId) }
                ?.takeIf { it.samples.isNotEmpty() && it.sampleRateHz > 0 && it.channelCount > 0 }
        if (cached != null) {
            return cached.copy(coverage = AnalysisCoverage.FULL_TRACK)
        }

        val decoded =
            safeLoad { decodedBufferPcm(request.trackId) }
                ?.takeIf { it.samples.isNotEmpty() && it.sampleRateHz > 0 && it.channelCount > 0 }
        if (decoded != null) {
            return decoded
        }

        // Only attempt a bounded partial-window probe if explicitly supplied by the caller
        // (or when a local SABR capture already exists); never trigger remote fetches.
        val partial =
            safeLoad { partialWindowPcm(request.trackId, request.expectedDurationMs) }
                ?.takeIf { it.samples.isNotEmpty() && it.sampleRateHz > 0 && it.channelCount > 0 }
        if (partial != null) {
            val label =
                if (hasSabrCapture(request.trackId) && partial.sourceLabel == "unknown") {
                    "sabr_capture_partial"
                } else {
                    partial.sourceLabel
                }
            return partial.copy(coverage = AnalysisCoverage.PARTIAL_WINDOW, sourceLabel = label)
        }

        return null
    }

    private suspend inline fun safeLoad(block: () -> AutomixPcmSource?): AutomixPcmSource? =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
}
