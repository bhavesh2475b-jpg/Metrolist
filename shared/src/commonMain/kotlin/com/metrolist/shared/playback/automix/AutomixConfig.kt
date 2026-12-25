package com.metrolist.shared.playback.automix

import kotlinx.serialization.Serializable

/**
 * User-selectable mixing style mapped directly to planner duration scaling and
 * DJ EQ swap curves. Only styles with implemented audio behavior are exposed.
 */
@Serializable
enum class AutomixMixStyle {
    BALANCED,
    BEATMATCH,
    SMOOTH,
}

/**
 * Runtime status displayed in the Now Playing Automix indicator.
 * Distinct states ensure fallback crossfades are never misrepresented as beatmatched DJ mixes.
 */
enum class AutomixStatus {
    DISABLED,
    IDLE,
    ANALYZING_OUTGOING,
    ANALYZING_INCOMING,
    PREPARING_TRANSITION,
    DJ_TRANSITION_ACTIVE,
    FALLBACK_CROSSFADE_ACTIVE,
    ANALYSIS_UNAVAILABLE,
    TRANSITION_FAILED,
    BYPASSED,
}

/**
 * Live configuration snapshot consumed by [AutomixTransitionPlanner],
 * [AutomixDjEqCurves], and the Android Automix coordinator.
 */
data class AutomixConfig(
    val enabled: Boolean = false,
    val transitionDurationMs: Long = AutomixTransitionPlanner.DEFAULT_CROSSFADE_DURATION_MS,
    val mixStyle: AutomixMixStyle = AutomixMixStyle.BALANCED,
    val bpmMatchingEnabled: Boolean = true,
    val djEqEnabled: Boolean = true,
    val bassSwapEnabled: Boolean = true,
    val crossfadeFallbackEnabled: Boolean = true,
) {
    fun clampedDurationMs(): Long = transitionDurationMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)

    companion object {
        const val MIN_DURATION_MS = 2_000L
        const val MAX_DURATION_MS = 15_000L
    }
}

/**
 * Lightweight UI snapshot surfaced from the playback service to the Now Playing screen.
 */
data class AutomixUiState(
    val enabled: Boolean = false,
    val status: AutomixStatus = AutomixStatus.DISABLED,
    val progress: Float = 0f,
    val incomingTitle: String? = null,
    val incomingArtist: String? = null,
    val transitionType: TransitionType? = null,
)
