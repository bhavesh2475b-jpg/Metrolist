/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.automix.AutomixAnalysisStore
import com.metrolist.shared.automix.AutomixBandProcessor
import com.metrolist.shared.automix.AutomixEnvelopeCollector
import com.metrolist.shared.settings.Settings
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Per-player Media3 PCM16 AudioProcessor powering on-device Automix analysis and real-time
 * 3-band frequency staging, loudness smoothing, and beat-synced vocal echo tails.
 * Zero-copy passthrough whenever Automix is disabled and inactive.
 */
@OptIn(UnstableApi::class)
internal class AutomixAudioProcessor : BaseAudioProcessor() {
    data class StageParams(
        val active: Boolean = false,
        val lowGain: Float = 1f,
        val midGain: Float = 1f,
        val highGain: Float = 1f,
        val loudnessGain: Float = 1f,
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
        val recordLoopBuffer: Boolean = false,
        val beatDelaySeconds: Double = 0.5,
    )

    @Volatile var songId: String? = null
        set(value) {
            if (field != value) {
                flushProfile()
                field = value
                resetCollectorLocked(value)
            }
        }

    @Volatile var durationSeconds: Double = 0.0

    @Volatile var stageParams: StageParams = StageParams()

    private var bandProcessor: AutomixBandProcessor? = null
    private var collector: AutomixEnvelopeCollector? = null
    private var samples = ShortArray(0)
    private var pendingInput = AudioProcessor.EMPTY_BUFFER
    private var pendingOutput = AudioProcessor.EMPTY_BUFFER
    private val passthrough = PassthroughView()
    private var configuredFormat = AudioProcessor.AudioFormat.NOT_SET
    private var lastSavedFrames = 0

    fun flushProfile() {
        val current = collector ?: return
        val frames = current.capturedFrames
        if (frames < 16 || frames <= lastSavedFrames) return
        val frameSeconds = bandProcessor?.frameSeconds ?: 0.01
        val duration = durationSeconds.takeIf { it > 1.0 } ?: (frames * frameSeconds)
        val snap = current.snapshot(duration)
        if (snap.hasCapturedAudio) {
            AutomixAnalysisStore.saveProfile(snap)
            lastSavedFrames = snap.capturedFrames
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        configuredFormat = inputAudioFormat
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.sampleRate <= 0) {
            bandProcessor = null
            collector = null
            return AudioProcessor.AudioFormat.NOT_SET
        }
        bandProcessor = AutomixBandProcessor(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        resetCollectorLocked(songId)
        return inputAudioFormat
    }

    private fun resetCollectorLocked(id: String?) {
        lastSavedFrames = 0
        val bp = bandProcessor
        collector =
            if (!id.isNullOrBlank() && bp != null && configuredFormat.sampleRate > 0) {
                AutomixEnvelopeCollector(
                    songId = id,
                    sampleRate = configuredFormat.sampleRate,
                    hopLength = bp.hopFrames,
                )
            } else {
                null
            }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (pendingOutput.hasRemaining()) return
        if (pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            pendingInput.position(pendingInput.limit())
            pendingInput = AudioProcessor.EMPTY_BUFFER
            pendingOutput = AudioProcessor.EMPTY_BUFFER
        }
        val size = inputBuffer.remaining()
        if (size == 0) return

        val stage = stageParams
        val capturing = Settings.shared.automixEnabled && collector != null
        val bp = bandProcessor
        if (bp == null || (!stage.active && !capturing)) {
            pendingInput = inputBuffer
            pendingOutput = passthrough.of(inputBuffer)
            return
        }

        val count = size / 2
        if (samples.size < count) samples = ShortArray(count)
        inputBuffer.asShortBuffer().get(samples, 0, count)
        inputBuffer.position(inputBuffer.limit())

        if (stage.active) {
            val beatDelaySamples = (configuredFormat.sampleRate * stage.beatDelaySeconds.coerceIn(0.18, 0.9)).roundToInt()
            bp.processPcm16(
                samples = samples,
                sampleCount = count,
                targetLowGain = stage.lowGain,
                targetMidGain = stage.midGain,
                targetHighGain = stage.highGain,
                targetLoudnessGain = stage.loudnessGain,
                targetEchoSend = stage.echoSend,
                beatDelaySamples = beatDelaySamples,
                collector = collector.takeIf { capturing },
                targetEchoFeedback = stage.echoFeedback,
                targetReverbSend = stage.reverbSend,
                targetLowPassMix = stage.lowPassMix,
                targetLoopAmount = stage.loopAmount,
                loopBeatFraction = stage.loopBeatFraction,
                targetRewindAmount = stage.rewindAmount,
                recordLoopBuffer = stage.recordLoopBuffer,
                targetHighPassMix = stage.highPassMix,
                targetPitchGlideRate = stage.pitchGlideRate,
                rewindMaxSpeed = stage.rewindMaxSpeed,
                targetDubFeedbackTone = stage.dubFeedbackTone,
            )
            val output = replaceOutputBuffer(size)
            output.asShortBuffer().put(samples, 0, count)
            output.position(count * 2)
            output.flip()
        } else {
            collector?.let { bp.analyzePcm16(samples, count, it) }
            // Periodically publish partial captured envelopes so preload analysis uses live audio.
            val current = collector
            if (current != null && current.capturedFrames - lastSavedFrames >= 40) {
                val snap = current.snapshot(durationSeconds.takeIf { it > 1.0 } ?: 180.0)
                AutomixAnalysisStore.saveProfile(snap)
                lastSavedFrames = snap.capturedFrames
            }
            // Audio was not modified; emit buffer unmodified into output.
            val output = replaceOutputBuffer(size)
            output.asShortBuffer().put(samples, 0, count)
            output.position(count * 2)
            output.flip()
        }
    }

    override fun getOutput(): ByteBuffer {
        if (pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            super.getOutput()
            return pendingOutput
        }
        return super.getOutput()
    }

    override fun isEnded(): Boolean = super.isEnded() && !pendingOutput.hasRemaining()

    override fun onQueueEndOfStream() {
        flushProfile()
        if (!pendingOutput.hasRemaining() && pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            pendingInput.position(pendingInput.limit())
            pendingInput = AudioProcessor.EMPTY_BUFFER
            pendingOutput = AudioProcessor.EMPTY_BUFFER
        }
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        bandProcessor?.reset()
    }

    override fun onReset() {
        flushProfile()
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        passthrough.reset()
        bandProcessor = null
        collector = null
        configuredFormat = AudioProcessor.AudioFormat.NOT_SET
        stageParams = StageParams()
    }
}
