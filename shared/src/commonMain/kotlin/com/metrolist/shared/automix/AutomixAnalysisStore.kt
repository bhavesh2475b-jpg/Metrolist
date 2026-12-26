/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.automix

import com.metrolist.shared.model.SongItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared in-memory store holding compact captured acoustic profiles (bounded LRU),
 * the latest pair [AutomixAnalysisReport], and live transition telemetry for UI.
 */
object AutomixAnalysisStore {
    private const val MAX_CACHED_PROFILES = 64

    private val profileLock = Any()
    private val profiles = LinkedHashMap<String, AutomixTrackProfile>(16, 0.75f, true)
    private val tempoCache = LinkedHashMap<String, AutomixCachedTempo>(16, 0.75f, true)
    private val keyCache = LinkedHashMap<String, AutomixCachedKey>(16, 0.75f, true)

    private val mutableLatestReport = MutableStateFlow<AutomixAnalysisReport?>(null)
    val latestReport: StateFlow<AutomixAnalysisReport?> = mutableLatestReport.asStateFlow()

    private val mutableAnalysisStatus = MutableStateFlow(AutomixAnalysisStatus.IDLE)
    val analysisStatus: StateFlow<AutomixAnalysisStatus> = mutableAnalysisStatus.asStateFlow()

    private val mutableLiveState = MutableStateFlow(AutomixLiveState())
    val liveState: StateFlow<AutomixLiveState> = mutableLiveState.asStateFlow()

    fun saveProfile(profile: AutomixTrackProfile) {
        if (!profile.hasCapturedAudio) return
        synchronized(profileLock) {
            val existing = profiles[profile.songId]
            val replace =
                when {
                    existing == null -> true
                    profile.source == AutomixTempoSource.PRE_SCANNED && existing.source != AutomixTempoSource.PRE_SCANNED -> true
                    existing.source == AutomixTempoSource.PRE_SCANNED && profile.source != AutomixTempoSource.PRE_SCANNED -> false
                    else -> profile.capturedFrames >= existing.capturedFrames
                }
            if (!replace) return
            profiles[profile.songId] = profile
            while (profiles.size > MAX_CACHED_PROFILES) {
                val oldestKey = profiles.entries.firstOrNull()?.key ?: break
                profiles.remove(oldestKey)
            }
        }
    }

    fun getProfile(songId: String): AutomixTrackProfile? =
        synchronized(profileLock) {
            profiles[songId]
        }

    fun getCachedTempo(songId: String): AutomixCachedTempo? =
        synchronized(profileLock) {
            tempoCache[songId]
        }

    fun hasPreScannedTempo(songId: String): Boolean =
        synchronized(profileLock) {
            tempoCache[songId]?.source == AutomixTempoSource.PRE_SCANNED
        }

    fun getCachedKey(songId: String): AutomixCachedKey? =
        synchronized(profileLock) {
            keyCache[songId]
        }

    fun hasPreScannedKey(songId: String): Boolean =
        synchronized(profileLock) {
            keyCache[songId]?.source == AutomixTempoSource.PRE_SCANNED
        }

    fun saveCachedKey(
        songId: String,
        key: AutomixCachedKey,
    ): AutomixCachedKey =
        synchronized(profileLock) {
            val existing = keyCache[songId]
            val shouldReplace =
                when {
                    existing == null -> true
                    key.source == AutomixTempoSource.PRE_SCANNED && existing.source != AutomixTempoSource.PRE_SCANNED -> true
                    existing.source == AutomixTempoSource.PRE_SCANNED && key.source != AutomixTempoSource.PRE_SCANNED -> false
                    key.analyzedFrames >= existing.analyzedFrames + 8 && key.confidence >= existing.confidence - 0.08 -> true
                    key.confidence > existing.confidence + 0.12 -> true
                    else -> false
                }
            val chosen = if (existing == null || shouldReplace) key else existing
            keyCache[songId] = chosen
            while (keyCache.size > MAX_CACHED_PROFILES) {
                val oldestKey = keyCache.entries.firstOrNull()?.key ?: break
                keyCache.remove(oldestKey)
            }
            chosen
        }

