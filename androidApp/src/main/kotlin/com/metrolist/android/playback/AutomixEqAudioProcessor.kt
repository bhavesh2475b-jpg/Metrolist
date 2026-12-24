package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.playback.automix.AutomixDjEqFilter
import com.metrolist.shared.playback.automix.DjEqGains
import java.nio.ByteBuffer

/**
 * Per-deck Media3 [AudioProcessor] applying smooth three-band DJ EQ automation
 * during Automix transitions while bypassing with zero copy whenever [targetGains]
 * is identity or the stream is not PCM16.
 */
@OptIn(UnstableApi::class)
internal class AutomixEqAudioProcessor : BaseAudioProcessor() {
    @Volatile var targetGains: DjEqGains = DjEqGains.IDENTITY

    private var filter: AutomixDjEqFilter? = null
    private var samples = ShortArray(0)
    private var pendingInput = AudioProcessor.EMPTY_BUFFER
    private var pendingOutput = AudioProcessor.EMPTY_BUFFER
    private val passthrough = PassthroughView()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            filter = null
            return AudioProcessor.AudioFormat.NOT_SET
        }
        filter = AutomixDjEqFilter(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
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

        val eq = filter
        val target = targetGains
        if (eq == null || eq.canBypassPcm16(target)) {
            pendingInput = inputBuffer
            pendingOutput = passthrough.of(inputBuffer)
            return
        }

        val count = size / 2
        if (samples.size < count) samples = ShortArray(count)
        inputBuffer.asShortBuffer().get(samples, 0, count)
        inputBuffer.position(inputBuffer.limit())

        eq.processPcm16(samples, count, target)

        val output = replaceOutputBuffer(count * 2)
        output.asShortBuffer().put(samples, 0, count)
        output.position(count * 2)
        output.flip()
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
        filter?.reset()
    }

    override fun onReset() {
        pendingInput = AudioProcessor.EMPTY_BUFFER
        pendingOutput = AudioProcessor.EMPTY_BUFFER
        passthrough.reset()
        filter = null
        targetGains = DjEqGains.IDENTITY
    }
}
