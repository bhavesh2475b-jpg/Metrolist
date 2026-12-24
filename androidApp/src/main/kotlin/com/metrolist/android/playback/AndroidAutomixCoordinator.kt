package com.metrolist.android.playback

import com.metrolist.shared.playback.automix.AutomixAnalysisCache
import com.metrolist.shared.playback.automix.AutomixAnalysisManager
import com.metrolist.shared.playback.automix.AutomixConfig
import com.metrolist.shared.playback.automix.AutomixDjEqCurves
import com.metrolist.shared.playback.automix.AutomixPcmProvider
import com.metrolist.shared.playback.automix.AutomixQueueLookahead
import com.metrolist.shared.playback.automix.AutomixStatus
import com.metrolist.shared.playback.automix.AutomixSyncController
import com.metrolist.shared.playback.automix.AutomixTransitionPlanner
import com.metrolist.shared.playback.automix.AutomixUiState
import com.metrolist.shared.playback.automix.BeatKeyPhraseAnalyzer
import com.metrolist.shared.playback.automix.DualDeckEqState
import com.metrolist.shared.playback.automix.LookaheadQueueSnapshot
import com.metrolist.shared.playback.automix.LookaheadRepeatMode
import com.metrolist.shared.playback.automix.TransitionCandidate
import com.metrolist.shared.playback.automix.TransitionPlan
import com.metrolist.shared.playback.automix.TransitionType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * End-to-end coordinator connecting Metrolist's Phase 1–3C Automix components
 * to the Android transition pipeline and Now Playing UI status.
 *
 * Guarantees:
 * - No-op when Automix is disabled, casting is active, or remote playback is locked.
 * - Never executes duplicate transitions for the same `(instanceId, incomingSongId)` pair.
 * - Respects live [AutomixConfig] changes (duration, mix style, BPM match, DJ EQ, bass swap, fallback).
 * - Always falls back safely to standard crossfade when enabled and analysis is unavailable.
 */
