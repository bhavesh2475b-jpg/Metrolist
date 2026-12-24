package com.metrolist.shared.playback.automix

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Request describing a track queued for background Automix analysis.
 */
data class AnalysisRequest(
    val trackId: String,
    val expectedDurationMs: Long = 0L,
    val preferCachedOnly: Boolean = true,
)

/**
 * Decoded PCM audio supplied to [AutomixAnalysisManager].
 * Distinguishes full-track buffers from partial lookahead windows explicitly.
 */
data class AutomixPcmSource(
    val samples: ShortArray,
    val sampleRateHz: Int,
    val channelCount: Int,
    val totalTrackDurationMs: Long,
    val coverage: AnalysisCoverage,
    val rangeStartMs: Long = 0L,
    val rangeEndMs: Long = totalTrackDurationMs,
    val sourceLabel: String = "unknown",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AutomixPcmSource) return false
        return samples.contentEquals(other.samples) &&
            sampleRateHz == other.sampleRateHz &&
            channelCount == other.channelCount &&
            totalTrackDurationMs == other.totalTrackDurationMs &&
            coverage == other.coverage &&
            rangeStartMs == other.rangeStartMs &&
            rangeEndMs == other.rangeEndMs &&
            sourceLabel == other.sourceLabel
    }

    override fun hashCode(): Int {
        var result = samples.contentHashCode()
        result = 31 * result + sampleRateHz
        result = 31 * result + channelCount
        result = 31 * result + totalTrackDurationMs.hashCode()
        result = 31 * result + coverage.hashCode()
        result = 31 * result + rangeStartMs.hashCode()
        result = 31 * result + rangeEndMs.hashCode()
        result = 31 * result + sourceLabel.hashCode()
        return result
    }
}

/**
 * Supplies PCM samples from already-cached or already-decoded audio without
 * triggering unapproved full-stream network downloads. Return `null` to defer analysis.
 */
fun interface AutomixPcmProvider {
    suspend fun loadPcm(request: AnalysisRequest): AutomixPcmSource?
}

/**
 * Snapshot of [AutomixAnalysisManager] runtime activity for coordination and diagnostics.
 */
data class AutomixAnalysisManagerState(
    val activeTrackIds: Set<String> = emptySet(),
    val queuedTrackIds: List<String> = emptyList(),
    val completedCount: Int = 0,
    val partialCount: Int = 0,
    val incompleteCount: Int = 0,
    val deferredCount: Int = 0,
    val failedCount: Int = 0,
    val cancelledCount: Int = 0,
)

/**
 * Asynchronous background coordinator for Automix track analysis.
 *
 * Guarantees:
 * - Never blocks the caller or main thread.
 * - Deduplicates in-flight jobs per stable `trackId`.
 * - Enforces [maxConcurrentJobs] via a coroutine [Semaphore].
 * - Prioritizes the immediate next track ahead of later lookahead tracks.
 * - Cancels obsolete or superseded jobs cleanly.
 * - Records `DEFERRED` (instead of downloading copyrighted streams) when no local PCM exists.
 * - Catches failures gracefully while preserving coroutine cancellation semantics.
 */
