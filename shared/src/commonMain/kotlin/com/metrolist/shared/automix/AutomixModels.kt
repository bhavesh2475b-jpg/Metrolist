/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.automix

import com.metrolist.shared.model.SongItem

enum class AutomixTransitionMode {
    AUTO,
    STEM_AWARE,
    CLUB_BASS_SWAP,
    HARMONIC_GLIDE,
    SMOOTH_BLEND,
    PHRASE_CUT,
    DROP_CUT,
    VOCAL_HANDOFF,
    FILTER_SWEEP,
    ECHO_OUT,
    DUB_THROW,
    LOOP_MIX,
    LOOP_ROLL,
    HYPE_LOOP_ROLL,
    THUNDER_DROP,
    REVERB_WASH,
    REWIND_WASH,
    VINYL_BACKSPIN,
    DOPPLER_PASS,
    DOWNLIFTER,
    FADE_TO_FAR,
}

enum class AutomixTempoSource {
    PRE_SCANNED,
    LIVE_CAPTURE,
    PENDING,
}

enum class AutomixCueSource {
    STRUCTURAL_ENERGY,
    BEAT_GRID_FALLBACK,
}

enum class AutomixAnalysisStatus {
    IDLE,
    CAPTURING,
    ANALYZING,
    READY,
    FALLBACK,
}

enum class AutomixTransitionPhase {
    IDLE,
    ANALYZING,
    PRE_BLEND,
    BASS_SWAP,
    VOCAL_HANDOFF,
    TEMPO_RELEASE,
    COMPLETED,
    FALLBACK,
}

data class AutomixTempoCandidate(
    val bpm: Double,
    val strength: Double,
)

data class AutomixCachedTempo(
    val bpm: Double,
    val confidence: Double,
    val analyzedFrames: Int,
    val candidates: List<AutomixTempoCandidate>,
    val source: AutomixTempoSource = AutomixTempoSource.LIVE_CAPTURE,
)

enum class AutomixKeyCompatibility {
    PERFECT_MATCH,
    HARMONIC,
    RELATIVE_MATCH,
    ENERGY_SHIFT,
    CLASH,
    UNKNOWN,
}

data class AutomixCachedKey(
    val keyName: String,
    val camelotCode: String,
    val camelotNumber: Int,
    val isMinor: Boolean,
    val confidence: Double,
    val analyzedFrames: Int,
    val source: AutomixTempoSource = AutomixTempoSource.PRE_SCANNED,
)

data class AutomixBeatAnalysis(
    val tempoBpm: Double,
    val tempoCandidates: List<AutomixTempoCandidate>,
    val beatTimesSeconds: List<Double>,
    val durationSeconds: Double,
)

data class AutomixVocalHandoffPlan(
    val fadeStartBar: Float,
    val fadeEndBar: Float,
    val phraseEndBar: Float,
    val lastActiveSeconds: Double,
    val quietThresholdDb: Double,
    val halfBarLevelsDb: List<Float>,
)

data class AutomixVocalRevealPlan(
    val fadeStartSeconds: Double,
    val lineStartSeconds: Double,
    val fadeEndSeconds: Double,
    val fadeLeadSeconds: Double,
    val fadeTailSeconds: Double,
    val lineGain: Float,
    val waitAfterReleaseSeconds: Double,
    val precedingQuietGapSeconds: Double,
    val usedShortBreathPass: Boolean,
)

data class AutomixCueSynchronousVocalPlan(
    val enabled: Boolean,
    val cueSeconds: Double,
    val onsetSeconds: Double,
    val fadeStartSeconds: Double,
    val fadeEndSeconds: Double,
    val onsetDistanceFromCueSeconds: Double,
    val vocalRiseDb: Double,
    val outgoingPostCueVocalDb: Double,
    val outgoingQuietThresholdDb: Double,
    val cueTransitionFraction: Double,
    val playbackRate: Double,
)

data class AutomixTempoReleasePoint(
    val controlPoint: Int,
    val sourceSeconds: Double,
    val targetSeconds: Double,
    val playbackRate: Double,
    val segmentPlaybackRate: Double,
    val targetPulseBpm: Double,
)

data class AutomixTempoMap(
    val initialPlaybackRate: Double,
    val matchedPulseIntervalSeconds: Double,
    val outgoingNativePulseIntervalSeconds: Double,
    val incomingNativePulseIntervalSeconds: Double,
    val transitionStartSeconds: Double,
    val cueTargetSeconds: Double,
    val releaseDurationSeconds: Double,
    val releasePoints: List<AutomixTempoReleasePoint>,
    val monotonic: Boolean,
)

data class AutomixDrumGridQa(
    val attackCount: Int,
    val drumSubdivision: Int,
    val measuredPulseBpm: Double,
    val medianSignedPhaseMs: Double,
    val medianAbsolutePhaseMs: Double,
    val p90AbsolutePhaseMs: Double,
    val thresholdMs: Double,
    val passed: Boolean,
)

