package com.metrolist.android.playback

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.Player
import com.metrolist.android.deviceconnect.AndroidDeviceConnect
import com.metrolist.android.listentogether.AndroidListenTogetherManager
import com.metrolist.innertubex.extraction.strategy.PlaybackClientCatalog
import com.metrolist.shared.api.musicvideo.MusicVideoResolver
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.canSwitchToAudioTrack
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.model.isVideoSong
import com.metrolist.shared.playback.PLAYBACK_FORWARD_PRE_CACHE_COUNT
import com.metrolist.shared.playback.PLAYBACK_PRE_CACHE_DELAY_MS
import com.metrolist.shared.playback.PlaybackCrossfadeController
import com.metrolist.shared.playback.PlaybackCrossfadeSkip
import com.metrolist.shared.playback.SleepTimerController
import com.metrolist.shared.playback.audioQualityOf
import com.metrolist.shared.playback.automix.AutomixConfig
import com.metrolist.shared.playback.automix.AutomixUiState
import com.metrolist.shared.playback.automix.LookaheadQueueSnapshot
import com.metrolist.shared.playback.automix.LookaheadRepeatMode
import com.metrolist.shared.playback.automix.LookaheadTrack
import com.metrolist.shared.playback.ffmpeg.DirectPlaybackCache
import com.metrolist.shared.playback.playbackCrossfadeDurationMs
import com.metrolist.shared.playback.playbackCrossfadeGains
import com.metrolist.shared.playback.playbackCrossfadeProgress
import com.metrolist.shared.playback.songsShareAlbum
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds

