package com.metrolist.shared.playback.automix

/**
 * Qualitative confidence level for an analysis field or transition plan.
 */
enum class AnalysisConfidence(
    val rank: Int,
) {
    NONE(0),
    LOW(1),
    MEDIUM(2),
    HIGH(3),
    ;

    fun isAtLeast(minimum: AnalysisConfidence): Boolean = rank >= minimum.rank

    companion object {
        fun fromScore(score: Float): AnalysisConfidence =
            when {
                !score.isFinite() || score <= 0f -> NONE
                score < 0.35f -> LOW
                score < 0.7f -> MEDIUM
                else -> HIGH
            }
    }
}

/**
 * Harmonic mode on the Camelot Wheel: `A` = minor, `B` = major.
 */
enum class CamelotMode {
    A,
    B,
}

/**
 * Musical key encoded in Camelot Wheel notation (1A–12B).
 */
data class CamelotKey(
    val number: Int,
    val mode: CamelotMode,
) {
    init {
        require(number in 1..12) { "Camelot key number must be in 1..12, got $number" }
    }

    val label: String get() = "$number${mode.name}"

    override fun toString(): String = label

    companion object {
        private val pattern = Regex("""^(\d{1,2})([ABab])$""")

        fun parse(raw: String): CamelotKey? {
            val match = pattern.matchEntire(raw.trim()) ?: return null
            val number = match.groupValues[1].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
            val mode = if (match.groupValues[2].equals("A", ignoreCase = true)) CamelotMode.A else CamelotMode.B
            return CamelotKey(number, mode)
        }
    }
}

/**
 * Single detected beat position within a track.
 */
data class BeatPosition(
    val timestampMs: Long,
    val beatInBar: Int,
    val isDownbeat: Boolean,
    val confidence: Float,
)

/**
 * Detected tempo and beat grid for a track.
 */
data class BeatGrid(
    val bpm: Float,
    val beatsPerBar: Int = 4,
    val firstDownbeatMs: Long,
    val beats: List<BeatPosition>,
    val confidence: AnalysisConfidence,
    val confidenceScore: Float,
) {
    init {
        require(bpm.isFinite() && bpm > 0f) { "BPM must be positive and finite, got $bpm" }
        require(beatsPerBar > 0) { "beatsPerBar must be positive, got $beatsPerBar" }
    }

    val downbeats: List<BeatPosition>
        get() = beats.filter { it.isDownbeat }
}

/**
 * Structural phrase category for cue-point alignment.
 */
enum class PhraseType {
    INTRO,
    VERSE,
    CHORUS,
    BREAKDOWN,
    OUTRO,
    UNKNOWN,
}

/**
 * Time-bounded structural section of a track.
 */
data class PhraseSegment(
    val startMs: Long,
    val endMs: Long,
    val type: PhraseType,
    val energyRms: Float,
    val confidence: AnalysisConfidence,
) {
    init {
        require(startMs >= 0L && endMs >= startMs) { "Invalid phrase bounds: $startMs..$endMs" }
    }

    val durationMs: Long get() = endMs - startMs
}

/**
 * Analysis snapshot for a single track. All analytical fields are nullable or carry
 * explicit confidence so incomplete / partial streaming analyses are represented faithfully.
 */
data class TrackAnalysis(
    val songId: String,
    val durationMs: Long,
    val sampleRateHz: Int,
    val beatGrid: BeatGrid? = null,
    val bpmConfidence: AnalysisConfidence = beatGrid?.confidence ?: AnalysisConfidence.NONE,
    val key: CamelotKey? = null,
    val keyConfidence: AnalysisConfidence = AnalysisConfidence.NONE,
    val phrases: List<PhraseSegment> = emptyList(),
    val phraseConfidence: AnalysisConfidence = AnalysisConfidence.NONE,
    val averageRms: Float? = null,
    val energyContour: FloatArray = FloatArray(0),
    val energyWindowMs: Long = 0L,
) {
    val bpm: Float?
        get() = beatGrid?.bpm

    val hasReliableBpm: Boolean
        get() = beatGrid != null && bpmConfidence.isAtLeast(AnalysisConfidence.MEDIUM)

    val hasReliableKey: Boolean
        get() = key != null && keyConfidence.isAtLeast(AnalysisConfidence.MEDIUM)

    val hasReliablePhrases: Boolean
        get() = phrases.isNotEmpty() && phraseConfidence.isAtLeast(AnalysisConfidence.MEDIUM)

    val isComplete: Boolean
        get() = beatGrid != null && key != null && phrases.isNotEmpty() && averageRms != null

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TrackAnalysis) return false
        return songId == other.songId &&
            durationMs == other.durationMs &&
            sampleRateHz == other.sampleRateHz &&
            beatGrid == other.beatGrid &&
            bpmConfidence == other.bpmConfidence &&
            key == other.key &&
            keyConfidence == other.keyConfidence &&
            phrases == other.phrases &&
            phraseConfidence == other.phraseConfidence &&
            averageRms == other.averageRms &&
            energyContour.contentEquals(other.energyContour) &&
            energyWindowMs == other.energyWindowMs
    }

    override fun hashCode(): Int {
        var result = songId.hashCode()
        result = 31 * result + durationMs.hashCode()
        result = 31 * result + sampleRateHz
        result = 31 * result + (beatGrid?.hashCode() ?: 0)
        result = 31 * result + bpmConfidence.hashCode()
        result = 31 * result + (key?.hashCode() ?: 0)
        result = 31 * result + keyConfidence.hashCode()
        result = 31 * result + phrases.hashCode()
        result = 31 * result + phraseConfidence.hashCode()
        result = 31 * result + (averageRms?.hashCode() ?: 0)
        result = 31 * result + energyContour.contentHashCode()
        result = 31 * result + energyWindowMs.hashCode()
        return result
    }
}

/**
 * Strategy selected by [AutomixTransitionPlanner].
 */
enum class TransitionType {
    /** Beat-synced overlap with tempo matching and 3-phase EQ bass swap. */
    BEATMATCH_EQ_SWAP,

    /** Harmonically compatible phrase-aligned blend without hard tempo warping. */
    HARMONIC_PHRASE_BLEND,

    /** Equal-power crossfade shaped by track energy without beat-grid lock. */
    ENERGY_CROSSFADE,

    /** Safe fallback to Metrolist's standard equal-power crossfade. */
    STANDARD_CROSSFADE,

    /** Immediate cut with minimal overlap (e.g., incompatible tracks or very short audio). */
    CUT,
}

/**
 * Relationship used when comparing outgoing and incoming tempos.
 */
enum class TempoMatchMode {
    NONE,
    DIRECT,
    HALF_TIME,
    DOUBLE_TIME,
}

/**
 * Deterministic transition plan connecting an outgoing track to an incoming track.
 * Nullable fields indicate data was unavailable or ineligible; values are never fabricated.
 */
data class TransitionPlan(
    val outgoingSongId: String,
    val incomingSongId: String,
    val type: TransitionType,
    val confidence: AnalysisConfidence,
    val outgoingCueMs: Long,
    val incomingCueMs: Long,
    val transitionDurationMs: Long,
    val tempoMatchMode: TempoMatchMode = TempoMatchMode.NONE,
    val incomingTempoRatio: Float? = null,
    val effectiveOutgoingBpm: Float? = null,
    val effectiveIncomingBpm: Float? = null,
    val camelotScore: Float? = null,
    val energyDelta: Float? = null,
    val phraseAligned: Boolean = false,
    val eqBassSwapProgress: Float? = null,
    val fallbackReason: String? = null,
)
