package com.metrolist.android.playback

import com.metrolist.shared.playback.automix.AutomixAnalysisCache
import com.metrolist.shared.playback.automix.AutomixAnalysisManager
import com.metrolist.shared.playback.automix.AutomixDjEqCurves
import com.metrolist.shared.playback.automix.AutomixPcmProvider
import com.metrolist.shared.playback.automix.AutomixQueueLookahead
import com.metrolist.shared.playback.automix.AutomixSyncController
import com.metrolist.shared.playback.automix.AutomixTransitionPlanner
import com.metrolist.shared.playback.automix.BeatKeyPhraseAnalyzer
import com.metrolist.shared.playback.automix.DualDeckEqState
import com.metrolist.shared.playback.automix.LookaheadQueueSnapshot
import com.metrolist.shared.playback.automix.LookaheadRepeatMode
import com.metrolist.shared.playback.automix.TransitionCandidate
import com.metrolist.shared.playback.automix.TransitionPlan
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow

/**
 * End-to-end coordinator connecting Metrolist's Phase 1–3A Automix components
 * to the Android transition pipeline.
 *
 * Guarantees:
 * - No-op when [automixEnabled] is `false`, casting is active, or remote playback is locked.
 * - Never executes duplicate transitions for the same `(instanceId, incomingSongId)` pair.
 * - Always falls back cleanly to standard crossfade when analysis is unavailable or incomplete.
 * - Does not claim harmonic mixing (key detection) or phrase alignment (phrase detection)
 *   until those analyzers are implemented and tested.
 */
