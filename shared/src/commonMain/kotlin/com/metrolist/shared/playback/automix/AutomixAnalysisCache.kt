package com.metrolist.shared.playback.automix

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Clock

const val AUTOMIX_ANALYSIS_VERSION = 1
const val DEFAULT_AUTOMIX_CACHE_MAX_ENTRIES = 256

/**
 * Describes how much of a track was actually decoded and analyzed.
 */
@Serializable
enum class AnalysisCoverage {
    /** Entire track duration was decoded and analyzed. */
    FULL_TRACK,

    /** Only a bounded audio window (e.g., intro/outro capture) was analyzed. */
    PARTIAL_WINDOW,

    /** No PCM samples were available for analysis. */
    NONE,
}

/**
 * Lifecycle status of a cached track analysis entry.
 */
@Serializable
enum class AnalysisStatus {
    /** Full-track analysis succeeded with a reliable beat grid. */
    COMPLETE,

    /** Partial-window analysis succeeded; not equivalent to full-track verification. */
    PARTIAL,

    /** Audio was processed, but analysis data is missing or low-confidence (e.g., silence/too short). */
    INCOMPLETE,

    /** Analysis was safely deferred because no local/cached PCM samples were available. */
    DEFERRED,

    /** Analysis threw an error and could not finish. */
    FAILED,
}

/**
 * Serializable record stored in [AutomixAnalysisCache].
 */
@Serializable
data class CachedTrackAnalysis(
    val trackId: String,
    val analysisVersion: Int,
    val status: AnalysisStatus,
    val coverage: AnalysisCoverage,
    val durationMs: Long,
    val sampleRateHz: Int,
    val bpm: Float? = null,
    val bpmConfidence: AnalysisConfidence = AnalysisConfidence.NONE,
    val beatGrid: CachedBeatGrid? = null,
    val averageRms: Float? = null,
    val energyContour: List<Float> = emptyList(),
    val energyWindowMs: Long = 0L,
    val analyzedRangeStartMs: Long? = null,
    val analyzedRangeEndMs: Long? = null,
    val sourceLabel: String? = null,
    val errorReason: String? = null,
    val updatedAtMs: Long = 0L,
) {
    /**
     * Returns true only when this entry matches [currentVersion], analyzed the full track,
     * completed cleanly, and carries reliable BPM confidence.
     */
    fun isVerified(currentVersion: Int = AUTOMIX_ANALYSIS_VERSION): Boolean =
        analysisVersion == currentVersion &&
            status == AnalysisStatus.COMPLETE &&
            coverage == AnalysisCoverage.FULL_TRACK &&
            beatGrid != null &&
            bpmConfidence.isAtLeast(AnalysisConfidence.MEDIUM)

    /**
     * Converts this cache record back into a domain [TrackAnalysis] for transition planning.
     * Key and phrase fields remain explicitly absent until implemented and verified.
     */
    fun toTrackAnalysis(): TrackAnalysis =
        TrackAnalysis(
            songId = trackId,
            durationMs = durationMs,
            sampleRateHz = sampleRateHz,
            beatGrid = beatGrid?.toBeatGrid(),
            bpmConfidence = bpmConfidence,
            key = null,
            keyConfidence = AnalysisConfidence.NONE,
            phrases = emptyList(),
            phraseConfidence = AnalysisConfidence.NONE,
            averageRms = averageRms,
            energyContour = energyContour.toFloatArray(),
            energyWindowMs = energyWindowMs,
        )

    companion object {
        fun fromTrackAnalysis(
            trackId: String,
            analysis: TrackAnalysis,
            status: AnalysisStatus,
            coverage: AnalysisCoverage,
            analysisVersion: Int = AUTOMIX_ANALYSIS_VERSION,
            analyzedRangeStartMs: Long? = null,
            analyzedRangeEndMs: Long? = null,
            sourceLabel: String? = null,
            errorReason: String? = null,
            updatedAtMs: Long = Clock.System.now().toEpochMilliseconds(),
        ): CachedTrackAnalysis =
            CachedTrackAnalysis(
                trackId = trackId,
                analysisVersion = analysisVersion,
                status = status,
                coverage = coverage,
                durationMs = analysis.durationMs,
                sampleRateHz = analysis.sampleRateHz,
                bpm = analysis.bpm,
                bpmConfidence = analysis.bpmConfidence,
                beatGrid = analysis.beatGrid?.let(CachedBeatGrid::fromBeatGrid),
                averageRms = analysis.averageRms,
                energyContour = analysis.energyContour.toList(),
                energyWindowMs = analysis.energyWindowMs,
                analyzedRangeStartMs = analyzedRangeStartMs,
                analyzedRangeEndMs = analyzedRangeEndMs,
                sourceLabel = sourceLabel,
                errorReason = errorReason,
                updatedAtMs = updatedAtMs,
            )

        fun unavailable(
            trackId: String,
            status: AnalysisStatus,
            durationMs: Long,
            reason: String,
            analysisVersion: Int = AUTOMIX_ANALYSIS_VERSION,
            updatedAtMs: Long = Clock.System.now().toEpochMilliseconds(),
        ): CachedTrackAnalysis =
            CachedTrackAnalysis(
                trackId = trackId,
                analysisVersion = analysisVersion,
                status = status,
                coverage = AnalysisCoverage.NONE,
                durationMs = durationMs.coerceAtLeast(0L),
                sampleRateHz = 0,
                errorReason = reason,
                updatedAtMs = updatedAtMs,
            )
    }
}

