/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.metrolist.shared.automix.AutomixAnalysisStore
import com.metrolist.shared.automix.AutomixBandProcessor
import com.metrolist.shared.automix.AutomixEngine
import com.metrolist.shared.automix.AutomixEnvelopeCollector
import com.metrolist.shared.automix.AutomixKeyCollector
import com.metrolist.shared.automix.AutomixTempoSource
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.playback.PlaybackResource
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Headless ExoPlayer analyzer that decodes a representative groove window directly into
 * [AutomixBandProcessor] and [AutomixEnvelopeCollector] with no AudioTrack, no audio focus,
 * and no real-time pacing. Runs one scan at a time and persists the resulting
 * [AutomixTempoSource.PRE_SCANNED] profile and BPM cache entry in [AutomixAnalysisStore].
 */
@OptIn(UnstableApi::class)
internal class AutomixPreScanner(
    private val context: Context,
    private val httpClient: HttpClient,
) {
    companion object {
        private const val TAG = "AutomixPreScanner"
        private const val PRE_SCAN_WINDOW_SECONDS = 45.0
        private const val PRE_SCAN_OFFSET_FRACTION = 0.28
        private const val PRE_SCAN_MIN_DURATION_FOR_OFFSET_SECONDS = 80.0
        private const val PRE_SCAN_TIMEOUT_MS = 22_000L
        private const val PRE_SCAN_FRAME_SECONDS = 0.01
        private const val MIN_VALID_SECONDS = 4.0
    }

    private val scanMutex = Mutex()
    private val disabledOffload =
        AudioOffloadPreferences
            .Builder()
            .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
            .build()

    suspend fun preScan(
        songId: String,
        resource: PlaybackResource,
        durationSeconds: Double,
    ): Boolean {
        if (songId.isBlank()) return false
        val analyzeKey = Settings.shared.automixKeyAnalysis
        if (isAlreadyPreScanned(songId, analyzeKey)) return true
        return scanMutex.withLock {
            if (isAlreadyPreScanned(songId, analyzeKey)) return@withLock true
            runScan(songId, resource, durationSeconds, analyzeKey)
        }
    }

    private fun isAlreadyPreScanned(
        songId: String,
        analyzeKey: Boolean,
    ): Boolean =
        AutomixAnalysisStore.hasPreScannedTempo(songId) &&
            (!analyzeKey || AutomixAnalysisStore.hasPreScannedKey(songId))

    private suspend fun runScan(
        songId: String,
        resource: PlaybackResource,
        durationSeconds: Double,
        analyzeKey: Boolean,
    ): Boolean {
        val resolvedDuration =
            durationSeconds.takeIf { it > 1.0 }
                ?: resource.durationSeconds?.toDouble()?.takeIf { it > 1.0 }
                ?: 180.0
        val seekMs =
            if (resolvedDuration >= PRE_SCAN_MIN_DURATION_FOR_OFFSET_SECONDS) {
                (resolvedDuration * PRE_SCAN_OFFSET_FRACTION * 1_000.0).toLong()
            } else {
                0L
            }
        val capture = SilentEnvelopeCapture(songId, analyzeKey)
        val completed = CompletableDeferred<Boolean>()
        val outputProvider =
            SilentCaptureAudioOutputProvider(
                capture = capture,
                onTargetReached = { completed.complete(true) },
            )
        var player: ExoPlayer? = null
        var listener: Player.Listener? = null
        try {
            val createdPlayer =
                withContext(Dispatchers.Main.immediate) {
                    val renderersFactory =
                        object : DefaultRenderersFactory(context) {
                            override fun buildAudioSink(
                                context: Context,
                                enableFloatOutput: Boolean,
                                enableAudioOutputPlaybackParameters: Boolean,
                            ): AudioSink =
                                DefaultAudioSink
                                    .Builder(context)
                                    .setEnableFloatOutput(false)
                                    .setEnableAudioOutputPlaybackParameters(false)
                                    .setAudioOutputProvider(outputProvider)
                                    .build()

                            override fun buildAudioRenderers(
                                context: Context,
                                extensionRendererMode: Int,
                                mediaCodecSelector: MediaCodecSelector,
                                enableDecoderFallback: Boolean,
                                audioSink: AudioSink,
                                eventHandler: Handler,
                                eventListener: AudioRendererEventListener,
                                out: ArrayList<Renderer>,
                            ) {
                                val startIndex = out.size
                                super.buildAudioRenderers(
                                    context,
                                    EXTENSION_RENDERER_MODE_OFF,
                                    mediaCodecSelector,
                                    enableDecoderFallback,
                                    audioSink,
                                    eventHandler,
                                    eventListener,
                                    out,
                                )
                                out.add(
                                    startIndex,
                                    OffloadDeferringLibopusAudioRenderer(
                                        eventHandler = eventHandler,
                                        eventListener = eventListener,
                                        audioSink = audioSink,
                                        offloadPreferences = { disabledOffload },
                                    ),
                                )
                            }
                        }
                    ExoPlayer
                        .Builder(context, renderersFactory)
                        .build()
                        .also { exo ->
                            exo.setAudioAttributes(
                                AudioAttributes
                                    .Builder()
                                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                                    .setUsage(C.USAGE_MEDIA)
                                    .build(),
                                false,
                            )
                            exo.trackSelectionParameters =
                                exo.trackSelectionParameters
                                    .buildUpon()
                                    .setAudioOffloadPreferences(disabledOffload)
                                    .build()
                            exo.volume = 0f
                            val l =
                                object : Player.Listener {
                                    override fun onPlaybackStateChanged(playbackState: Int) {
                                        if (playbackState == Player.STATE_ENDED) {
                                            completed.complete(true)
                                        }
                                    }

                                    override fun onPlayerError(error: PlaybackException) {
                                        Timber.tag(TAG).d(error, "Pre-scan error for %s", songId)
                                        completed.complete(false)
                                    }
                                }
                            listener = l
                            exo.addListener(l)
                            val mediaSource =
                                buildAudioMediaSource(
                                    context = context,
                                    resource = resource,
                                    httpClient = httpClient,
                                    deferStart = false,
                                    initialPositionMs = seekMs,
                                )
                            exo.setMediaSource(mediaSource, seekMs)
                            exo.prepare()
                            exo.playWhenReady = true
                        }
                }
            player = createdPlayer

            withTimeoutOrNull(PRE_SCAN_TIMEOUT_MS) {
                completed.await()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.tag(TAG).d(e, "Pre-scan failed for %s", songId)
        } finally {
            withContext(Dispatchers.Main.immediate) {
                player?.let { exo ->
                    listener?.let(exo::removeListener)
                    exo.playWhenReady = false
                    exo.stop()
                    exo.release()
                }
            }
        }

        val profile = capture.snapshot(resolvedDuration) ?: return false
        val capturedSeconds = profile.capturedFrames * profile.frameSeconds
        if (!profile.hasCapturedAudio || capturedSeconds < MIN_VALID_SECONDS) {
            return false
        }
        AutomixAnalysisStore.saveProfile(profile)
        val tempo =
            withContext(Dispatchers.Default) {
                AutomixEngine.estimateTrackTempo(profile)
            } ?: return false
        AutomixAnalysisStore.saveCachedTempo(songId, tempo)
        val keyEstimate =
            if (analyzeKey) {
                withContext(Dispatchers.Default) {
                    capture.buildKeyEstimate()
                }?.also { AutomixAnalysisStore.saveCachedKey(songId, it) }
            } else {
                null
            }
        Timber.tag(TAG).d(
            "Pre-scanned %s: %.1f BPM (conf=%.2f, %.1fs), key=%s (%s)",
            songId,
            tempo.bpm,
            tempo.confidence,
            capturedSeconds,
            keyEstimate?.camelotCode ?: "off",
            keyEstimate?.keyName ?: "n/a",
        )
        return true
    }

    private class SilentEnvelopeCapture(
        private val songId: String,
        private val analyzeKey: Boolean,
    ) {
        private val lock = Any()
        private var sampleRate = 0
        private var channels = 0
        private var bandProcessor: AutomixBandProcessor? = null
        private var collector: AutomixEnvelopeCollector? = null
        private var keyCollector: AutomixKeyCollector? = null
        private var samples = ShortArray(0)
        private var writtenFrames = 0L

        fun configure(
            sr: Int,
            ch: Int,
        ) {
            synchronized(lock) {
                if (sampleRate == sr && channels == ch && bandProcessor != null) return
                sampleRate = sr
                channels = ch
                val bp = AutomixBandProcessor(sr, ch, frameDurationSeconds = PRE_SCAN_FRAME_SECONDS)
                bandProcessor = bp
                if (collector == null) {
                    collector =
                        AutomixEnvelopeCollector(
                            songId = songId,
                            sampleRate = sr,
                            hopLength = bp.hopFrames,
                            source = AutomixTempoSource.PRE_SCANNED,
                        )
                }
                if (analyzeKey && keyCollector == null) {
                    keyCollector =
                        AutomixKeyCollector(
                            songId = songId,
                            sampleRate = sr,
                            channels = ch,
                            source = AutomixTempoSource.PRE_SCANNED,
                        )
                }
            }
        }

        fun consume(
            buffer: ByteBuffer,
            expectedSampleRate: Int,
            expectedChannels: Int,
        ): Pair<Long, Boolean> {
            val remaining = buffer.remaining()
            if (remaining < 2) return 0L to false
            val sampleCount = remaining / 2
            synchronized(lock) {
                val bp = bandProcessor ?: return 0L to false
                val col = collector ?: return 0L to false
                if (sampleRate != expectedSampleRate || channels != expectedChannels) {
                    return writtenFrames to false
                }
                if (samples.size < sampleCount) {
                    samples = ShortArray(sampleCount)
                }
                val prevOrder = buffer.order()
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                buffer.asShortBuffer().get(samples, 0, sampleCount)
                buffer.order(prevOrder)
                buffer.position(buffer.position() + sampleCount * 2)

                bp.analyzePcm16(samples, sampleCount, col)
                keyCollector?.consumePcm16(samples, sampleCount)
                writtenFrames += sampleCount / expectedChannels.coerceAtLeast(1)
                val targetFrames = (expectedSampleRate * PRE_SCAN_WINDOW_SECONDS).toLong()
                val reached = writtenFrames >= targetFrames || col.isFull
                return writtenFrames to reached
            }
        }

        fun snapshot(durationSeconds: Double) =
            synchronized(lock) {
                collector?.snapshot(durationSeconds)
            }

        fun buildKeyEstimate() =
            synchronized(lock) {
                keyCollector?.buildEstimate()
            }
    }

    private class SilentCaptureAudioOutputProvider(
        private val capture: SilentEnvelopeCapture,
        private val onTargetReached: () -> Unit,
    ) : AudioOutputProvider {
        override fun getFormatSupport(formatConfig: AudioOutputProvider.FormatConfig): AudioOutputProvider.FormatSupport {
            val format: Format = formatConfig.format
            val supported =
                format.sampleMimeType == MimeTypes.AUDIO_RAW &&
                    format.pcmEncoding == C.ENCODING_PCM_16BIT &&
                    format.sampleRate > 0 &&
                    format.channelCount in 1..2
            return if (supported) {
                AudioOutputProvider.FormatSupport
                    .Builder()
                    .setFormatSupportLevel(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY)
                    .setIsFormatSupportedForOffload(false)
                    .setIsGaplessSupportedForOffload(false)
                    .setIsSpeedChangeSupportedForOffload(false)
                    .build()
            } else {
                AudioOutputProvider.FormatSupport.UNSUPPORTED
            }
        }

        override fun getOutputConfig(formatConfig: AudioOutputProvider.FormatConfig): AudioOutputProvider.OutputConfig {
            val format = formatConfig.format
            if (format.sampleMimeType != MimeTypes.AUDIO_RAW ||
                format.pcmEncoding != C.ENCODING_PCM_16BIT ||
                format.sampleRate <= 0 ||
                format.channelCount !in 1..2
            ) {
                throw AudioOutputProvider.ConfigurationException("Unsupported pre-scan format: ${format.sampleMimeType}")
            }
            val rawMask = Util.getAudioTrackChannelConfig(format.channelCount)
            val channelMask = if (rawMask != AudioFormat.CHANNEL_INVALID) rawMask else AudioFormat.CHANNEL_OUT_STEREO
            val bytesPerFrame = Util.getPcmFrameSize(C.ENCODING_PCM_16BIT, format.channelCount).coerceAtLeast(2)
            val bufferSize = (format.sampleRate / 4).coerceAtLeast(1024) * bytesPerFrame
            return AudioOutputProvider.OutputConfig
                .Builder()
                .setEncoding(C.ENCODING_PCM_16BIT)
                .setSampleRate(format.sampleRate)
                .setChannelMask(channelMask)
                .setBufferSize(bufferSize)
                .setAudioAttributes(formatConfig.audioAttributes)
                .setAudioSessionId(formatConfig.audioSessionId)
                .setIsTunneling(false)
                .setIsOffload(false)
                .setUsePlaybackParameters(false)
                .setUseOffloadGapless(false)
                .setOriginalMimeType(formatConfig.originalMimeType)
                .build()
        }

        override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
            val channels = Integer.bitCount(config.channelMask).coerceIn(1, 2)
            capture.configure(config.sampleRate, channels)
            return SilentCaptureAudioOutput(config, channels, capture, onTargetReached)
        }

        override fun addListener(listener: AudioOutputProvider.Listener) = Unit

        override fun removeListener(listener: AudioOutputProvider.Listener) = Unit

        override fun release() = Unit
    }

    private class SilentCaptureAudioOutput(
        private val config: AudioOutputProvider.OutputConfig,
        private val channels: Int,
        private val capture: SilentEnvelopeCapture,
        private val onTargetReached: () -> Unit,
    ) : AudioOutput {
        private val bytesPerFrame = Util.getPcmFrameSize(C.ENCODING_PCM_16BIT, channels).coerceAtLeast(2)
        @Volatile private var writtenPositionUs = 0L
        @Volatile private var playbackParameters = PlaybackParameters.DEFAULT
        @Volatile private var notified = false

        override fun play() = Unit

        override fun pause() = Unit

        override fun write(
            buffer: ByteBuffer,
            encodedAccessUnitCount: Int,
            presentationTimeUs: Long,
        ): Boolean {
            val (frames, reached) = capture.consume(buffer, config.sampleRate, channels)
            writtenPositionUs = (frames * 1_000_000L) / config.sampleRate.coerceAtLeast(1)
            if (reached && !notified) {
                notified = true
                onTargetReached()
            }
            return true
        }

        override fun flush() = Unit

        override fun stop() = Unit

        override fun release() = Unit

        override fun setVolume(volume: Float) = Unit

        override fun isOffloadedPlayback(): Boolean = false

        override fun getAudioSessionId(): Int = config.audioSessionId

        override fun getSampleRate(): Int = config.sampleRate

        override fun getBufferSizeInFrames(): Long = (config.bufferSize / bytesPerFrame).toLong()

        override fun getPositionUs(): Long = writtenPositionUs

        override fun getPlaybackParameters(): PlaybackParameters = playbackParameters

        override fun isStalled(): Boolean = false

        override fun addListener(listener: AudioOutput.Listener) = Unit

        override fun removeListener(listener: AudioOutput.Listener) = Unit

        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            this.playbackParameters = playbackParameters
        }

        override fun setOffloadDelayPadding(
            delayInFrames: Int,
            paddingInFrames: Int,
        ) = Unit

        override fun setOffloadEndOfStream() = Unit

        override fun attachAuxEffect(effectId: Int) = Unit

        override fun setAuxEffectSendLevel(level: Float) = Unit

        override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) = Unit
    }
}