internal class AndroidAutomixCoordinator(
    scope: CoroutineScope,
    pcmProvider: AutomixPcmProvider,
    private val automixEnabled: () -> Boolean,
    private val isCasting: () -> Boolean = { false },
    private val isRemoteLocked: () -> Boolean = { false },
    val cache: AutomixAnalysisCache = AutomixAnalysisCache(),
    val planner: AutomixTransitionPlanner = AutomixTransitionPlanner(),
    analyzerDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val analysisManager =
        AutomixAnalysisManager(
            scope = scope,
            analyzer = BeatKeyPhraseAnalyzer(dispatcher = analyzerDispatcher),
            cache = cache,
            pcmProvider = pcmProvider,
            dispatcher = analyzerDispatcher,
        )

    val lookahead =
        AutomixQueueLookahead(
            scope = scope,
            analysisManager = analysisManager,
            planner = planner,
        )

    val transitionCandidate: StateFlow<TransitionCandidate?> = lookahead.transitionCandidate

    @Volatile private var activeTransitionKey: Pair<Long, String>? = null
    @Volatile var lastMeasuredDriftMs: Long? = null
        private set

    fun start() {
        lookahead.startObserving()
    }

    fun stop() {
        lookahead.stopObserving()
        activeTransitionKey = null
        lastMeasuredDriftMs = null
    }

    fun isAutomixActive(): Boolean = automixEnabled() && !isCasting() && !isRemoteLocked()

    suspend fun onQueueChanged(snapshot: LookaheadQueueSnapshot) {
        if (!isAutomixActive()) {
            analysisManager.cancelAll()
            clearTransition()
            return
        }
        lookahead.onQueueUpdated(snapshot)
    }

    /**
     * Returns the current [TransitionPlan] matching `(outgoingSongId, incomingSongId)`
     * only when Automix is active and not bypassed by casting/remote lock.
     */
    fun activePlanFor(
        outgoingSongId: String?,
        incomingSongId: String?,
    ): TransitionPlan? {
        if (!isAutomixActive() || outgoingSongId == null || incomingSongId == null) return null
        val candidate = transitionCandidate.value ?: return null
        if (candidate.outgoingSongId != outgoingSongId || candidate.incomingSongId != incomingSongId) return null
        return candidate.plan
    }

    /**
     * Resolves transition duration: uses the planned bar-aligned duration when Automix
     * has a verified plan, otherwise falls back to [fallbackDurationMs].
     */
    fun effectiveDurationMs(
        outgoingSongId: String?,
        incomingSongId: String?,
        fallbackDurationMs: Long,
    ): Long {
        val candidate = transitionCandidate.value
        val hasVerifiedPlan =
            isAutomixActive() &&
                candidate != null &&
                candidate.isVerifiedPlan &&
                candidate.outgoingSongId == outgoingSongId &&
                candidate.incomingSongId == incomingSongId &&
                candidate.plan.transitionDurationMs > 0L
        return if (hasVerifiedPlan) candidate.plan.transitionDurationMs else fallbackDurationMs
    }

    /**
     * Determines whether a transition should start using playout timestamps.
     * Falls back cleanly to standard crossfade triggering when Automix is disabled,
     * bypassed, or lacks a verified plan.
     */
    fun shouldStartTransition(
        outgoingSongId: String?,
        incomingSongId: String?,
        outgoingPositionMs: Long,
        outgoingDurationMs: Long,
        isPlaying: Boolean,
        isCrossfading: Boolean,
        isGapless: Boolean,
        repeatMode: LookaheadRepeatMode,
        stopAfterCurrentSong: Boolean,
        fallbackCrossfadeEnabled: Boolean,
        fallbackCrossfadeDurationMs: Long,
    ): Boolean {
        if (!isPlaying || isCrossfading || isGapless || stopAfterCurrentSong || outgoingDurationMs <= 0L) return false
        if (repeatMode == LookaheadRepeatMode.ONE || outgoingPositionMs <= 500L) return false

        val plan = activePlanFor(outgoingSongId, incomingSongId)
        val candidate = transitionCandidate.value
        if (plan != null && candidate?.isVerifiedPlan == true && plan.transitionDurationMs > 0L) {
            return AutomixSyncController.shouldBeginTransition(outgoingPositionMs, plan)
        }

        if (!fallbackCrossfadeEnabled || fallbackCrossfadeDurationMs <= 0L) return false
        val remainingMs = outgoingDurationMs - outgoingPositionMs
        return remainingMs in 1L..fallbackCrossfadeDurationMs
    }

    /**
     * Guards against duplicate transition execution for the same `(instanceId, incomingSongId)`.
     */
    @Synchronized
    fun tryBeginTransition(
        instanceId: Long,
        incomingSongId: String,
    ): Boolean {
        val key = instanceId to incomingSongId
        if (activeTransitionKey == key) return false
        activeTransitionKey = key
        lastMeasuredDriftMs = null
        return true
    }

    @Synchronized
    fun clearTransition() {
        activeTransitionKey = null
        lastMeasuredDriftMs = null
    }

    fun isTransitionActive(): Boolean = activeTransitionKey != null

    fun incomingPlaybackSpeed(
        plan: TransitionPlan?,
        progress: Float,
        userSpeed: Float,
    ): Float =
        if (isAutomixActive()) {
            AutomixSyncController.incomingPlaybackSpeed(plan, progress, userSpeed)
        } else {
            userSpeed
        }

    fun eqStateAt(
        plan: TransitionPlan?,
        progress: Float,
    ): DualDeckEqState =
        if (isAutomixActive()) {
            AutomixDjEqCurves.stateAt(plan, progress)
        } else {
            DualDeckEqState.IDENTITY
        }

    /**
     * Measures instantaneous beat-grid phase drift between independent AudioTracks
     * (diagnostic/telemetry helper; independent AudioTracks are not sample-locked).
     */
    suspend fun measurePhaseDriftMs(
        outgoingSongId: String,
        incomingSongId: String,
        outgoingPositionMs: Long,
        incomingPositionMs: Long,
        incomingTempoRatio: Float = 1f,
    ): Long? {
        val outGrid = cache.get(outgoingSongId)?.beatGrid?.toBeatGrid()
        val inGrid = cache.get(incomingSongId)?.beatGrid?.toBeatGrid()
        val drift =
            AutomixSyncController.phaseDriftMs(
                outgoingPositionMs = outgoingPositionMs,
                outgoingGrid = outGrid,
                incomingPositionMs = incomingPositionMs,
                incomingGrid = inGrid,
                incomingTempoRatio = incomingTempoRatio,
            )
        lastMeasuredDriftMs = drift
        return drift
    }
}
