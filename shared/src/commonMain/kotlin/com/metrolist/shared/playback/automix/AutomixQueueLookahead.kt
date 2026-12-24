package com.metrolist.shared.playback.automix

import com.metrolist.shared.playback.MusicQueueState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Platform-neutral repeat mode used by [AutomixQueueLookahead].
 */
enum class LookaheadRepeatMode {
    OFF,
    ONE,
    ALL,
}

/**
 * Lightweight queue entry used by [AutomixQueueLookahead].
 */
data class LookaheadTrack(
    val entryKey: Long,
    val songId: String,
    val durationMs: Long,
)

/**
 * Snapshot of queue state for lookahead scheduling and transition planning.
 */
data class LookaheadQueueSnapshot(
    val entries: List<LookaheadTrack> = emptyList(),
    val currentIndex: Int = -1,
    val repeatMode: LookaheadRepeatMode = LookaheadRepeatMode.OFF,
    val shuffleEnabled: Boolean = false,
    val stopAfterCurrentSong: Boolean = false,
) {
    val currentTrack: LookaheadTrack?
        get() = entries.getOrNull(currentIndex)

    /**
     * Resolves the immediate upcoming track respecting repeat mode and `stopAfterCurrentSong`.
     * Shuffle order is already reflected in [entries].
     */
    val nextTrack: LookaheadTrack?
        get() {
            if (currentIndex !in entries.indices) return null
            if (stopAfterCurrentSong || repeatMode == LookaheadRepeatMode.ONE) return null
            val nextIndex = currentIndex + 1
            if (nextIndex in entries.indices) return entries[nextIndex]
            return if (repeatMode == LookaheadRepeatMode.ALL && entries.size > 1) entries.first() else null
        }

    /**
     * Returns up to [maxCount] upcoming tracks starting with [nextTrack].
     */
    fun upcomingTracks(maxCount: Int): List<LookaheadTrack> {
        if (maxCount <= 0 || currentIndex !in entries.indices) return emptyList()
        if (stopAfterCurrentSong || repeatMode == LookaheadRepeatMode.ONE) return emptyList()
        val result = mutableListOf<LookaheadTrack>()
        var idx = currentIndex + 1
        while (result.size < maxCount && idx in entries.indices) {
            result += entries[idx]
            idx++
        }
        if (repeatMode == LookaheadRepeatMode.ALL && entries.size > 1) {
            var wrapIdx = 0
            while (result.size < maxCount && wrapIdx < currentIndex) {
                result += entries[wrapIdx]
                wrapIdx++
            }
        }
        return result.distinctBy { it.songId }
    }

    companion object {
        fun fromMusicQueueState(
            state: MusicQueueState,
            repeatMode: LookaheadRepeatMode,
            shuffleEnabled: Boolean,
            stopAfterCurrentSong: Boolean = false,
            durationProvider: (songId: String) -> Long = { 0L },
        ): LookaheadQueueSnapshot =
            LookaheadQueueSnapshot(
                entries =
                    state.entries.map { entry ->
                        val fallbackDurationMs = (entry.song.duration ?: 0) * 1000L
                        val resolvedDurationMs = durationProvider(entry.song.id).takeIf { it > 0L } ?: fallbackDurationMs
                        LookaheadTrack(
                            entryKey = entry.key,
                            songId = entry.song.id,
                            durationMs = resolvedDurationMs.coerceAtLeast(0L),
                        )
                    },
                currentIndex = state.currentIndex,
                repeatMode = repeatMode,
                shuffleEnabled = shuffleEnabled,
                stopAfterCurrentSong = stopAfterCurrentSong,
            )
    }
}

/**
 * Prepared transition candidate connecting the current track and immediate next track.
 */
data class TransitionCandidate(
    val outgoingSongId: String,
    val incomingSongId: String,
    val plan: TransitionPlan,
    val outgoingStatus: AnalysisStatus?,
    val incomingStatus: AnalysisStatus?,
    val isVerifiedPlan: Boolean,
)

/**
 * Coordinates queue changes with [AutomixAnalysisManager] and [AutomixTransitionPlanner].
 *
 * Does not touch playback or trigger crossfades directly (Phase 3 scope); it maintains an
 * up-to-date [transitionCandidate] and cancels obsolete lookahead jobs on queue changes.
 */