internal class AndroidAutomixCoordinator(
    private val scope: CoroutineScope,
    pcmProvider: AutomixPcmProvider,
    private val automixEnabled: () -> Boolean,
    private val isCasting: () -> Boolean = { false },
    private val isRemoteLocked: () -> Boolean = { false },
    private val configProvider: () -> AutomixConfig = { AutomixConfig(enabled = automixEnabled()) },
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

    private val _uiState = MutableStateFlow(AutomixUiState())
    val uiState: StateFlow<AutomixUiState> = _uiState.asStateFlow()

    @Volatile private var activeTransitionKey: Pair<Long, String>? = null
    @Volatile private var isMixing = false
    @Volatile private var mixingProgress = 0f
    @Volatile private var mixingTransitionType: TransitionType? = null
    @Volatile private var incomingTitle: String? = null
    @Volatile private var incomingArtist: String? = null
    @Volatile var lastMeasuredDriftMs: Long? = null
        private set

    private var candidateObserverJob: Job? = null

    fun start() {
        lookahead.startObserving()
        candidateObserverJob?.cancel()
        candidateObserverJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                lookahead.transitionCandidate.collect {
                    refreshUiState()
                }
            }
        refreshUiState()
    }

    fun stop() {
        candidateObserverJob?.cancel()
        candidateObserverJob = null
        lookahead.stopObserving()
        activeTransitionKey = null
        isMixing = false
        mixingProgress = 0f
        mixingTransitionType = null
        incomingTitle = null
        incomingArtist = null
        lastMeasuredDriftMs = null
        refreshUiState()
    }

    fun currentConfig(): AutomixConfig = configProvider()

    fun isAutomixActive(): Boolean = currentConfig().enabled && !isCasting() && !isRemoteLocked()

    fun updateIncomingMetadata(
        title: String?,
        artist: String?,
    ) {
        incomingTitle = title
        incomingArtist = artist
        refreshUiState()
    }

    fun updateMixingProgress(
        progress: Float,
        title: String? = incomingTitle,
        artist: String? = incomingArtist,
        transitionType: TransitionType? = mixingTransitionType,
    ) {
        isMixing = true
        mixingProgress = progress.coerceIn(0f, 1f)
        incomingTitle = title
        incomingArtist = artist
        mixingTransitionType = transitionType
        refreshUiState()
    }

    suspend fun onQueueChanged(snapshot: LookaheadQueueSnapshot) {
        if (!isAutomixActive()) {
            analysisManager.cancelAll()
            clearTransition()
            return
        }
        lookahead.onQueueUpdated(snapshot)
        refreshUiState()
    }

    /**
     * Re-evaluates the active [TransitionPlan] using live [AutomixConfig] settings
     * (duration, mix style, BPM matching) without requiring a full re-analysis.
     */
    suspend fun activePlanFor(
        outgoingSongId: String?,
        incomingSongId: String?,
    ): TransitionPlan? {
        if (!isAutomixActive() || outgoingSongId == null || incomingSongId == null) return null
        val candidate = transitionCandidate.value ?: return null
        if (candidate.outgoingSongId != outgoingSongId || candidate.incomingSongId != incomingSongId) return null
        val outAnalysis = cache.get(outgoingSongId)
        val inAnalysis = cache.get(incomingSongId)
        if (outAnalysis == null || inAnalysis == null) return candidate.plan
        val config = currentConfig()
        val dynamicPlanner =
            AutomixTransitionPlanner(
                defaultCrossfadeDurationMs = config.clampedDurationMs(),
                mixStyle = config.mixStyle,
                bpmMatchingEnabled = config.bpmMatchingEnabled,
            )
        return dynamicPlanner.plan(outAnalysis.toTrackAnalysis(), inAnalysis.toTrackAnalysis())
    }

    /**
     * Synchronous lookup returning the latest cached lookahead [TransitionPlan].
     */
    fun cachedPlanFor(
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
     * Falls back cleanly to standard crossfade triggering only when crossfade fallback
     * is permitted by [AutomixConfig.crossfadeFallbackEnabled] and [fallbackCrossfadeEnabled].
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

        val plan = cachedPlanFor(outgoingSongId, incomingSongId)
        val candidate = transitionCandidate.value
        if (plan != null && candidate?.isVerifiedPlan == true && plan.transitionDurationMs > 0L) {
            return AutomixSyncController.shouldBeginTransition(outgoingPositionMs, plan)
        }

        val config = currentConfig()
        val allowFallback =
            if (config.enabled) {
                config.crossfadeFallbackEnabled && fallbackCrossfadeEnabled
            } else {
                fallbackCrossfadeEnabled
            }
        if (!allowFallback || fallbackCrossfadeDurationMs <= 0L) return false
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
        isMixing = false
        mixingProgress = 0f
        mixingTransitionType = null
        lastMeasuredDriftMs = null
        refreshUiState()
    }

    fun isTransitionActive(): Boolean = activeTransitionKey != null

    fun incomingPlaybackSpeed(
        plan: TransitionPlan?,
        progress: Float,
        userSpeed: Float,
    ): Float {
        val config = currentConfig()
        return if (isAutomixActive() && config.bpmMatchingEnabled) {
            AutomixSyncController.incomingPlaybackSpeed(plan, progress, userSpeed)
        } else {
            userSpeed
        }
    }

    fun eqStateAt(
        plan: TransitionPlan?,
        progress: Float,
    ): DualDeckEqState {
        val config = currentConfig()
        return if (isAutomixActive()) {
            AutomixDjEqCurves.stateAt(
                plan = plan,
                progress = progress,
                mixStyle = config.mixStyle,
                djEqEnabled = config.djEqEnabled,
                bassSwapEnabled = config.bassSwapEnabled,
            )
        } else {
            DualDeckEqState.IDENTITY
        }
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

    fun refreshUiState() {
        val config = currentConfig()
        val candidate = transitionCandidate.value
        val status =
            when {
                !config.enabled -> AutomixStatus.DISABLED
                isCasting() || isRemoteLocked() -> AutomixStatus.BYPASSED
                isMixing -> AutomixStatus.MIXING
                candidate != null && candidate.isVerifiedPlan -> AutomixStatus.READY
                candidate != null && !candidate.isVerifiedPlan -> AutomixStatus.FALLBACK
                incomingTitle != null -> AutomixStatus.PREPARING
                else -> AutomixStatus.IDLE
            }
        _uiState.value =
            AutomixUiState(
                enabled = config.enabled,
                status = status,
                progress = if (isMixing) mixingProgress else 0f,
                incomingTitle = if (config.enabled) incomingTitle else null,
                incomingArtist = if (config.enabled) incomingArtist else null,
                transitionType = if (isMixing) mixingTransitionType else candidate?.plan?.type,
            )
    }
}