@Serializable
data class CachedBeatPosition(
    val timestampMs: Long,
    val beatInBar: Int,
    val isDownbeat: Boolean,
    val confidence: Float,
) {
    fun toBeatPosition(): BeatPosition =
        BeatPosition(
            timestampMs = timestampMs,
            beatInBar = beatInBar,
            isDownbeat = isDownbeat,
            confidence = confidence,
        )

    companion object {
        fun fromBeatPosition(position: BeatPosition): CachedBeatPosition =
            CachedBeatPosition(
                timestampMs = position.timestampMs,
                beatInBar = position.beatInBar,
                isDownbeat = position.isDownbeat,
                confidence = position.confidence,
            )
    }
}

@Serializable
data class CachedBeatGrid(
    val bpm: Float,
    val beatsPerBar: Int = 4,
    val firstDownbeatMs: Long,
    val beats: List<CachedBeatPosition>,
    val confidence: AnalysisConfidence,
    val confidenceScore: Float,
) {
    fun toBeatGrid(): BeatGrid =
        BeatGrid(
            bpm = bpm,
            beatsPerBar = beatsPerBar,
            firstDownbeatMs = firstDownbeatMs,
            beats = beats.map(CachedBeatPosition::toBeatPosition),
            confidence = confidence,
            confidenceScore = confidenceScore,
        )

    companion object {
        fun fromBeatGrid(grid: BeatGrid): CachedBeatGrid =
            CachedBeatGrid(
                bpm = grid.bpm,
                beatsPerBar = grid.beatsPerBar,
                firstDownbeatMs = grid.firstDownbeatMs,
                beats = grid.beats.map(CachedBeatPosition::fromBeatPosition),
                confidence = grid.confidence,
                confidenceScore = grid.confidenceScore,
            )
    }
}

/**
 * Optional persistence hook so disk/DataStore storage can be attached in a later phase
 * without requiring a Room database migration or new dependencies.
 */
interface AutomixAnalysisCacheStorage {
    suspend fun load(): String?

    suspend fun save(serializedJson: String)
}

/**
 * Thread-safe bounded LRU cache for [CachedTrackAnalysis] keyed by stable track ID.
 * Automatically invalidates entries whose [CachedTrackAnalysis.analysisVersion] does
 * not match [currentVersion].
 */
class AutomixAnalysisCache(
    private val maxEntries: Int = DEFAULT_AUTOMIX_CACHE_MAX_ENTRIES,
    private val currentVersion: Int = AUTOMIX_ANALYSIS_VERSION,
    private val storage: AutomixAnalysisCacheStorage? = null,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive, got $maxEntries" }
    }

    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, CachedTrackAnalysis>()
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    suspend fun get(trackId: String): CachedTrackAnalysis? =
        mutex.withLock {
            val entry = entries[trackId] ?: return@withLock null
            if (entry.analysisVersion != currentVersion) {
                entries.remove(trackId)
                return@withLock null
            }
            // Promote to most-recently-used.
            entries.remove(trackId)
            entries[trackId] = entry
            entry
        }

    /**
     * Returns a cached entry only if it matches [currentVersion], covers the full track,
     * completed cleanly, and carries reliable BPM confidence.
     */
    suspend fun getVerified(trackId: String): CachedTrackAnalysis? = get(trackId)?.takeIf { it.isVerified(currentVersion) }

    suspend fun put(entry: CachedTrackAnalysis) {
        mutex.withLock {
            entries.remove(entry.trackId)
            entries[entry.trackId] = entry
            trimToCapacity()
        }
        persistIfConfigured()
    }

    suspend fun invalidate(trackId: String): Boolean {
        val removed =
            mutex.withLock {
                entries.remove(trackId) != null
            }
        if (removed) persistIfConfigured()
        return removed
    }

    suspend fun clear() {
        mutex.withLock {
            entries.clear()
        }
        persistIfConfigured()
    }

    suspend fun size(): Int = mutex.withLock { entries.size }

    suspend fun snapshot(): Map<String, CachedTrackAnalysis> = mutex.withLock { LinkedHashMap(entries) }

    suspend fun serialize(): String =
        mutex.withLock {
            json.encodeToString(entries.values.toList())
        }

    /**
     * Restores entries from JSON, discarding incompatible versions and malformed payloads.
     */
    suspend fun restore(serializedJson: String): Int {
        val decoded =
            runCatching {
                json.decodeFromString<List<CachedTrackAnalysis>>(serializedJson)
            }.getOrNull() ?: return 0
        var accepted = 0
        mutex.withLock {
            for (entry in decoded) {
                if (entry.analysisVersion != currentVersion || entry.trackId.isBlank()) continue
                entries.remove(entry.trackId)
                entries[entry.trackId] = entry
                accepted++
            }
            trimToCapacity()
        }
        return accepted
    }

    suspend fun hydrateFromStorage(): Int {
        val raw = storage?.load() ?: return 0
        return restore(raw)
    }

    private fun trimToCapacity() {
        while (entries.size > maxEntries) {
            val oldestKey = entries.entries.first().key
            entries.remove(oldestKey)
        }
    }

    private suspend fun persistIfConfigured() {
        val target = storage ?: return
        val payload = serialize()
        target.save(payload)
    }
}