internal class AndroidQueueTransitions(
    private val context: Context,
    private val player: AndroidPlaybackPlayer,
    private val scope: CoroutineScope,
    private val audioCacheManager: AudioCacheManager,
    private val musicVideoResolver: MusicVideoResolver,
    private val queue: AndroidQueueCoordinator,
    private val fetchPlaybackResource: suspend (SongItem, Boolean, Boolean) -> PlaybackResource?,
    private val onPreloadFailure: suspend (PlaybackResource, SongItem, Boolean, Throwable) -> Unit,
    private val onAdvance: suspend () -> Unit,
    private val episodeResumePosition: suspend (SongItem, Long) -> Long,
) {
    companion object {
        private const val TAG = "MusicService"
        private const val NEXT_RENDER_WAIT_TIMEOUT_MS = 5_000L
    }

    private data class ForwardPreCacheKey(
        val sessionId: Long,
        val instanceId: Long,
        val upcomingIds: List<String>,
        val cacheSize: Int,
        val clientMode: String,
        val audioQuality: String,
    )

    private data class ForwardPreCacheSettings(
        val cacheSize: Int,
        val clientMode: String,
        val audioQuality: String,
    )

    private var nextTrackPreloadJob: Job? = null
    private var nextTrackPreloadToken: AndroidPlaybackPlayer.PlaybackPreloadToken? = null
    private val nextTrackPreloadResourceState = MutableStateFlow<PlaybackResource?>(null)
    private var nextTrackPreloadResource: PlaybackResource?
        get() = nextTrackPreloadResourceState.value
        set(value) {
            nextTrackPreloadResourceState.value = value
        }
    private var nextTrackPreloadSong: SongItem? = null
    private var nextTrackPreloadSourceSong: SongItem? = null
    private var nextTrackPreloadExpectedInstanceId = 0L
    private var nextTrackPreloadAudioQuality: String? = null
    private var nextTrackPreloadAttempt: NextTrackPreloadAttempt? = null
    private val nextTrackPreloadInvalidation = MutableStateFlow(0L)
    private var crossfadeJob: Job? = null
    var isCrossfading = false
        private set
    private val crossfadeCompletionGuard = CrossfadeCompletionGuard()
    private val crossfadeController = PlaybackCrossfadeController<SongItem>()
    private var crossfadeFramesActive = false
    private var crossfadeSkip: PlaybackCrossfadeSkip? = null
    val crossfadeState: StateFlow<AndroidCrossfadeState?> = crossfadeController.state
    private val offlineDecoder = AutomixOfflineDecoder(context)
    internal val automixCoordinator =
        AndroidAutomixCoordinator(
            scope = scope,
            pcmProvider =
                AndroidAutomixPcmProvider(
                    cachedFullPcm = { trackId ->
                        val song = player.songQueue.value.firstOrNull { it.id == trackId }
                            ?: player.currentSong.value?.takeIf { it.id == trackId }
                        if (song == null) {
                            Log.i("AUTOMIX_ANALYSIS", "incoming_analysis_failed trackId=$trackId reason=song_not_in_queue")
                            null
                        } else {
                            val cached = audioCacheManager.getCachedPlaybackResource(song, touch = false)
                            if (cached == null || cached.url.isBlank()) {
                                Log.i("AUTOMIX_ANALYSIS", "incoming_analysis_failed trackId=$trackId reason=no_local_cached_file")
                                null
                            } else {
                                when (
                                    val decoded =
                                        offlineDecoder.decodeLocalAudioPrefix(
                                            trackId = trackId,
                                            localUriOrPath = cached.url,
                                            expectedTrackDurationMs = ((song.duration ?: 0) * 1_000L).coerceAtLeast(0L),
                                        )
                                ) {
                                    is AutomixOfflineDecoder.DecodeResult.Success -> decoded.source
                                    is AutomixOfflineDecoder.DecodeResult.Failure -> null
                                }
                            }
                        }
                    },
                    partialWindowPcm = { trackId, expectedDurationMs ->
                        when (val result = AutomixPcmCaptureStore.shared.snapshot(trackId, expectedTrackDurationMs = expectedDurationMs)) {
                            is AutomixPcmCaptureStore.CaptureResult.Hit -> {
                                Log.i(
                                    "AUTOMIX_ANALYSIS",
                                    "incoming_analysis_completed trackId=$trackId source=live_tap_${result.playerRole.lowercase()} " +
                                        "capturedMs=${result.capturedDurationMs} sr=${result.source.sampleRateHz} " +
                                        "coverage=${result.source.coverage}",
                                )
                                result.source
                            }
                            is AutomixPcmCaptureStore.CaptureResult.Miss -> {
                                Log.i(
                                    "AUTOMIX_ANALYSIS",
                                    "incoming_analysis_failed trackId=$trackId reason=${result.reason} " +
                                        "samples=${result.capturedSamples} sr=${result.sampleRateHz} role=${result.playerRole}",
                                )
                                null
                            }
                        }
                    },
                ),
            automixEnabled = { Settings.shared.automixEnabled },
            isRemoteLocked = { AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked },
            configProvider = {
                AutomixConfig(
                    enabled = Settings.shared.automixEnabled,
                    transitionDurationMs = (Settings.shared.automixDurationSeconds * 1_000f).toLong(),
                    mixStyle = Settings.shared.automixMixStyle,
                    bpmMatchingEnabled = Settings.shared.automixBpmMatchingEnabled,
                    djEqEnabled = Settings.shared.automixDjEqEnabled,
                    bassSwapEnabled = Settings.shared.automixBassSwapEnabled,
                    crossfadeFallbackEnabled = Settings.shared.automixCrossfadeFallbackEnabled,
                )
            },
        )
    val automixState: StateFlow<AutomixUiState> get() = automixCoordinator.uiState
    private val queuePreCacheScheduler = QueuePreCacheScheduler(scope)
    private val deferredSabrCacheSongs = linkedMapOf<String, SongItem>()
    private val pendingAutomaticCacheSongs = linkedMapOf<String, SongItem>()
    private val cacheRetryPolicy = CacheRetryPolicy(SystemClock::elapsedRealtime)
    private var cacheQueueSessionId: Long? = null
    private var preCacheJob: Job? = null

    fun observe(sleepTimer: SleepTimerController) {
        automixCoordinator.start()
        player.consumePreloadedNext = { consumePreloadedNext(player.currentPlaybackInstanceId) }
        player.skipDuringCrossfade = ::finishCrossfadeForSkip

        scope.launch {
            combine(
                player.songQueue,
                player.currentMediaItemIndex,
                queue.repeatMode,
                snapshotFlow {
                    Triple(
                        AutomixConfig(
                            enabled = Settings.shared.automixEnabled,
                            transitionDurationMs = (Settings.shared.automixDurationSeconds * 1_000f).toLong(),
                            mixStyle = Settings.shared.automixMixStyle,
                            bpmMatchingEnabled = Settings.shared.automixBpmMatchingEnabled,
                            djEqEnabled = Settings.shared.automixDjEqEnabled,
                            bassSwapEnabled = Settings.shared.automixBassSwapEnabled,
                            crossfadeFallbackEnabled = Settings.shared.automixCrossfadeFallbackEnabled,
                        ),
                        Settings.shared.shuffleEnabled,
                        sleepTimer.isStopAfterCurrentSong,
                    )
                },
            ) { songs, currentIndex, repeatMode, flags ->
                val (config, shuffleEnabled, stopAfterCurrent) = flags
                val lookaheadRepeat =
                    when (repeatMode) {
                        Player.REPEAT_MODE_ONE -> LookaheadRepeatMode.ONE
                        Player.REPEAT_MODE_ALL -> LookaheadRepeatMode.ALL
                        else -> LookaheadRepeatMode.OFF
                    }
                val nextSong =
                    nextQueuedIndex(
                        songs.size,
                        currentIndex,
                        repeatMode,
                        queue.playlistPage?.hasMore == true,
                    )?.let(songs::getOrNull)
                Triple(
                    config,
                    nextSong,
                    LookaheadQueueSnapshot(
                        entries =
                            songs.mapIndexed { idx, song ->
                                LookaheadTrack(
                                    entryKey = idx.toLong(),
                                    songId = song.id,
                                    durationMs = ((song.duration ?: 0) * 1000L).coerceAtLeast(0L),
                                )
                            },
                        currentIndex = currentIndex,
                        repeatMode = lookaheadRepeat,
                        shuffleEnabled = shuffleEnabled,
                        stopAfterCurrentSong = stopAfterCurrent,
                    ),
                )
            }.distinctUntilChanged()
                .collectLatest { (_, nextSong, snapshot) ->
                    player.syncAutomixCapture(player.currentSong.value?.id)
                    automixCoordinator.updateIncomingMetadata(
                        title = nextSong?.title,
                        artist = nextSong?.artists?.joinToString(", ") { it.name }?.ifBlank { null },
                    )
                    automixCoordinator.onQueueChanged(snapshot)
                }
        }

        scope.launch {
            nextTrackPreloadTriggers(
                playbackPosition = player.currentPosition,
                currentMediaItemIndex = player.currentMediaItemIndex,
                songQueue = player.songQueue,
                repeatMode = queue.repeatMode,
                invalidation = nextTrackPreloadInvalidation,
                currentPlaybackInstanceId = { player.currentPlaybackInstanceId },
                hasMore = { queue.playlistPage?.hasMore == true },
                stopAfterCurrentSong = { sleepTimer.isStopAfterCurrentSong },
                isPreloadedTargetActive = { instanceId, nextVideoId ->
                    val token = nextTrackPreloadToken
                    token != null && token.queueSongId == nextVideoId &&
                        nextTrackPreloadExpectedInstanceId == instanceId &&
                        player.isPreloadedPlaybackActive(token)
                },
            ).collectLatest { trigger ->
                if (trigger.shouldPreload && trigger.nextVideoId != null) {
                    if (!trigger.hasValidPreload) {
                        while (isCrossfading) delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                        if (nextTrackPreloadToken != null) cancelNextTrackPreload(resetAttempt = false)
                        delay(NEXT_TRACK_PRELOAD_SETTLE_DELAY_MS.milliseconds)
                        scheduleNextTrackPreload(trigger)
                    }
                } else if (nextTrackPreloadToken != null || nextTrackPreloadJob?.isActive == true) {
                    cancelNextTrackPreload()
                }
            }
        }

        scope.launch {
            combine(
                player.currentPosition,
                player.duration,
                player.isPlaying,
            ) { position, duration, isPlaying ->
                Triple(position, duration, isPlaying)
            }.collect { (position, duration, isPlaying) ->
                val songs = player.songQueue.value
                val next =
                    nextQueuedIndex(
                        songs.size,
                        player.currentMediaItemIndex.value,
                        queue.repeatMode.value,
                        queue.playlistPage?.hasMore == true,
                    )?.let(songs::getOrNull)
                        ?: return@collect
                val current = player.currentSong.value
                val isGapless =
                    Settings.shared.crossfadeGapless && songsShareAlbum(current, next)
                val crossfadeDurationMs =
                    playbackCrossfadeDurationMs(
                        enabled = Settings.shared.crossfadeEnabled,
                        preserveSameAlbumGapless = Settings.shared.crossfadeGapless,
                        sameAlbum = isGapless,
                        configuredDurationMs = (Settings.shared.crossfadeDuration * 1_000f).toLong().coerceAtLeast(1_000L),
                        outgoingDurationMs = duration,
                        incomingDurationMs = next.duration?.times(1_000L) ?: duration,
                    )
                val lookaheadRepeat =
                    when (queue.repeatMode.value) {
                        Player.REPEAT_MODE_ONE -> LookaheadRepeatMode.ONE
                        Player.REPEAT_MODE_ALL -> LookaheadRepeatMode.ALL
                        else -> LookaheadRepeatMode.OFF
                    }
                val shouldStart =
                    if (Settings.shared.automixEnabled) {
                        val automixFallbackDurationMs =
                            playbackCrossfadeDurationMs(
                                enabled = Settings.shared.automixCrossfadeFallbackEnabled,
                                preserveSameAlbumGapless = Settings.shared.crossfadeGapless,
                                sameAlbum = isGapless,
                                configuredDurationMs = (Settings.shared.automixDurationSeconds * 1_000f).toLong().coerceAtLeast(1_000L),
                                outgoingDurationMs = duration,
                                incomingDurationMs = next.duration?.times(1_000L) ?: duration,
                            )
                        automixCoordinator.shouldStartTransition(
                            outgoingSongId = current?.id,
                            incomingSongId = next.id,
                            outgoingPositionMs = position,
                            outgoingDurationMs = duration,
                            isPlaying = isPlaying,
                            isCrossfading = isCrossfading || player.fadingOutSongId.value != null,
                            isGapless = isGapless,
                            repeatMode = lookaheadRepeat,
                            stopAfterCurrentSong = sleepTimer.isStopAfterCurrentSong,
                            fallbackCrossfadeEnabled = Settings.shared.automixCrossfadeFallbackEnabled,
                            fallbackCrossfadeDurationMs = automixFallbackDurationMs,
                        )
                    } else {
                        shouldStartAndroidCrossfade(
                            playbackPositionMs = position,
                            durationMs = duration,
                            crossfadeDurationMs = crossfadeDurationMs,
                            isPlaying = isPlaying,
                            crossfadeEnabled = Settings.shared.crossfadeEnabled,
                            // A new fade waits for the previous outgoing tail so it is not cut off.
                            isCrossfading = isCrossfading || player.fadingOutSongId.value != null,
                            repeatMode = queue.repeatMode.value,
                            isGapless = isGapless,
                            stopAfterCurrentSong = sleepTimer.isStopAfterCurrentSong,
                        )
                    }
                if (shouldStart) {
                    Log.i(
                        "AUTOMIX_TRANSITION",
                        "request_start automix=${Settings.shared.automixEnabled} out=${current?.id} in=${next.id} " +
                            "posMs=$position durMs=$duration remainingMs=${duration - position}",
                    )
                    startAndroidCrossfade()
                }
            }
        }

        scope.launch {
            combine(
                player.currentMediaItemIndex,
                player.songQueue,
                player.currentPlaybackResource,
                player.playbackStateFlow,
                nextTrackPreloadResourceState,
            ) { currentIndex, queue, resource, playbackState, preloaded ->
                val currentSongId = queue.getOrNull(currentIndex)?.id
                listOf(resource?.videoId, currentSongId, playbackState, preloaded?.videoId)
            }.combine(queue.repeatMode) { targets, repeat -> targets to repeat }
                .distinctUntilChanged()
                .collect { scheduleQueuePreCache(queue.queueSessionId) }
        }

        scope.launch {
            var previousFadingOutSongId: String? = null
            player.fadingOutSongId.collect { songId ->
                if (songId == null && previousFadingOutSongId != null) scheduleQueuePreCache(queue.queueSessionId)
                previousFadingOutSongId = songId
            }
        }

        scope.launch {
            combine(player.isPlaying, player.currentSong) { playing, song -> playing to song }
                .distinctUntilChanged()
                .collect { (playing, _) -> if (playing) scheduleQueuePreCache(queue.queueSessionId) }
        }

        scope.launch {
            snapshotFlow { Triple(Settings.shared.videoViewerVisible, Settings.shared.crossfadeEnabled, Settings.shared.crossfadeGapless) }
                .distinctUntilChanged()
                .collect { cancelNextTrackPreload() }
        }

        scope.launch {
            snapshotFlow { Settings.shared.maxSongCacheSize }
                .distinctUntilChanged()
                .collect { cacheSize ->
                    // Captures that fit the new limit stay, so the song that plays still fills and reaches the cache.
                    withContext(Dispatchers.IO) {
                        if (cacheSize == 0) {
                            DirectPlaybackCache.clear()
                        } else {
                            DirectPlaybackCache.retainWithin(playbackCaptureBudgetBytes(cacheSize))
                        }
                    }
                    audioCacheManager.sabrPlaybackCache.clear()
                    if (cacheSize == 0) {
                        preCacheJob?.cancel()
                        preCacheJob = null
                        deferredSabrCacheSongs.clear()
                        pendingAutomaticCacheSongs.clear()
                        cancelSongCache()
                    } else {
                        scheduleQueuePreCache(queue.queueSessionId)
                    }
                }
        }

        // Pre-cache up to two upcoming audio tracks independently of renderer preload, including repeat-all wraps and queue moves.
        scope.launch {
            combine(
                combine(player.currentPosition, player.isPlaying) { pos, playing -> playing && pos >= PLAYBACK_PRE_CACHE_DELAY_MS },
                player.currentMediaItemIndex,
                player.songQueue,
                queue.repeatMode,
                PlaybackNetworkStateStore.state.map { it.connected },
            ) { reached, currentIndex, songs, repeatMode, connected ->
                val upcomingIds =
                    if (!reached || !connected) {
                        emptyList()
                    } else {
                        upcomingPreCacheSongs(
                            queue = songs,
                            currentIndex = currentIndex,
                            repeatMode = repeatMode,
                            hasMore = queue.playlistPage?.hasMore == true,
                            maxCount = PLAYBACK_FORWARD_PRE_CACHE_COUNT,
                        ).map { it.id }
                    }
                ForwardPreCacheKey(
                    sessionId = queue.queueSessionId,
                    instanceId = player.currentPlaybackInstanceId,
                    upcomingIds = upcomingIds,
                    cacheSize = Settings.shared.maxSongCacheSize,
                    clientMode = Settings.shared.devtoolsPlaybackClient,
                    audioQuality = Settings.shared.audioQuality,
                )
            }.combine(
                snapshotFlow {
                    ForwardPreCacheSettings(
                        cacheSize = Settings.shared.maxSongCacheSize,
                        clientMode = Settings.shared.devtoolsPlaybackClient,
                        audioQuality = Settings.shared.audioQuality,
                    )
                },
            ) { key, settings ->
                key.copy(
                    cacheSize = settings.cacheSize,
                    clientMode = settings.clientMode,
                    audioQuality = settings.audioQuality,
                )
            }.distinctUntilChanged()
                .collect { key ->
                    if (key.upcomingIds.isEmpty()) {
                        preCacheJob?.cancel()
                        preCacheJob = null
                    } else {
                        scheduleForwardPreCache(key.sessionId, key.instanceId, nextTrackPreloadResource, key.audioQuality)
                    }
                }
        }

        // Fetches the rest of the current stream once playback passes 1/3 of the song, so skipped tracks are not cached needlessly.
        scope.launch {
            combine(
                player.currentPlaybackResource,
                PlaybackNetworkStateStore.state.map { it.connected },
            ) { resource, connected -> cacheableAudioResource(resource)?.takeIf { connected && it.isDirectFile } }
                .distinctUntilChanged()
                .collectLatest { resource ->
                    if (resource == null) return@collectLatest
                    combine(
                        player.isPlaying,
                        player.currentPosition,
                        player.duration,
                    ) { isPlaying, positionMs, durationMs ->
                        val thresholdMs =
                            if (durationMs > 0L) {
                                durationMs / 3L
                            } else {
                                (Settings.shared.historyDuration * 1_000L).toLong()
                            }
                        isPlaying && positionMs >= thresholdMs
                    }.first { it }
                    withContext(Dispatchers.IO) { DirectPlaybackCache.complete(resource) }
                }
        }
    }

    fun scheduleNextTrackPreload(trigger: NextTrackPreloadTrigger) {
        if (trigger.invalidationGeneration != nextTrackPreloadInvalidation.value) return
        if (AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked) return
        val nextVideoId = trigger.nextVideoId ?: return
        val preloadToken = nextTrackPreloadToken
        if (
            preloadToken?.queueSongId == trigger.nextVideoId &&
            nextTrackPreloadExpectedInstanceId == trigger.currentPlaybackInstanceId &&
            player.isPreloadedPlaybackActive(preloadToken)
        ) {
            return
        }
        val sessionId = queue.queueSessionId
        val currentVideoId = player.currentPlaybackResource.value?.videoId ?: return
        val nextSong =
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.takeIf { it.id == trigger.nextVideoId } ?: return
        if (SoundProof.matches(nextSong)) return
        val sourceSong = SongMetadataState.apply(nextSong)
        val wantNextVideo =
            shouldRequestQueueVideo(
                isVideoSong = nextSong.isVideoSong,
                isVideoModeActive = Settings.shared.videoViewerVisible,
                isLocal = nextSong.isLocal || nextSong.id.startsWith("local_"),
                isPodcast = nextSong.isPodcast,
                videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
            )
        val attempt = NextTrackPreloadAttempt(trigger.currentPlaybackInstanceId, nextSong.id, wantNextVideo)
        if (nextTrackPreloadAttempt == attempt) return
        cancelNextTrackPreload(resetAttempt = false)
        nextTrackPreloadAttempt = attempt
        val preloadAudioQuality = Settings.shared.audioQuality
        nextTrackPreloadJob =
            scope.launch {
                if (!isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) return@launch
                val cachedAudio =
                    if (!wantNextVideo && sourceSong.canSwitchToAudioTrack) {
                        audioCacheManager.getCachedPlaybackResource(sourceSong)
                    } else {
                        null
                    }
                val selection =
                    resolveAndroidAudioTrackSelection(
                        sourceSong = sourceSong,
                        positionMs = 0L,
                        wantVideo = wantNextVideo,
                        cachedAudio = cachedAudio,
                        allowCounterpartLookup =
                            canSwapToAudioCounterpart(
                                videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
                                networkConnected = PlaybackNetworkStateStore.current.connected,
                                remotePlaybackActive = AndroidDeviceConnect.manager.remote.isActive,
                                guestPlaybackLocked = AndroidListenTogetherManager.isGuestPlaybackLocked,
                            ),
                        isCounterpartAllowed = { !BlockedContent.isBlocked(it) && !SoundProof.matches(it) },
                        resolveMusicTrack = musicVideoResolver::resolveMusicTrack,
                    )
                var playbackSong = selection.song
                var playbackPositionMs = selection.positionMs
                var resource = selection.cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo, false)
                if (resource == null && playbackSong.id != nextSong.id) {
                    playbackSong = sourceSong
                    playbackPositionMs = 0L
                    resource = cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo, false)
                }
                if (resource == null || !isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) {
                    return@launch
                }
                if (playbackSong.isPodcast && episodeResumePosition(playbackSong, resource.durationSeconds?.times(1000L) ?: 0L) > 0L) {
                    return@launch
                }
                var token =
                    withContext(Dispatchers.IO) {
                        player.prepareNextTrack(
                            resource = resource,
                            expectedCurrentPlaybackInstanceId = trigger.currentPlaybackInstanceId,
                            expectedCurrentVideoId = currentVideoId,
                            startPaused = true,
                            queueSongId = nextSong.id,
                            positionMs = playbackPositionMs,
                            playbackSong = playbackSong,
                            sourceSong = sourceSong,
                            onFailure = preloadFailureHandler(resource, playbackSong, wantNextVideo),
                        )
                    }
                if (token == null && playbackSong.id != nextSong.id) {
                    playbackSong = sourceSong
                    playbackPositionMs = 0L
                    resource = cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo, false) ?: return@launch
                    token =
                        withContext(Dispatchers.IO) {
                            player.prepareNextTrack(
                                resource = resource,
                                expectedCurrentPlaybackInstanceId = trigger.currentPlaybackInstanceId,
                                expectedCurrentVideoId = currentVideoId,
                                startPaused = true,
                                queueSongId = nextSong.id,
                                positionMs = playbackPositionMs,
                                playbackSong = playbackSong,
                                sourceSong = sourceSong,
                                onFailure = preloadFailureHandler(resource, playbackSong, wantNextVideo),
                            )
                        }
                }
                val preparedToken = token ?: return@launch
                if (!isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) {
                    if (player.isPreloadedPlaybackActive(preparedToken)) player.cancelNext()
                    return@launch
                }
                nextTrackPreloadToken = preparedToken
                nextTrackPreloadResource = resource
                nextTrackPreloadSong = playbackSong
                nextTrackPreloadSourceSong = sourceSong
                nextTrackPreloadExpectedInstanceId = trigger.currentPlaybackInstanceId
                nextTrackPreloadAudioQuality = preloadAudioQuality.takeIf { it == Settings.shared.audioQuality }
            }
    }

    private fun scheduleForwardPreCache(
        sessionId: Long,
        expectedInstanceId: Long,
        preloadedNextResource: PlaybackResource?,
        audioQualitySetting: String = Settings.shared.audioQuality,
    ) {
        preCacheJob?.cancel()
        preCacheJob = null
        if (Settings.shared.maxSongCacheSize == 0 || !PlaybackNetworkStateStore.current.connected) return
        if (Settings.shared.devtoolsPlaybackClient != PlaybackClientCatalog.AUTOMATIC_ID &&
            Settings.shared.devtoolsPlaybackClient != PlaybackClientCatalog.SABR_FIRST_ID
        ) {
            return
        }
        if (AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked) return
        val upcoming =
            upcomingPreCacheSongs(
                queue = player.songQueue.value,
                currentIndex = player.currentMediaItemIndex.value,
                repeatMode = queue.repeatMode.value,
                hasMore = queue.playlistPage?.hasMore == true,
                maxCount = PLAYBACK_FORWARD_PRE_CACHE_COUNT,
            )
        if (upcoming.isEmpty()) return
        val quality = audioQualityOf(audioQualitySetting)
        val preloadedQueueSongId = nextTrackPreloadToken?.queueSongId
        val preloadedAudioQuality = nextTrackPreloadAudioQuality
        preCacheJob =
            scope.launch(Dispatchers.IO) {
                for ((index, candidate) in upcoming.withIndex()) {
                    if (sessionId != queue.queueSessionId || player.currentPlaybackInstanceId != expectedInstanceId ||
                        Settings.shared.audioQuality != audioQualitySetting
                    ) {
                        return@launch
                    }
                    if (!PlaybackNetworkStateStore.current.connected || Settings.shared.maxSongCacheSize == 0) return@launch
                    if (BlockedContent.isBlocked(candidate) ||
                        audioCacheManager.isDownloaded(candidate.id, readSpanProbe = true) ||
                        audioCacheManager.isCached(candidate.id, readSpanProbe = true)
                    ) {
                        continue
                    }
                    val resource =
                        if (index == 0 && preloadedNextResource != null &&
                            preloadedAudioQuality == audioQualitySetting &&
                            (preloadedNextResource.videoId == candidate.id || preloadedQueueSongId == candidate.id)
                        ) {
                            preloadedNextResource
                        } else {
                            fetchPlaybackResource(candidate, false, true)
                        } ?: continue
                    if (sessionId != queue.queueSessionId || player.currentPlaybackInstanceId != expectedInstanceId ||
                        Settings.shared.audioQuality != audioQualitySetting
                    ) {
                        return@launch
                    }
                    audioCacheManager.prefetchPlayback(resource, audioQuality = quality)
                }
            }
    }

    private fun preloadFailureHandler(
        resource: PlaybackResource,
        song: SongItem,
        wantVideo: Boolean,
    ): (Throwable) -> Unit =
        { error ->
            scope.launch(Dispatchers.IO) { onPreloadFailure(resource, song, wantVideo, error) }
        }

    fun cancelNextTrackPreload(resetAttempt: Boolean = true) {
        nextTrackPreloadJob?.cancel()
        nextTrackPreloadJob = null
        nextTrackPreloadToken = null
        nextTrackPreloadResource = null
        nextTrackPreloadSong = null
        nextTrackPreloadSourceSong = null
        nextTrackPreloadExpectedInstanceId = 0L
        nextTrackPreloadAudioQuality = null
        if (resetAttempt) {
            nextTrackPreloadAttempt = null
            nextTrackPreloadInvalidation.value++
        }
        player.cancelNext()
    }

    fun startAndroidCrossfade() {
        if (AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked) {
            Log.i("AUTOMIX_TRANSITION", "aborted reason=remote_or_listen_together_locked")
            return
        }
        val token = nextTrackPreloadToken
        if (token == null) {
            Log.i("AUTOMIX_TRANSITION", "aborted reason=preload_token_null")
            return
        }
        val resource = nextTrackPreloadResource
        if (resource == null) {
            Log.i("AUTOMIX_TRANSITION", "aborted reason=preload_resource_null")
            return
        }
        val expectedInstanceId = nextTrackPreloadExpectedInstanceId
        if (player.currentSong.value == null) {
            Log.i("AUTOMIX_TRANSITION", "aborted reason=current_song_null")
            return
        }
        val nextSong = nextTrackPreloadSong ?: player.songQueue.value.firstOrNull { it.id == token.queueSongId }
        if (nextSong == null) {
            Log.i("AUTOMIX_TRANSITION", "aborted reason=next_song_null tokenSongId=${token.queueSongId}")
            return
        }
        if (expectedInstanceId != player.currentPlaybackInstanceId) {
            Log.i(
                "AUTOMIX_TRANSITION",
                "aborted reason=instance_mismatch expected=$expectedInstanceId current=${player.currentPlaybackInstanceId}",
            )
            return
        }
        if (!isPreloadedPlaybackModeCurrent()) {
            Log.i("AUTOMIX_TRANSITION", "aborted reason=preloaded_mode_stale")
            cancelNextTrackPreload()
            return
        }
        if (!automixCoordinator.tryBeginTransition(expectedInstanceId, nextSong.id)) return
        val activePlan = automixCoordinator.cachedPlanFor(player.currentSong.value?.id, nextSong.id)
        Log.i(
            "AUTOMIX_TRANSITION",
            "entered out=${player.currentSong.value?.id} in=${nextSong.id} automix=${Settings.shared.automixEnabled} " +
                "planType=${activePlan?.type} planCueInMs=${activePlan?.incomingCueMs} " +
                "planDurMs=${activePlan?.transitionDurationMs}",
        )
        player.setAutomixTransitionPlan(activePlan)
        if (activePlan != null && activePlan.incomingCueMs > 0L) {
            player.seekNextPlayback(activePlan.incomingCueMs)
        }
        isCrossfading = true
        crossfadeFramesActive = false
        crossfadeSkip = null
        crossfadeCompletionGuard.arm(expectedInstanceId)
        crossfadeJob?.cancel()
        crossfadeJob =
            scope.launch {
                if (!isPreloadedPlaybackModeCurrent() || !player.startNextPlayback()) {
                    val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    crossfadeCompletionGuard.clear()
                    player.resetAutomixState()
                    automixCoordinator.markTransitionFailed("start_next_playback_failed")
                    cancelNextTrackPreload(resetAttempt = false)
                    isCrossfading = false
                    if (advanceAfterAbort) onAdvance()
                    return@launch
                }
                val isVerifiedDj = automixCoordinator.isVerifiedPlanFor(player.currentSong.value?.id, nextSong.id)
                Log.i(
                    "AUTOMIX_TRANSITION",
                    "incoming_playback_started out=${player.currentSong.value?.id} in=${nextSong.id} " +
                        "outPosMs=${player.getRealtimePositionMs()} inPosMs=${player.nextPlaybackPositionMs} " +
                        "verifiedDj=$isVerifiedDj mode=${if (isVerifiedDj) "BEATMATCH_EQ_SWAP" else "FALLBACK_CROSSFADE"}",
                )
                val endPositionMs = player.duration.value
                val renderWaitStartedAt = SystemClock.elapsedRealtime()
                while (
                    isActive && isPreloadedPlaybackModeCurrent() && player.isPreloadedPlaybackActive(token) &&
                    !player.isNextPlaybackRendering &&
                    SystemClock.elapsedRealtime() - renderWaitStartedAt < NEXT_RENDER_WAIT_TIMEOUT_MS
                ) {
                    delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                }
                if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token) || !player.isNextPlaybackRendering) {
                    val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    crossfadeCompletionGuard.clear()
                    player.resetAutomixState()
                    automixCoordinator.markTransitionFailed("incoming_render_timeout_or_invalid")
                    cancelNextTrackPreload()
                    isCrossfading = false
                    crossfadeJob = null
                    if (advanceAfterAbort) onAdvance()
                    return@launch
                }
                val startPositionMs = player.getRealtimePositionMs()
                var progress = if (crossfadeCompletionGuard.hasConsumedCompletion) 1f else 0f
                // When Automix is enabled, stay on the dual-player runCrossfadeFrames path so both decks
                // visibly and audibly overlap with live gain ramps, DJ EQ curves, and progress updates.
                if (!Settings.shared.automixEnabled &&
                    player.canFadeOutAfterPromotion &&
                    player.currentSong.value?.isPodcast != true &&
                    !nextSong.isPodcast &&
                    expectedInstanceId == player.currentPlaybackInstanceId &&
                    player.swapToPreloadedQueueNext(
                        token,
                        resource,
                        preloadedQueueSongForPromotion(),
                        transitionGain = playbackCrossfadeGains(progress).second,
                        fadeOutEndPositionMs = endPositionMs,
                    )
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                    automixCoordinator.clearTransition(completed = true)
                    isCrossfading = false
                    crossfadeJob = null
                    return@launch
                }
                val initialGains = playbackCrossfadeGains(progress)
                Log.i(
                    "AUTOMIX_TRANSITION",
                    "outgoing_gain_ramp_started out=${player.currentSong.value?.id} gain=${initialGains.first} durMs=${endPositionMs - startPositionMs}",
                )
                Log.i(
                    "AUTOMIX_TRANSITION",
                    "incoming_gain_ramp_started in=${nextSong.id} gain=${initialGains.second} durMs=${endPositionMs - startPositionMs}",
                )
                var overlapLogged = false
                crossfadeController.start(
                    nextSong = nextSong,
                    outgoingSong = player.currentSong.value,
                    positionMs = player.nextPlaybackPositionMs,
                    durationMs = player.nextPlaybackDurationMs,
                )
                val playbackActive =
                    combine(player.wantsPlaybackState, player.isPlaying, player.playbackStateFlow) { requested, playing, state ->
                        requested && (playing || state == Player.STATE_ENDED)
                    }
                crossfadeFramesActive = true
                runCrossfadeFrames(playbackActive) {
                    if (AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked) {
                        cancelAndroidCrossfade()
                        cancelNextTrackPreload()
                        return@launch
                    }
                    if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token)) {
                        val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                        player.setTransitionVolume(100f)
                        crossfadeFramesActive = false
                        crossfadeController.cancel()
                        crossfadeCompletionGuard.clear()
                        player.resetAutomixState()
                        automixCoordinator.clearTransition(completed = false)
                        cancelNextTrackPreload()
                        isCrossfading = false
                        crossfadeJob = null
                        if (advanceAfterAbort) onAdvance()
                        return@launch
                    }
                    progress =
                        maxOf(
                            progress,
                            playbackCrossfadeProgress(
                                startPositionMs,
                                endPositionMs,
                                player.getRealtimePositionMs(),
                                outgoingHasEnded = crossfadeCompletionGuard.hasConsumedCompletion,
                            ),
                        )
                    crossfadeSkip?.let {
                        progress =
                            maxOf(
                                progress,
                                it.progress(player.nextPlaybackPositionMs, playing = true, clockSpeed = player.playbackSpeed.value),
                            )
                    }
                    if (!overlapLogged && progress > 0f) {
                        overlapLogged = true
                        val g = playbackCrossfadeGains(progress)
                        Log.i(
                            "AUTOMIX_TRANSITION",
                            "both_players_overlapping out=${player.currentSong.value?.id} outPosMs=${player.getRealtimePositionMs()} " +
                                "outGain=${g.first} in=${nextSong.id} inPosMs=${player.nextPlaybackPositionMs} inGain=${g.second} " +
                                "progress=$progress verifiedDj=$isVerifiedDj",
                        )
                    }
                    if (activePlan != null) {
                        val matchedSpeed = automixCoordinator.incomingPlaybackSpeed(activePlan, progress, player.playbackSpeed.value)
                        player.setNextPlaybackSpeed(matchedSpeed)
                        player.currentSong.value?.id?.let { outgoingId ->
                            automixCoordinator.measurePhaseDriftMs(
                                outgoingSongId = outgoingId,
                                incomingSongId = nextSong.id,
                                outgoingPositionMs = player.getRealtimePositionMs(),
                                incomingPositionMs = player.nextPlaybackPositionMs,
                                incomingTempoRatio = activePlan.incomingTempoRatio ?: 1f,
                            )
                        }
                    }
                    automixCoordinator.updateMixingProgress(
                        progress = progress,
                        title = nextSong.title,
                        artist = nextSong.artists.joinToString(", ") { it.name }.ifBlank { null },
                        transitionType = activePlan?.type,
                        verifiedDjTransition = isVerifiedDj,
                    )
                    player.setCrossfadeProgress(progress, endPositionMs - startPositionMs)
                    crossfadeController.update(
                        progress = progress,
                        positionMs = player.nextPlaybackPositionMs,
                        durationMs = player.nextPlaybackDurationMs,
                    )
                    progress < 1f
                }
                crossfadeController.complete()
                crossfadeFramesActive = false
                crossfadeSkip = null
                var advanceAfterAbort = false
                if (
                    expectedInstanceId == player.currentPlaybackInstanceId && isPreloadedPlaybackModeCurrent() &&
                    player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                } else {
                    crossfadeController.cancel()
                    advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    cancelNextTrackPreload(resetAttempt = false)
                    if (!advanceAfterAbort && expectedInstanceId == player.currentPlaybackInstanceId) player.skipToNext()
                }
                player.resetAutomixState()
                automixCoordinator.clearTransition(completed = !advanceAfterAbort)
                isCrossfading = false
                crossfadeJob = null
                if (advanceAfterAbort) onAdvance()
            }
    }

    // Skipping during an audible fade finishes it quickly and keeps the incoming track playing instead of restarting it.
    private fun finishCrossfadeForSkip(): Boolean {
        val state = crossfadeController.state.value ?: return false
        if (!crossfadeFramesActive || crossfadeJob?.isActive != true || !player.isPlaying.value || state.progress >= 1f) return false
        // The incoming position only advances while audio plays, so pauses and late frames cannot skew the skip ramp.
        if (crossfadeSkip == null) crossfadeSkip = PlaybackCrossfadeSkip(state.progress, player.nextPlaybackPositionMs)
        return true
    }

    fun cancelAndroidCrossfade() {
        crossfadeJob?.cancel()
        crossfadeJob = null
        crossfadeFramesActive = false
        crossfadeSkip = null
        crossfadeController.cancel()
        crossfadeCompletionGuard.clear()
        player.resetAutomixState()
        automixCoordinator.clearTransition()
        player.cancelNext()
        isCrossfading = false
    }

    fun cancelSongCache() {
        queuePreCacheScheduler.cancel()
    }

    // A song still fading out stays deferred until its tail's playback time has been counted.
    private fun activeSabrCacheIds(): Set<String> =
        activeSabrCacheTargets(
            current = player.currentPlaybackResource.value,
            currentSongId = player.currentSong.value?.id,
            playbackState = player.playbackStateFlow.value,
            preloaded = nextTrackPreloadResource,
            preloadedSongId = nextTrackPreloadToken?.queueSongId,
        ) + listOfNotNull(player.fadingOutSongId.value)

    fun scheduleQueuePreCache(sessionId: Long) {
        if (cacheQueueSessionId != sessionId) {
            cacheQueueSessionId = sessionId
            deferredSabrCacheSongs.clear()
            cacheRetryPolicy.reset()
        }
        if (Settings.shared.maxSongCacheSize == 0) {
            deferredSabrCacheSongs.clear()
            cancelSongCache()
            return
        }
        val currentResource = player.currentPlaybackResource.value
        val currentSong = player.currentSong.value
        pendingAutomaticCacheSongs.clear()
        automaticCacheTracks(currentSong, currentResource, player.isPlaying.value)
            .forEach { pendingAutomaticCacheSongs[it.id] = it }
        val targets = (deferredSabrCacheSongs.values + pendingAutomaticCacheSongs.values).distinctBy { it.id }
        if (targets.isEmpty()) return
        queuePreCacheScheduler.schedule {
            cacheQueueSequentially(
                targets = targets.filter { cacheRetryPolicy.canAttempt(it.id) },
                isCurrent = { sessionId == queue.queueSessionId },
                isCached = { id ->
                    audioCacheManager.isCached(id, readSpanProbe = true).also { cached ->
                        if (cached) {
                            audioCacheManager.sabrPlaybackCache.discard(id)
                            deferredSabrCacheSongs.remove(id)
                            pendingAutomaticCacheSongs.remove(id)
                            cacheRetryPolicy.succeeded(id)
                        }
                    }
                },
                cache = { song ->
                    if (!song.isLocal) {
                        cacheWhenSabrReleased(
                            song = song,
                            deferred = deferredSabrCacheSongs,
                            activeIds = ::activeSabrCacheIds,
                            resolve = {
                                val direct =
                                    player.currentPlaybackResource.value?.takeIf { it.videoId == song.id && !it.isSabr }
                                        ?: nextTrackPreloadResource?.takeIf { it.videoId == song.id && !it.isSabr }
                                val sabr = audioCacheManager.sabrPlaybackCache.candidate(song.id)
                                if (direct != null) {
                                    direct
                                } else if (sabr?.capture != null) {
                                    sabr.resource
                                } else if ((sabr != null || deferredSabrCacheSongs.containsKey(song.id)) &&
                                    sabr?.canDownload(Settings.shared.historyDuration) != true
                                ) {
                                    deferredSabrCacheSongs.remove(song.id)
                                    null
                                } else {
                                    fetchPlaybackResource(song, false, true).also { if (it == null) cacheRetryPolicy.failed(song.id) }
                                }
                            },
                            store = { resource ->
                                audioCacheManager.cacheSong(
                                    song = song,
                                    resource = resource,
                                    playbackInstanceId = player.currentPlaybackInstanceId,
                                    isCurrentSong = song.id == player.currentSong.value?.id,
                                )
                                audioCacheManager.isCached(resource.musicVideoId ?: song.id, readSpanProbe = true).also { cached ->
                                    if (cached) {
                                        pendingAutomaticCacheSongs.remove(song.id)
                                        cacheRetryPolicy.succeeded(song.id)
                                    } else if (resource.isSabr) {
                                        cacheRetryPolicy.failed(song.id)
                                    }
                                }
                            },
                        )
                    }
                },
                onFailure = { song, error ->
                    cacheRetryPolicy.failed(song.id)
                    Timber.tag(TAG).w(error, "Failed to cache song in queue: %s", song.id)
                },
            )
        }
    }

    fun consumeCrossfadeCompletion(completedPlaybackInstanceId: Long?): Boolean =
        crossfadeCompletionGuard.consume(completedPlaybackInstanceId)

    fun startPreloadedNextAtEof(completedPlaybackInstanceId: Long): Boolean {
        val token = nextTrackPreloadToken ?: return false
        if (!isPreloadedPlaybackModeCurrent()) {
            cancelNextTrackPreload()
            return false
        }
        if (nextTrackPreloadResource == null || nextTrackPreloadExpectedInstanceId != completedPlaybackInstanceId ||
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.id != token.queueSongId ||
            !player.isPreloadedPlaybackActive(token)
        ) {
            return false
        }
        player.setNextVolume(100f)
        return player.startNextPlayback().also { if (!it) player.setNextVolume(0f) }
    }

    fun consumePreloadedNext(completedPlaybackInstanceId: Long): Boolean {
        val token = nextTrackPreloadToken ?: return false
        val resource = nextTrackPreloadResource ?: return false
        if (!isPreloadedPlaybackModeCurrent() || nextTrackPreloadExpectedInstanceId != completedPlaybackInstanceId ||
            AndroidDeviceConnect.manager.remote.isActive || AndroidListenTogetherManager.isGuestPlaybackLocked
        ) {
            cancelNextTrackPreload()
            return false
        }
        val swapped = player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
        nextTrackPreloadJob = null
        nextTrackPreloadToken = null
        nextTrackPreloadResource = null
        nextTrackPreloadSong = null
        nextTrackPreloadSourceSong = null
        nextTrackPreloadExpectedInstanceId = 0L
        nextTrackPreloadAudioQuality = null
        nextTrackPreloadAttempt = null
        if (swapped) crossfadeController.cancel() else player.cancelNext()
        return swapped
    }

    private fun isPreloadedPlaybackModeCurrent(): Boolean {
        val sourceSong = nextTrackPreloadSourceSong ?: return false
        if (SoundProof.matches(sourceSong) || nextTrackPreloadSong?.let { SoundProof.matches(it) } == true) return false
        val attempt = nextTrackPreloadAttempt ?: return false
        return isQueuePlaybackModeCurrent(
            song = sourceSong,
            requestedWantVideo = attempt.wantVideo,
            currentVideoViewerVisible = Settings.shared.videoViewerVisible,
            videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
        )
    }

    private fun preloadedQueueSongForPromotion(): SongItem? {
        val sourceSong = nextTrackPreloadSourceSong ?: return nextTrackPreloadSong
        val selectedSong = nextTrackPreloadSong ?: return null
        val queueSong =
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.takeIf { it.id == nextTrackPreloadToken?.queueSongId }
                ?.let(SongMetadataState::apply) ?: return selectedSong
        return mergeSelectedQueueSong(selectedSong, sourceSong, queueSong)
    }

    private fun isCurrentPreloadTarget(
        sessionId: Long,
        trigger: NextTrackPreloadTrigger,
        currentVideoId: String,
        nextSong: SongItem,
        wantVideo: Boolean,
    ): Boolean =
        !AndroidDeviceConnect.manager.remote.isActive &&
            !AndroidListenTogetherManager.isGuestPlaybackLocked &&
            sessionId == queue.queueSessionId &&
            trigger.invalidationGeneration == nextTrackPreloadInvalidation.value &&
            player.currentPlaybackInstanceId == trigger.currentPlaybackInstanceId &&
            player.currentPlaybackResource.value?.videoId == currentVideoId &&
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.id == nextSong.id &&
            shouldRequestQueueVideo(
                isVideoSong = nextSong.isVideoSong,
                isVideoModeActive = Settings.shared.videoViewerVisible,
                isLocal = nextSong.isLocal || nextSong.id.startsWith("local_"),
                isPodcast = nextSong.isPodcast,
                videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
            ) == wantVideo

    internal data class NextTrackPreloadAttempt(
        val currentPlaybackInstanceId: Long,
        val nextVideoId: String,
        val wantVideo: Boolean,
    )
}

internal suspend fun cacheQueueSequentially(
    targets: List<SongItem>,
    isCurrent: () -> Boolean,
    isCached: suspend (String) -> Boolean,
    cache: suspend (SongItem) -> Unit,
    onFailure: (SongItem, Exception) -> Unit,
) {
    for (song in targets) {
        if (!isCurrent()) return
        try {
            if (!isCached(song.id)) cache(song)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onFailure(song, error)
        }
    }
}