    fun saveCachedTempo(
        songId: String,
        tempo: AutomixCachedTempo,
    ): AutomixCachedTempo =
        synchronized(profileLock) {
            val existing = tempoCache[songId]
            val shouldReplace =
                when {
                    existing == null -> true
                    tempo.source == AutomixTempoSource.PRE_SCANNED && existing.source != AutomixTempoSource.PRE_SCANNED -> true
                    existing.source == AutomixTempoSource.PRE_SCANNED && tempo.source != AutomixTempoSource.PRE_SCANNED -> false
                    tempo.analyzedFrames >= existing.analyzedFrames + 400 && tempo.confidence >= existing.confidence - 0.1 -> true
                    tempo.confidence > existing.confidence + 0.15 && tempo.analyzedFrames >= 800 -> true
                    else -> false
                }
            val chosen = if (existing == null || shouldReplace) tempo else existing
            tempoCache[songId] = chosen
            while (tempoCache.size > MAX_CACHED_PROFILES) {
                val oldestKey = tempoCache.entries.firstOrNull()?.key ?: break
                tempoCache.remove(oldestKey)
            }
            chosen
        }

    fun updateStatus(status: AutomixAnalysisStatus) {
        mutableAnalysisStatus.value = status
        mutableLiveState.value = mutableLiveState.value.copy(analysisStatus = status)
    }

    fun publishReport(report: AutomixAnalysisReport) {
        mutableLatestReport.value = report
        mutableAnalysisStatus.value =
            if (report.qaPassed) AutomixAnalysisStatus.READY else AutomixAnalysisStatus.FALLBACK
        mutableLiveState.value =
            mutableLiveState.value.copy(
                report = report,
                analysisStatus = mutableAnalysisStatus.value,
                totalBars = report.transitionBars,
            )
    }

    fun startTransition(
        outgoingSong: SongItem?,
        incomingSong: SongItem,
        report: AutomixAnalysisReport,
        positionMs: Long,
        durationMs: Long,
    ) {
        mutableLatestReport.value = report
        mutableLiveState.value =
            AutomixLiveState(
                isActive = true,
                outgoingSong = outgoingSong,
                incomingSong = incomingSong,
                progress = 0f,
                currentBar = 0f,
                totalBars = report.transitionBars,
                phase = if (report.qaPassed) AutomixTransitionPhase.PRE_BLEND else AutomixTransitionPhase.FALLBACK,
                analysisStatus = if (report.qaPassed) AutomixAnalysisStatus.READY else AutomixAnalysisStatus.FALLBACK,
                currentPlaybackRate = report.tempoMap.initialPlaybackRate.toFloat(),
                bandGains = AutomixBandGains(),
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = durationMs.coerceAtLeast(0L),
                report = report,
            )
    }

    fun updateTransition(
        progress: Float,
        currentBar: Float,
        phase: AutomixTransitionPhase,
        playbackRate: Float,
        bandGains: AutomixBandGains,
        positionMs: Long,
        durationMs: Long,
    ) {
        val current = mutableLiveState.value
        if (!current.isActive) return
        mutableLiveState.value =
            current.copy(
                progress = progress.coerceIn(0f, 1f),
                currentBar = currentBar.coerceIn(0f, current.totalBars.toFloat()),
                phase = phase,
                currentPlaybackRate = playbackRate,
                bandGains = bandGains,
                positionMs = positionMs.coerceAtLeast(current.positionMs),
                durationMs = durationMs.takeIf { it > 0L } ?: current.durationMs,
            )
    }

    fun finishTransition() {
        val current = mutableLiveState.value
        mutableLiveState.value =
            current.copy(
                isActive = false,
                progress = 1f,
                currentBar = current.totalBars.toFloat(),
                phase = AutomixTransitionPhase.COMPLETED,
                currentPlaybackRate = 1f,
            )
    }

    fun cancelTransition() {
        val current = mutableLiveState.value
        mutableLiveState.value =
            current.copy(
                isActive = false,
                progress = 0f,
                currentBar = 0f,
                phase = AutomixTransitionPhase.IDLE,
                currentPlaybackRate = 1f,
            )
    }

    fun clearProfiles() {
        synchronized(profileLock) {
            profiles.clear()
            tempoCache.clear()
            keyCache.clear()
        }
        mutableLatestReport.value = null
        mutableAnalysisStatus.value = AutomixAnalysisStatus.IDLE
        mutableLiveState.value = AutomixLiveState()
    }
}
