package com.metrolist.android.playback

import android.util.Log
import com.metrolist.shared.playback.automix.AnalysisCoverage
import com.metrolist.shared.playback.automix.AnalysisRequest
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
 * 4. Returns `null` so [com.metrolist.shared.playback.automix.AutomixAnalysisManager] records `DEFERRED` safely.
 */
internal class AndroidAutomixPcmProvider(
    private val cachedFullPcm: suspend (trackId: String) -> AutomixPcmSource? = { null },
    private val decodedBufferPcm: suspend (trackId: String) -> AutomixPcmSource? = { null },
    private val partialWindowPcm: suspend (trackId: String, expectedDurationMs: Long) -> AutomixPcmSource? = { _, _ -> null },
    private val hasSabrCapture: (trackId: String) -> Boolean = { false },
    private val logger: (tag: String, message: String) -> Unit = { tag, msg ->
        try {
            Log.i(tag, msg)
        } catch (_: RuntimeException) {
            // Ignored in plain JVM unit tests where android.util.Log is unmocked.
        }
    },
) : AutomixPcmProvider {
    override suspend fun loadPcm(request: AnalysisRequest): AutomixPcmSource? {
        if (request.trackId.isBlank()) {
            logger("AUTOMIX_ANALYSIS", "skip reason=blank_track_id")
            return null
        }

        val cached =
            safeLoad { cachedFullPcm(request.trackId) }
                ?.takeIf { it.samples.isNotEmpty() && it.sampleRateHz > 0 && it.channelCount > 0 }
        if (cached != null) {
            logger(
                "AUTOMIX_ANALYSIS",
                "pcm_hit trackId=${request.trackId} tier=cached_full samples=${cached.samples.size} sr=${cached.sampleRateHz}",
            )
            return cached.copy(coverage = AnalysisCoverage.FULL_TRACK)
        }

        val decoded =
            safeLoad { decodedBufferPcm(request.trackId) }
                ?.takeIf { it.samples.isNotEmpty() && it.sampleRateHz > 0 && it.channelCount > 0 }
        if (decoded != null) {
            logger(
                "AUTOMIX_ANALYSIS",
                "pcm_hit trackId=${request.trackId} tier=decoded_buffer samples=${decoded.samples.size} sr=${decoded.sampleRateHz}",
            )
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
            logger(
                "AUTOMIX_ANALYSIS",
                "pcm_hit trackId=${request.trackId} tier=partial_window source=$label samples=${partial.samples.size} sr=${partial.sampleRateHz}",
            )
            return partial.copy(coverage = AnalysisCoverage.PARTIAL_WINDOW, sourceLabel = label)
        }

        logger(
            "AUTOMIX_ANALYSIS",
            "pcm_miss trackId=${request.trackId} expectedDurationMs=${request.expectedDurationMs} reason=no_local_pcm_source_wired",
        )
        return null
    }

    private suspend inline fun safeLoad(block: () -> AutomixPcmSource?): AutomixPcmSource? =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger("AUTOMIX_ANALYSIS", "pcm_error reason=${error::class.simpleName}:${error.message}")
            null
        }
}