class AutomixQueueLookahead(
    private val scope: CoroutineScope,
    private val analysisManager: AutomixAnalysisManager,
    private val planner: AutomixTransitionPlanner = AutomixTransitionPlanner(),
    private val lookaheadCount: Int = DEFAULT_LOOKAHEAD_COUNT,
) {
    init {
        require(lookaheadCount >= 1) { "lookaheadCount must be >= 1, got $lookaheadCount" }
    }

    private var currentSnapshot = LookaheadQueueSnapshot()
    private val _transitionCandidate = MutableStateFlow<TransitionCandidate?>(null)
    val transitionCandidate: StateFlow<TransitionCandidate?> = _transitionCandidate.asStateFlow()

    private var completionObserverJob: Job? = null

    /**
     * Begins observing [analysisManager.completions] so transition candidates refresh
     * automatically whenever background analysis completes for the current or next track.
     */
    fun startObserving() {
        if (completionObserverJob != null) return
        completionObserverJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                analysisManager.completions.collect { completed ->
                    val current = currentSnapshot.currentTrack
                    val next = currentSnapshot.nextTrack
                    if (completed.trackId == current?.songId || completed.trackId == next?.songId) {
                        recalculateCandidate(currentSnapshot)
                    }
                }
            }
    }

    fun stopObserving() {
        completionObserverJob?.cancel()
        completionObserverJob = null
    }

    /**
     * Handles a new queue snapshot: cancels obsolete jobs, enqueues upcoming tracks
     * (prioritizing the immediate next track), and recalculates [transitionCandidate].
     */
    suspend fun onQueueUpdated(snapshot: LookaheadQueueSnapshot) {
        currentSnapshot = snapshot
        val current = snapshot.currentTrack
        val upcoming = snapshot.upcomingTracks(lookaheadCount)
        val next = upcoming.firstOrNull()

        val retainIds =
            buildSet {
                current?.songId?.let(::add)
                upcoming.forEach { add(it.songId) }
            }
        analysisManager.cancelObsolete(retainIds)

        val requests =
            buildList {
                if (next != null) {
                    add(AnalysisRequest(trackId = next.songId, expectedDurationMs = next.durationMs))
                }
                if (current != null) {
                    add(AnalysisRequest(trackId = current.songId, expectedDurationMs = current.durationMs))
                }
                upcoming.drop(1).forEach { track ->
                    add(AnalysisRequest(trackId = track.songId, expectedDurationMs = track.durationMs))
                }
            }

        recalculateCandidate(snapshot)
        analysisManager.enqueue(requests, priorityTrackId = next?.songId)
    }

    /**
     * Recalculates [transitionCandidate] from the latest cache state without starting new jobs.
     */
    suspend fun recalculateCandidate(snapshot: LookaheadQueueSnapshot = currentSnapshot) {
        val current = snapshot.currentTrack
        val next = snapshot.nextTrack
        if (current == null || next == null) {
            _transitionCandidate.value = null
            return
        }

        val outgoingEntry = analysisManager.cache.get(current.songId)
        val incomingEntry = analysisManager.cache.get(next.songId)

        val outgoingAnalysis =
            outgoingEntry?.toTrackAnalysis()
                ?: TrackAnalysis(songId = current.songId, durationMs = current.durationMs, sampleRateHz = 0)
        val incomingAnalysis =
            incomingEntry?.toTrackAnalysis()
                ?: TrackAnalysis(songId = next.songId, durationMs = next.durationMs, sampleRateHz = 0)

        val plan = planner.plan(outgoingAnalysis, incomingAnalysis)
        val isVerified =
            outgoingEntry?.isVerified() == true &&
                incomingEntry?.isVerified() == true

        _transitionCandidate.value =
            TransitionCandidate(
                outgoingSongId = current.songId,
                incomingSongId = next.songId,
                plan = plan,
                outgoingStatus = outgoingEntry?.status,
                incomingStatus = incomingEntry?.status,
                isVerifiedPlan = isVerified,
            )
    }

    companion object {
        const val DEFAULT_LOOKAHEAD_COUNT = 2
    }
}