data class AutomixBandGains(
    val outgoingFull: Float = 1f,
    val outgoingLow: Float = 1f,
    val outgoingMid: Float = 1f,
    val outgoingHigh: Float = 1f,
    val incomingFull: Float = 0f,
    val incomingLow: Float = 0f,
    val incomingMid: Float = 0f,
    val incomingHigh: Float = 0f,
    val outgoingVocal: Float = 1f,
    val incomingVocal: Float = 0f,
    val outgoingDarkness: Float = 0f,
    val incomingLowReveal: Float = 0f,
    val echoSend: Float = 0f,
    val echoFeedback: Float = 0f,
    val reverbSend: Float = 0f,
    val lowPassMix: Float = 0f,
    val highPassMix: Float = 0f,
    val pitchGlideRate: Float = 1f,
    val rewindMaxSpeed: Float = 2.6f,
    val dubFeedbackTone: Float = 0f,
    val loopAmount: Float = 0f,
    val loopBeatFraction: Float = 1f,
    val rewindAmount: Float = 0f,
    val loudnessGain: Float = 1f,
)

data class AutomixTrackProfile(
    val songId: String,
    val durationSeconds: Double,
    val sampleRate: Int,
    val hopLength: Int,
    val onsetStrength: FloatArray,
    val fullRmsDb: FloatArray,
    val lowBandDb: FloatArray,
    val vocalBandDb: FloatArray,
    val highBandDb: FloatArray,
    val capturedFrames: Int,
    val source: AutomixTempoSource = AutomixTempoSource.LIVE_CAPTURE,
) {
    val frameSeconds: Double get() = hopLength.toDouble() / sampleRate.coerceAtLeast(1)
    val hasCapturedAudio: Boolean get() = capturedFrames >= 40
}

data class AutomixAnalysisReport(
    val outgoingSongId: String,
    val outgoingTitle: String,
    val outgoingArtist: String,
    val outgoingDurationSeconds: Double,
    val incomingSongId: String,
    val incomingTitle: String,
    val incomingArtist: String,
    val incomingDurationSeconds: Double,
    val mode: AutomixTransitionMode,
    val requestedMode: AutomixTransitionMode = mode,
    val selectionReason: String = "manual",
    val usedCapturedAudio: Boolean,
    val transitionBeats: Int,
    val transitionBars: Int,
    val requestedBars: Int = transitionBars,
    val barsSelectionReason: String = "manual",
    val transitionDurationSeconds: Double,
    val outgoingEstimatedBpm: Double,
    val incomingEstimatedBpm: Double,
    val incomingRawBpm: Double = incomingEstimatedBpm,
    val outgoingBpmConfidence: Double = 0.0,
    val incomingBpmConfidence: Double = 0.0,
    val outgoingTempoSource: AutomixTempoSource = AutomixTempoSource.PENDING,
    val incomingTempoSource: AutomixTempoSource = AutomixTempoSource.PENDING,
    val keyAnalysisEnabled: Boolean = true,
    val outgoingKeyName: String = "",
    val outgoingKeyCamelot: String = "",
    val outgoingKeyConfidence: Double = 0.0,
    val incomingKeyName: String = "",
    val incomingKeyCamelot: String = "",
    val incomingKeyConfidence: Double = 0.0,
    val keyCompatibility: AutomixKeyCompatibility = AutomixKeyCompatibility.UNKNOWN,
    val incomingMatchedBpm: Double,
    val incomingTimeStretchRate: Double,
    val outgoingCueCandidateSeconds: Double,
    val outgoingCueSnappedSeconds: Double,
    val outgoingTransitionStartSeconds: Double,
    val outgoingCueSource: AutomixCueSource,
    val incomingCueCandidateSeconds: Double,
    val incomingCueSnappedSeconds: Double,
    val incomingTransitionStartSeconds: Double,
    val incomingCueSource: AutomixCueSource,
    val incomingCueBar: Float,
    val cueSensitivity: Double,
    val outgoingFillLevel: Float,
    val outgoingTempoCandidates: List<AutomixTempoCandidate>,
    val incomingTempoCandidates: List<AutomixTempoCandidate>,
    val vocalHandoff: AutomixVocalHandoffPlan,
    val incomingVocalReveal: AutomixVocalRevealPlan,
    val cueSynchronousVocalEntry: AutomixCueSynchronousVocalPlan,
    val tempoMap: AutomixTempoMap,
    val outgoingDrumQa: AutomixDrumGridQa,
    val incomingDrumQa: AutomixDrumGridQa,
    val loudnessCurveDb: List<Float>,
    val qaPassed: Boolean,
    val fallbackReason: String? = null,
    val analyzedAtEpochMs: Long = 0L,
)

data class AutomixLiveState(
    val isActive: Boolean = false,
    val outgoingSong: SongItem? = null,
    val incomingSong: SongItem? = null,
    val progress: Float = 0f,
    val currentBar: Float = 0f,
    val totalBars: Int = AutomixEngine.DEFAULT_TRANSITION_BARS,
    val phase: AutomixTransitionPhase = AutomixTransitionPhase.IDLE,
    val analysisStatus: AutomixAnalysisStatus = AutomixAnalysisStatus.IDLE,
    val currentPlaybackRate: Float = 1f,
    val bandGains: AutomixBandGains = AutomixBandGains(),
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val report: AutomixAnalysisReport? = null,
)
