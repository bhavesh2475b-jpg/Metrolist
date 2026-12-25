package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Zero-copy pass-through Media3 [AudioProcessor] that taps real decoded PCM16 audio
 * from an ExoPlayer instance (`PRIMARY` or `NEXT`) into [AutomixPcmCaptureStore].
 *
 * Guarantees:
 * - Never alters, delays, or allocates downstream output buffers.
 * - Complete no-op when [captureEnabled] is `false` or [activeTrackId] is null.
 * - Records unsupported encodings explicitly rather than silently fabricating data.
 */
@OptIn(UnstableApi::class)
internal class AutomixPcmTapAudioProcessor(
    val playerRole: String,
    private val captureStore: AutomixPcmCaptureStore = AutomixPcmCaptureStore.shared,
) : BaseAudioProcessor() {
    @Volatile var captureEnabled: Boolean = false

    @Volatile var activeTrackId: String? = null

    @Volatile private var lastTimestampUs: Long = -1L

    private var scratch = ShortArray(0)
    private var configuredFormat = AudioProcessor.AudioFormat.NOT_SET
    private var pendingInput = AudioProcessor.EMPTY_BUFFER
    private var pendingOutput = AudioProcessor.EMPTY_BUFFER
    private val passthrough = PassthroughView()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        configuredFormat = inputAudioFormat
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            val trackId = activeTrackId
            if (captureEnabled && !trackId.isNullOrBlank()) {
                captureStore.recordUnsupportedEncoding(trackId, playerRole, inputAudioFormat.encoding)
            }
            return AudioProcessor.AudioFormat.NOT_SET
        }
        return inputAudioFormat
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

        val trackId = activeTrackId
        if (captureEnabled && !trackId.isNullOrBlank() && configuredFormat.encoding == C.ENCODING_PCM_16BIT) {
            val count = size / 2
            if (count > 0) {
                if (scratch.size < count) scratch = ShortArray(count)
                val readView = inputBuffer.duplicate()
                readView.asShortBuffer().get(scratch, 0, count)
                captureStore.writeInterleavedPcm16(
                    trackId = trackId,
                    playerRole = playerRole,
                    samples = scratch,
                    sampleCount = count,
                    sampleRateHz = configuredFormat.sampleRate,
                    channelCount = configuredFormat.channelCount,
                    timestampUs = lastTimestampUs,
                )
            }
        }

        // Always pass the exact untouched input buffer downstream with zero copy.
        pendingInput = inputBuffer
        pendingOutput = passthrough.of(inputBuffer)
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
        if (!pendingOutput.hasRemaining() && pendingInput !== AudioProcessor.EMPTY_BUFFER) {
            pendingInput.position(pendingInput.limit())
            pendingInput = AudioProcessor.EMPTY_BUFFER
            pendingOutput = AudioProcessor.EMPTY_BUFFER
        }
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        if (streamMetadata.positionOffsetUs != C.TIME_UNSET) {
            lastTimestampUs = streamMetadata.positionOffsetUs
        }
    }

    override fun onReset() {
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        passthrough.reset()
        configuredFormat = AudioProcessor.AudioFormat.NOT_SET
        lastTimestampUs = -1L
    }
}
