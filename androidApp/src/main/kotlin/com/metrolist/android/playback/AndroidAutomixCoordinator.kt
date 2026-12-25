package com.metrolist.android.playback

import android.util.Log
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
 * End-to-end coordinator connecting Metrolist's Phase 1–4B Automix components
 * to the Android transition pipeline and Now Playing UI status.
 *
 * Guarantees:
 * - No-op when Automix is disabled, casting is active, or remote playback is locked.
 * - Never executes duplicate transitions for the same `(instanceId, incomingSongId)` pair.
 * - Respects live [AutomixConfig] changes without restarting playback.
 * - Clearly distinguishes verified `BEATMATCH_EQ_SWAP` DJ transitions from `FALLBACK_CROSSFADE`.
 * - Triggers audible fallback crossfade whenever Automix is enabled and `crossfadeFallbackEnabled`
 *   is true, without requiring the separate normal Crossfade switch to also be enabled.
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
    private val logger: (tag: String, message: String) -> Unit = { tag, msg ->
        try {
            Log.i(tag, msg)
        } catch (_: RuntimeException) {
            // Ignored in plain JVM unit tests.
        }
    },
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
    @Volatile private var isVerifiedMix = false
    @Volatile private var transitionFailed = false
    @Volatile private var mixingProgress = 0f
    @Volatile private var mixingTransitionType: TransitionType? = null
    @Volatile private var incomingTitle: String? = null
    @Volatile private var incomingArtist: String? = null
    @Volatile private var lastLoggedStatus: AutomixStatus? = null
    @Volatile private var lastLoggedCandidateKey: String? = null
    @Volatile private var lastLoggedConfig: AutomixConfig? = null
    @Volatile var lastMeasuredDriftMs: Long? = null
        private set

    private var candidateObserverJob: Job? = null

    fun start() {
        val config = currentConfig()
        logger("AUTOMIX_COORDINATOR", "pcm_capture_started active=${isAutomixActive()} casting=${isCasting()} remoteLocked=${isRemoteLocked()}")
        logConfigIfChanged(config, "coordinator_start")
        lookahead.startObserving()
        candidateObserverJob?.cancel()
        candidateObserverJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                lookahead.transitionCandidate.collect { candidate ->
                    if (candidate != null) {
                        val key = "${candidate.outgoingSongId}->${candidate.incomingSongId}:${candidate.isVerifiedPlan}:${candidate.plan.type}"
                        if (key != lastLoggedCandidateKey) {
                            lastLoggedCandidateKey = key
                            val event =
                                if (candidate.isVerifiedPlan && candidate.plan.type == TransitionType.BEATMATCH_EQ_SWAP) {
                                    "transition_plan_created"
                                } else {
                                    "fallback_plan_created"
                                }
                            logger(
                                "AUTOMIX_PLANNER",
                                "$event out=${candidate.outgoingSongId} in=${candidate.incomingSongId} " +
                                    "verified=${candidate.isVerifiedPlan} type=${candidate.plan.type} " +
                                    "conf=${candidate.plan.confidence} cueOutMs=${candidate.plan.outgoingCueMs} " +
                                    "cueInMs=${candidate.plan.incomingCueMs} durMs=${candidate.plan.transitionDurationMs} " +
                                    "ratio=${candidate.plan.incomingTempoRatio} reason=${candidate.plan.fallbackReason}",
                            )
                        }
                    }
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
        isVerifiedMix = false
        transitionFailed = false
        mixingProgress = 0f
        mixingTransitionType = null
        incomingTitle = null
        incomingArtist = null
        lastLoggedCandidateKey = null
        lastMeasuredDriftMs = null
        refreshUiState()
    }

    fun currentConfig(): AutomixConfig = configProvider()

    fun isAutomixActive(): Boolean = currentConfig().enabled && !isCasting() && !isRemoteLocked()

    fun logConfigIfChanged(
        config: AutomixConfig,
        source: String,
    ) {
        if (config != lastLoggedConfig) {
            lastLoggedConfig = config
            logger(
                "AUTOMIX_SETTINGS",
                "source=$source enabled=${config.enabled} durMs=${config.clampedDurationMs()} " +
                    "style=${config.mixStyle} bpmMatch=${config.bpmMatchingEnabled} " +
                    "djEq=${config.djEqEnabled} bassSwap=${config.bassSwapEnabled} " +
                    "fallback=${config.crossfadeFallbackEnabled}",
            )
        }
    }

    fun updateIncomingMetadata(
        title: String?,
        artist: String?,
    ) {
        incomingTitle = title
        incomingArtist = artist
        refreshUiState()
    }

    fun markTransitionFailed(reason: String) {
        logger("AUTOMIX_TRANSITION", "transition_aborted reason=$reason")
        activeTransitionKey = null
        isMixing = false
        isVerifiedMix = false
        transitionFailed = true
        mixingProgress = 0f
        mixingTransitionType = null
        lastMeasuredDriftMs = null
        refreshUiState()
    }

    fun updateMixingProgress(
        progress: Float,
        title: String? = incomingTitle,
        artist: String? = incomingArtist,
        transitionType: TransitionType? = mixingTransitionType,
        verifiedDjTransition: Boolean = isVerifiedMix,
    ) {
        if (!isAutomixActive()) return
        isMixing = true
        isVerifiedMix = verifiedDjTransition && transitionType == TransitionType.BEATMATCH_EQ_SWAP
        transitionFailed = false
        mixingProgress = progress.coerceIn(0f, 1f)
        incomingTitle = title
        incomingArtist = artist
        mixingTransitionType = transitionType
        refreshUiState()
    }

    suspend fun onQueueChanged(snapshot: LookaheadQueueSnapshot) {
        val config = currentConfig()
        logConfigIfChanged(config, "queue_changed")
        val currentId = snapshot.currentTrack?.songId
        val nextId = snapshot.nextTrack?.songId
        if (!isAutomixActive()) {
            logger(
                "AUTOMIX_QUEUE",
                "ignored reason=${if (!config.enabled) "automix_disabled" else if (isCasting()) "casting" else "remote_locked"} " +
                    "size=${snapshot.entries.size} current=$currentId next=$nextId",
            )
            analysisManager.cancelAll()
            clearTransition()
            return
        }
        transitionFailed = false
        logger(
            "AUTOMIX_QUEUE",
            "lookahead_update size=${snapshot.entries.size} idx=${snapshot.currentIndex} " +
                "current=$currentId next=$nextId repeat=${snapshot.repeatMode} " +
                "shuffle=${snapshot.shuffleEnabled} stopAfter=${snapshot.stopAfterCurrentSong}",
        )
        if (nextId != null) {
            logger("AUTOMIX_ANALYSIS", "incoming_analysis_started trackId=$nextId")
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

    fun isVerifiedPlanFor(
        outgoingSongId: String?,
        incomingSongId: String?,
    ): Boolean {
        val candidate = transitionCandidate.value ?: return false
        return isAutomixActive() &&
            candidate.isVerifiedPlan &&
            candidate.outgoingSongId == outgoingSongId &&
            candidate.incomingSongId == incomingSongId &&
            candidate.plan.type == TransitionType.BEATMATCH_EQ_SWAP
    }

    /**
     * Resolves transition duration: uses the planned bar-aligned duration when Automix
     * has a verified plan, otherwise uses Automix's configured duration when enabled,
     * falling back to [fallbackDurationMs] only when Automix is disabled.
     */
    fun effectiveDurationMs(
        outgoingSongId: String?,
        incomingSongId: String?,
        fallbackDurationMs: Long,
    ): Long {
        val candidate = transitionCandidate.value
        val config = currentConfig()
        val hasVerifiedPlan =
            isAutomixActive() &&
                candidate != null &&
                candidate.isVerifiedPlan &&
                candidate.outgoingSongId == outgoingSongId &&
                candidate.incomingSongId == incomingSongId &&
                candidate.plan.transitionDurationMs > 0L
        return when {
            hasVerifiedPlan -> candidate.plan.transitionDurationMs
            isAutomixActive() && config.crossfadeFallbackEnabled -> config.clampedDurationMs()
            else -> fallbackDurationMs
        }
    }

    /**
     * Determines whether a transition should start using playout timestamps.
     *
     * When Automix is enabled and no verified beat-grid plan is available, fallback
     * uses [AutomixConfig.crossfadeFallbackEnabled] and [AutomixConfig.clampedDurationMs]
     * (without requiring the separate normal Crossfade switch to also be enabled).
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
            val trigger = AutomixSyncController.shouldBeginTransition(outgoingPositionMs, plan)
            if (trigger) {
                logger(
                    "AUTOMIX_TRANSITION",
                    "transition_plan_created trigger=verified out=$outgoingSongId in=$incomingSongId posMs=$outgoingPositionMs " +
                        "durMs=$outgoingDurationMs cueOutMs=${plan.outgoingCueMs} type=${plan.type}",
                )
            }
            return trigger
        }

        val config = currentConfig()
        val allowFallback: Boolean
        val effectiveFallbackDurationMs: Long
        if (config.enabled) {
            allowFallback = config.crossfadeFallbackEnabled
            effectiveFallbackDurationMs =
                if (fallbackCrossfadeDurationMs > 0L) {
                    fallbackCrossfadeDurationMs.coerceAtMost(outgoingDurationMs)
                } else {
                    config.clampedDurationMs().coerceAtMost(outgoingDurationMs)
                }
        } else {
            allowFallback = fallbackCrossfadeEnabled
            effectiveFallbackDurationMs = fallbackCrossfadeDurationMs
        }
        if (!allowFallback || effectiveFallbackDurationMs <= 0L) return false
        val remainingMs = outgoingDurationMs - outgoingPositionMs
        val trigger = remainingMs in 1L..effectiveFallbackDurationMs
        if (trigger) {
            logger(
                "AUTOMIX_TRANSITION",
                "fallback_plan_created trigger=fallback out=$outgoingSongId in=$incomingSongId posMs=$outgoingPositionMs " +
                    "durMs=$outgoingDurationMs remainingMs=$remainingMs fallbackDurMs=$effectiveFallbackDurationMs " +
                    "reason=${if (plan == null) "no_plan" else "plan_unverified"}",
            )
        }
        return trigger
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
        if (activeTransitionKey == key) {
            logger("AUTOMIX_TRANSITION", "transition_aborted reason=duplicate_guard instanceId=$instanceId in=$incomingSongId")
            return false
        }
        activeTransitionKey = key
        transitionFailed = false
        lastMeasuredDriftMs = null
        logger("AUTOMIX_TRANSITION", "incoming_player_prepared instanceId=$instanceId in=$incomingSongId")
        return true
    }

    @Synchronized
    fun clearTransition(completed: Boolean = false) {
        if (activeTransitionKey != null || isMixing) {
            logger(
                "AUTOMIX_TRANSITION",
                "${if (completed) "transition_completed" else "transition_aborted"} activeKey=$activeTransitionKey wasMixing=$isMixing",
            )
        }
        activeTransitionKey = null
        isMixing = false
        isVerifiedMix = false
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
                transitionFailed -> AutomixStatus.TRANSITION_FAILED
                isMixing && isVerifiedMix -> AutomixStatus.DJ_TRANSITION_ACTIVE
                isMixing -> AutomixStatus.FALLBACK_CROSSFADE_ACTIVE
                candidate != null && candidate.isVerifiedPlan && candidate.plan.type == TransitionType.BEATMATCH_EQ_SWAP ->
                    AutomixStatus.PREPARING_TRANSITION
                candidate != null && !candidate.isVerifiedPlan && candidate.incomingStatus != null ->
                    AutomixStatus.ANALYSIS_UNAVAILABLE
                candidate != null && candidate.outgoingStatus == null && incomingTitle != null ->
                    AutomixStatus.ANALYZING_OUTGOING
                incomingTitle != null -> AutomixStatus.ANALYZING_INCOMING
                else -> AutomixStatus.IDLE
            }
        if (status != lastLoggedStatus) {
            lastLoggedStatus = status
            logger(
                "AUTOMIX_COORDINATOR",
                "ui_state status=$status enabled=${config.enabled} incoming=$incomingTitle " +
                    "verified=${candidate?.isVerifiedPlan} type=${if (isMixing) mixingTransitionType else candidate?.plan?.type}",
            )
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