class AutomixAnalysisManager(
    private val scope: CoroutineScope,
    private val analyzer: BeatKeyPhraseAnalyzer = BeatKeyPhraseAnalyzer(),
    val cache: AutomixAnalysisCache = AutomixAnalysisCache(),
    private val pcmProvider: AutomixPcmProvider,
    private val maxConcurrentJobs: Int = DEFAULT_MAX_CONCURRENT_JOBS,
    private val currentVersion: Int = AUTOMIX_ANALYSIS_VERSION,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    init {
        require(maxConcurrentJobs >= 1) { "maxConcurrentJobs must be >= 1, got $maxConcurrentJobs" }
    }

    private val mutex = Mutex()
    private val semaphore = Semaphore(maxConcurrentJobs)
    private val inFlight = LinkedHashMap<String, Deferred<CachedTrackAnalysis>>()
    private val pendingOrder = ArrayDeque<AnalysisRequest>()
    private val activeTrackIds = linkedSetOf<String>()

    private var completedCount = 0
    private var partialCount = 0
    private var incompleteCount = 0
    private var deferredCount = 0
    private var failedCount = 0
    private var cancelledCount = 0

    private val _state = MutableStateFlow(AutomixAnalysisManagerState())
    val state: StateFlow<AutomixAnalysisManagerState> = _state.asStateFlow()

    private val _completions = MutableSharedFlow<CachedTrackAnalysis>(extraBufferCapacity = 32)
    val completions: SharedFlow<CachedTrackAnalysis> = _completions.asSharedFlow()

    /**
     * Schedules [requests] asynchronously, placing [priorityTrackId] first when present.
     * Already-verified cached tracks and already-in-flight tracks are skipped.
     */
    suspend fun enqueue(
        requests: List<AnalysisRequest>,
        priorityTrackId: String? = null,
    ) {
        if (requests.isEmpty()) return
        val prioritized =
            requests
                .distinctBy { it.trackId }
                .filter { it.trackId.isNotBlank() }
                .sortedBy { if (it.trackId == priorityTrackId) 0 else 1 }

        val toStart = mutableListOf<AnalysisRequest>()
        for (request in prioritized) {
            if (cache.getVerified(request.trackId) != null) continue
            mutex.withLock {
                if (request.trackId in inFlight) return@withLock
                pendingOrder.removeAll { it.trackId == request.trackId }
                if (request.trackId == priorityTrackId) {
                    pendingOrder.addFirst(request)
                } else {
                    pendingOrder.addLast(request)
                }
                toStart += request
            }
        }

        if (toStart.isNotEmpty()) {
            publishState()
            dispatchPending()
        }
    }

    /**
     * Returns a verified cached result when present, joins an existing in-flight job,
     * or starts a new prioritized analysis job and awaits its result.
     */
    suspend fun analyzeAndAwait(
        request: AnalysisRequest,
        allowCachedNonVerified: Boolean = false,
    ): CachedTrackAnalysis {
        val cached =
            if (allowCachedNonVerified) {
                cache.get(request.trackId)
            } else {
                cache.getVerified(request.trackId)
            }
        if (cached != null) return cached

        val deferred = getOrCreateJob(request, prioritize = true)
        return deferred.await()
    }

    /**
     * Cancels a queued or active job for [trackId].
     */
    suspend fun cancel(trackId: String): Boolean {
        val jobToCancel =
            mutex.withLock {
                val removedPending = pendingOrder.removeAll { it.trackId == trackId }
                val active = inFlight.remove(trackId)
                if (active != null) {
                    activeTrackIds.remove(trackId)
                    cancelledCount++
                }
                publishStateLocked()
                if (removedPending && active == null) {
                    cancelledCount++
                    publishStateLocked()
                }
                active
            }
        jobToCancel?.cancel()
        return jobToCancel != null
    }

    /**
     * Cancels any queued or in-flight jobs whose `trackId` is not in [retainTrackIds].
     */
    suspend fun cancelObsolete(retainTrackIds: Set<String>) {
        val toCancel =
            mutex.withLock {
                val pendingRemoved = pendingOrder.count { it.trackId !in retainTrackIds }
                pendingOrder.removeAll { it.trackId !in retainTrackIds }
                val obsoleteKeys = inFlight.keys.filter { it !in retainTrackIds }
                val jobs = obsoleteKeys.mapNotNull { key -> inFlight.remove(key) }
                obsoleteKeys.forEach { activeTrackIds.remove(it) }
                cancelledCount += pendingRemoved + jobs.size
                if (pendingRemoved > 0 || jobs.isNotEmpty()) {
                    publishStateLocked()
                }
                jobs
            }
        toCancel.forEach { it.cancel() }
    }

    /**
     * Cancels all pending and running analysis jobs.
     */
    suspend fun cancelAll() {
        cancelObsolete(emptySet())
    }

    private suspend fun dispatchPending() {
        val nextBatch = mutableListOf<AnalysisRequest>()
        mutex.withLock {
            while (pendingOrder.isNotEmpty()) {
                nextBatch += pendingOrder.removeFirst()
            }
            publishStateLocked()
        }
        for (request in nextBatch) {
            getOrCreateJob(request, prioritize = false)
        }
    }

    private suspend fun getOrCreateJob(
        request: AnalysisRequest,
        prioritize: Boolean,
    ): Deferred<CachedTrackAnalysis> {
        mutex.withLock {
            inFlight[request.trackId]?.let { existing -> return existing }
            if (prioritize) {
                pendingOrder.removeAll { it.trackId == request.trackId }
            }
            val deferred =
                scope.async(dispatcher) {
                    executeAnalysis(request)
                }
            inFlight[request.trackId] = deferred
            publishStateLocked()
            return deferred
        }
    }

    private suspend fun executeAnalysis(request: AnalysisRequest): CachedTrackAnalysis {
        try {
            return semaphore.withPermit {
                mutex.withLock {
                    activeTrackIds.add(request.trackId)
                    publishStateLocked()
                }

                // Re-check cache after acquiring the permit in case another job populated it.
                cache.getVerified(request.trackId)?.let { return@withPermit it }

                val pcm = pcmProvider.loadPcm(request)
                val result =
                    if (pcm == null) {
                        CachedTrackAnalysis.unavailable(
                            trackId = request.trackId,
                            status = AnalysisStatus.DEFERRED,
                            durationMs = request.expectedDurationMs,
                            reason = "no_local_pcm_available",
                            analysisVersion = currentVersion,
                        )
                    } else {
                        val rawAnalysis =
                            analyzer.analyzePcm16Sync(
                                songId = request.trackId,
                                samples = pcm.samples,
                                sampleRateHz = pcm.sampleRateHz,
                                channelCount = pcm.channelCount,
                            )
                        val normalizedAnalysis =
                            if (pcm.totalTrackDurationMs > rawAnalysis.durationMs) {
                                rawAnalysis.copy(durationMs = pcm.totalTrackDurationMs)
                            } else {
                                rawAnalysis
                            }
                        val status =
                            when {
                                pcm.coverage == AnalysisCoverage.FULL_TRACK && normalizedAnalysis.hasReliableBpm ->
                                    AnalysisStatus.COMPLETE

                                pcm.coverage == AnalysisCoverage.PARTIAL_WINDOW && normalizedAnalysis.hasReliableBpm ->
                                    AnalysisStatus.PARTIAL

                                else -> AnalysisStatus.INCOMPLETE
                            }
                        CachedTrackAnalysis.fromTrackAnalysis(
                            trackId = request.trackId,
                            analysis = normalizedAnalysis,
                            status = status,
                            coverage = pcm.coverage,
                            analysisVersion = currentVersion,
                            analyzedRangeStartMs = pcm.rangeStartMs,
                            analyzedRangeEndMs = pcm.rangeEndMs,
                            sourceLabel = pcm.sourceLabel,
                        )
                    }

                cache.put(result)
                recordOutcome(result.status)
                _completions.tryEmit(result)
                result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val failed =
                CachedTrackAnalysis.unavailable(
                    trackId = request.trackId,
                    status = AnalysisStatus.FAILED,
                    durationMs = request.expectedDurationMs,
                    reason = error.message ?: error::class.simpleName ?: "analysis_failed",
                    analysisVersion = currentVersion,
                )
            cache.put(failed)
            recordOutcome(AnalysisStatus.FAILED)
            _completions.tryEmit(failed)
            return failed
        } finally {
            mutex.withLock {
                inFlight.remove(request.trackId)
                activeTrackIds.remove(request.trackId)
                publishStateLocked()
            }
        }
    }

    private suspend fun recordOutcome(status: AnalysisStatus) {
        mutex.withLock {
            when (status) {
                AnalysisStatus.COMPLETE -> completedCount++
                AnalysisStatus.PARTIAL -> partialCount++
                AnalysisStatus.INCOMPLETE -> incompleteCount++
                AnalysisStatus.DEFERRED -> deferredCount++
                AnalysisStatus.FAILED -> failedCount++
            }
            publishStateLocked()
        }
    }

    private suspend fun publishState() {
        mutex.withLock { publishStateLocked() }
    }

    private fun publishStateLocked() {
        _state.value =
            AutomixAnalysisManagerState(
                activeTrackIds = activeTrackIds.toSet(),
                queuedTrackIds = pendingOrder.map { it.trackId },
                completedCount = completedCount,
                partialCount = partialCount,
                incompleteCount = incompleteCount,
                deferredCount = deferredCount,
                failedCount = failedCount,
                cancelledCount = cancelledCount,
            )
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_JOBS = 1
    }
}
