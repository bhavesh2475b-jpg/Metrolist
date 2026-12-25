package com.metrolist.android.playback

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.metrolist.shared.playback.automix.AnalysisCoverage
import com.metrolist.shared.playback.automix.AutomixPcmSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Bounded offline `MediaExtractor` + `MediaCodec` pre-decoder for analyzing queued
 * incoming tracks from local cached/downloaded audio files WITHOUT triggering extra
 * network requests or downloading entire tracks.
 *
 * Strictly rejects remote HTTP(S) URLs and honestly reports unsupported codecs,
 * missing audio tracks, insufficient PCM, and SABR-only streams.
 */
internal class AutomixOfflineDecoder(
    private val context: Context,
    private val maxDecodeDurationMs: Long = DEFAULT_MAX_DECODE_DURATION_MS,
    private val minDecodeDurationMs: Long = DEFAULT_MIN_DECODE_DURATION_MS,
    private val targetMaxSampleRateHz: Int = AutomixPcmCaptureStore.DEFAULT_TARGET_MAX_SAMPLE_RATE_HZ,
    private val logger: (tag: String, message: String) -> Unit = { tag, msg ->
        try {
            Log.i(tag, msg)
        } catch (_: RuntimeException) {
            // Ignored in plain JVM unit tests.
        }
    },
) {
    sealed class DecodeResult {
        data class Success(
            val source: AutomixPcmSource,
            val decodedDurationMs: Long,
            val mimeType: String,
        ) : DecodeResult()

        data class Failure(
            val reason: String,
        ) : DecodeResult()
    }

    suspend fun decodeLocalAudioPrefix(
        trackId: String,
        localUriOrPath: String,
        expectedTrackDurationMs: Long = 0L,
    ): DecodeResult =
        withContext(Dispatchers.IO) {
            if (trackId.isBlank() || localUriOrPath.isBlank()) {
                return@withContext DecodeResult.Failure("blank_track_or_path")
            }
            val lower = localUriOrPath.lowercase()
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                return@withContext DecodeResult.Failure("remote_stream_not_cached")
            }

            logger("AUTOMIX_ANALYSIS", "incoming_analysis_started trackId=$trackId source=local_cache_offline_decode")

            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                if (lower.startsWith("content://")) {
                    extractor.setDataSource(context, Uri.parse(localUriOrPath), null)
                } else {
                    val filePath = if (lower.startsWith("file://")) Uri.parse(localUriOrPath).path ?: localUriOrPath else localUriOrPath
                    val file = File(filePath)
                    if (!file.exists() || !file.isFile || file.length() <= 0L) {
                        return@withContext DecodeResult.Failure("no_local_cached_file")
                    }
                    extractor.setDataSource(file.absolutePath)
                }

                var audioTrackIndex = -1
                var audioFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        audioTrackIndex = i
                        audioFormat = fmt
                        break
                    }
                }
                if (audioTrackIndex < 0 || audioFormat == null) {
                    return@withContext DecodeResult.Failure("no_audio_track")
                }

                val mimeType = audioFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext DecodeResult.Failure("missing_mime_type")
                extractor.selectTrack(audioTrackIndex)

                codec =
                    try {
                        MediaCodec.createDecoderByType(mimeType)
                    } catch (e: Exception) {
                        return@withContext DecodeResult.Failure("unsupported_mime_or_codec:$mimeType")
                    }

                codec.configure(audioFormat, null, null, 0)
                codec.start()

                val sampleRateHz = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
                val channelCount = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                val decimation = max(1, (sampleRateHz + targetMaxSampleRateHz - 1) / targetMaxSampleRateHz)
                val outRate = max(1, sampleRateHz / decimation)
                val maxOutSamples = ((outRate * maxDecodeDurationMs) / 1_000L).toInt().coerceAtLeast(outRate)
                val pcmOut = ShortArray(maxOutSamples)
                var outWrite = 0
                var decimationCounter = 0

                val bufferInfo = MediaCodec.BufferInfo()
                var sawInputEos = false
                var sawOutputEos = false
                val maxDurationUs = maxDecodeDurationMs * 1_000L
                val ctx = currentCoroutineContext()

                while (!sawOutputEos && outWrite < maxOutSamples) {
                    ctx.ensureActive()

                    if (!sawInputEos) {
                        val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                        if (inIndex >= 0) {
                            val inBuffer = codec.getInputBuffer(inIndex)
                            if (inBuffer != null) {
                                val sampleSize = extractor.readSampleData(inBuffer, 0)
                                val sampleTimeUs = extractor.sampleTime
                                if (sampleSize < 0 || (sampleTimeUs >= maxDurationUs && sampleTimeUs >= 0L)) {
                                    codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    sawInputEos = true
                                } else {
                                    codec.queueInputBuffer(inIndex, 0, sampleSize, sampleTimeUs.coerceAtLeast(0L), 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    when {
                        outIndex >= 0 -> {
                            val outBuffer = codec.getOutputBuffer(outIndex)
                            if (outBuffer != null && bufferInfo.size > 0) {
                                outBuffer.position(bufferInfo.offset)
                                outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                val shortBuf = outBuffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val totalShorts = shortBuf.remaining()
                                val frames = totalShorts / channelCount
                                var f = 0
                                while (f < frames && outWrite < maxOutSamples) {
                                    val keep = decimationCounter == 0
                                    decimationCounter++
                                    if (decimationCounter >= decimation) decimationCounter = 0
                                    if (keep) {
                                        var sum = 0
                                        for (ch in 0 until channelCount) {
                                            sum += shortBuf.get(f * channelCount + ch).toInt()
                                        }
                                        pcmOut[outWrite++] =
                                            (sum / channelCount)
                                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                                .toShort()
                                    }
                                    f++
                                }
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                sawOutputEos = true
                            }
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            // Output format changes are handled cleanly using configured PCM16 dimensions.
                        }
                    }
                }

                val decodedDurationMs = (outWrite * 1_000L) / outRate
                if (decodedDurationMs < minDecodeDurationMs) {
                    val reason = "insufficient_pcm:${decodedDurationMs}ms<${minDecodeDurationMs}ms"
                    logger("AUTOMIX_ANALYSIS", "incoming_analysis_failed trackId=$trackId reason=$reason")
                    return@withContext DecodeResult.Failure(reason)
                }

                val trimmed = if (outWrite == pcmOut.size) pcmOut else pcmOut.copyOf(outWrite)
                val coverage =
                    if (expectedTrackDurationMs > 0L && decodedDurationMs >= expectedTrackDurationMs - 1_500L) {
                        AnalysisCoverage.FULL_TRACK
                    } else {
                        AnalysisCoverage.PARTIAL_WINDOW
                    }
                logger(
                    "AUTOMIX_ANALYSIS",
                    "incoming_analysis_completed trackId=$trackId mime=$mimeType decodedMs=$decodedDurationMs " +
                        "sr=$outRate coverage=$coverage",
                )
                DecodeResult.Success(
                    source =
                        AutomixPcmSource(
                            samples = trimmed,
                            sampleRateHz = outRate,
                            channelCount = 1,
                            totalTrackDurationMs = if (expectedTrackDurationMs > 0L) expectedTrackDurationMs else decodedDurationMs,
                            coverage = coverage,
                            sourceLabel = "offline_local_cache_$mimeType",
                        ),
                    decodedDurationMs = decodedDurationMs,
                    mimeType = mimeType,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val reason = "decoder_error:${error::class.simpleName}:${error.message}"
                logger("AUTOMIX_ANALYSIS", "incoming_analysis_failed trackId=$trackId reason=$reason")
                DecodeResult.Failure(reason)
            } finally {
                try {
                    codec?.stop()
                } catch (_: Exception) {
                }
                try {
                    codec?.release()
                } catch (_: Exception) {
                }
                try {
                    extractor.release()
                } catch (_: Exception) {
                }
            }
        }

    companion object {
        const val DEFAULT_MAX_DECODE_DURATION_MS = 28_000L
        const val DEFAULT_MIN_DECODE_DURATION_MS = 6_000L
        private const val TIMEOUT_US = 10_000L
    }
}
