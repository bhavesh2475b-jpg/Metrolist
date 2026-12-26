package com.metrolist.android.ui.player

import android.Manifest
import android.app.Activity
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import com.metrolist.android.App
import com.metrolist.android.LocalPlaylistAdder
import com.metrolist.android.deviceconnect.AndroidDeviceConnect
import com.metrolist.android.listentogether.AndroidListenTogetherManager
import com.metrolist.android.playback.PlayerConnection
import com.metrolist.android.playback.SongDownloadManager
import com.metrolist.android.ui.component.AdaptiveModalBottomSheet
import com.metrolist.android.ui.download.rememberDownloadPermissionGate
import com.metrolist.android.ui.menu.SongMenu
import com.metrolist.android.ui.screens.PlayerDeviceConnectSheet
import com.metrolist.android.ui.theme.SystemBarAppearance
import com.metrolist.android.ui.utils.downloadAllWithToast
import com.metrolist.android.utils.shareImage
import com.metrolist.android.utils.shareText
import com.metrolist.shared.api.artwork.CanvasContentSource
import com.metrolist.shared.api.artwork.YouTubeCanvasClip
import com.metrolist.shared.api.lyrics.LyricsUtils
import com.metrolist.shared.automix.AutomixAnalysisStore
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.entities.KIND_DOWNLOAD
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.automix_analysis_action
import com.metrolist.shared.generated.resources.cast_permission_required
import com.metrolist.shared.generated.resources.copied
import com.metrolist.shared.generated.resources.remove_from_queue
import com.metrolist.shared.generated.resources.share_lyrics
import com.metrolist.shared.generated.resources.share_song_to_story
import com.metrolist.shared.listentogether.ListenTogetherManager
import com.metrolist.shared.listentogether.ListenTogetherRoomRole
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.LocalIsTv
import com.metrolist.shared.ui.automix.AutomixAnalysisSheetContent
import com.metrolist.shared.ui.automix.AutomixTransitionOverlay
import com.metrolist.shared.ui.components.PlayerMenuAction
import com.metrolist.shared.ui.components.PopupContent
import com.metrolist.shared.ui.components.lyrics.LyricsShareDialog
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.components.rememberModalSheetState
import com.metrolist.shared.ui.menu.listenTogetherMenuAction
import com.metrolist.shared.ui.player.PlayerArtworkCrossfade
import com.metrolist.shared.ui.player.PlayerPlatform
import com.metrolist.shared.ui.settings.SettingsPageId
import com.metrolist.shared.ui.theme.LiquidGlassSampledBackdrop
import com.metrolist.shared.ui.theme.LocalLiquidGlassBackdropHost
import com.metrolist.shared.ui.theme.LocalLiquidGlassConfig
import com.metrolist.shared.ui.theme.kyantLiquidGlass
import com.metrolist.shared.ui.theme.liquidGlassPourMotion
import com.metrolist.shared.ui.theme.liquidGlassRim
import com.metrolist.shared.viewmodels.LyricsUiState
import com.metrolist.shared.viewmodels.PlayerViewModel
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import com.metrolist.android.ui.components.AnimatedCoverVideo as AndroidAnimatedCoverVideo
import com.metrolist.android.ui.menu.PlayerMenu as AndroidPlayerMenu
import com.metrolist.android.ui.menu.SongDetailsSheet as AndroidSongDetailsSheet
import com.metrolist.shared.ui.menu.LyricsMenu as SharedLyricsMenu

@OptIn(ExperimentalMaterial3Api::class)
class AndroidPlayerPlatform(
    private val activity: Activity?,
    private val playerConnection: PlayerConnection,
    private val listenTogetherManager: ListenTogetherManager?,
) : PlayerPlatform {
    override val supportsVideoPlayback = true
    override val supportsCasting = true

    @Composable
    override fun isListenTogetherGuest(): Boolean {
        val manager = listenTogetherManager
        val role by manager?.role?.collectAsState() ?: remember { mutableStateOf(ListenTogetherRoomRole.NONE) }
        val isInRoom by manager?.isInRoom?.collectAsState() ?: remember { mutableStateOf(false) }
        return isInRoom && role == ListenTogetherRoomRole.GUEST
    }

    @Composable
    override fun isDeviceConnectActive(): Boolean {
        val state by AndroidDeviceConnect.manager.remote.state
            .collectAsState()
        return state.sessionId != null
    }

    @Composable
    override fun isTouchExplorationEnabled(): Boolean {
        val context = LocalContext.current
        val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
        var enabled by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
        DisposableEffect(manager) {
            val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
            manager?.addTouchExplorationStateChangeListener(listener)
            enabled = manager?.isTouchExplorationEnabled == true
            onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
        }
        return enabled
    }

    @Composable
    override fun artworkCrossfade(currentSongId: String?): PlayerArtworkCrossfade {
        val crossfade = playerConnection.crossfadeState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        val nextArtwork by remember(crossfade, currentSongId) {
            derivedStateOf {
                val transition = crossfade.value ?: return@derivedStateOf null
                if (transition.progress >= 1f) {
                    null
                } else if (transition.nextSong.id == currentSongId) {
                    transition.outgoingSong?.thumbnail
                } else {
                    transition.nextSong.thumbnail
                }
            }
        }
        return remember(nextArtwork, crossfade) {
            PlayerArtworkCrossfade(
                nextArtworkUrl = nextArtwork,
                progressProvider = {
                    val transition = crossfade.value
                    transition?.let {
                        if (it.nextSong.id == currentSongId) 1f - it.progress else it.progress
                    } ?: 0f
                },
            )
        }
    }

    @Composable
    override fun rememberCastDialogLauncher(onShowCastDialog: () -> Unit): () -> Unit {
        val castPermissionRequiredText = stringResource(Res.string.cast_permission_required)

        val context = LocalContext.current
        val permissionLauncher =
            rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (granted && Settings.shared.castEnabled) {
                    onShowCastDialog()
                } else {
                    Toast.makeText(context, castPermissionRequiredText, Toast.LENGTH_SHORT).show()
                }
            }
        return launch@{
            if (!Settings.shared.castEnabled) return@launch
            if (
                Build.VERSION.SDK_INT < 37 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
            ) {
                onShowCastDialog()
            } else {
                permissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
        }
    }

    @Composable
    override fun PlayerWindowEffects(
        hideSystemBars: Boolean,
        lockLandscape: Boolean,
        lightStatusBars: Boolean?,
    ) {
        val isTv = LocalIsTv.current
        val hostView = LocalView.current
        LifecycleResumeEffect(hostView, lightStatusBars) {
            SystemBarAppearance.playerLightStatusBars = lightStatusBars
            onPauseOrDispose { SystemBarAppearance.playerLightStatusBars = null }
        }
        LaunchedEffect(lockLandscape, isTv) {
            if (!isTv) {
                activity?.requestedOrientation =
                    if (lockLandscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        DisposableEffect(isTv) {
            onDispose {
                if (!isTv) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        DisposableEffect(hostView, hideSystemBars) {
            val window = activity?.window ?: return@DisposableEffect onDispose {}
            val insetsController = WindowCompat.getInsetsController(window, hostView)
            if (hideSystemBars) {
                insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                insetsController.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                insetsController.show(WindowInsetsCompat.Type.systemBars())
            }
            onDispose {
                if (hideSystemBars) insetsController.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    @Composable
    override fun MusicVideoSurface(
        modifier: Modifier,
        cornerRadius: Dp,
        fillContainer: Boolean,
        showControls: Boolean,
        onFullscreenClick: (() -> Unit)?,
        showPlaceholder: Boolean,
    ) {
        val isConnected by playerConnection.isConnected.collectAsState()
        val song by playerConnection.currentSong.collectAsState()
        MusicVideoSurface(
            player = if (isConnected) playerConnection.videoPlayer else null,
            artworkUrl = song?.thumbnail,
            modifier = modifier,
            cornerRadius = cornerRadius,
            fillContainer = fillContainer,
            cropVideoToFill = false,
            showControls = showControls,
            showPlaceholder = showPlaceholder,
            onFullscreenClick = onFullscreenClick,
        )
    }

    override fun canvasCacheKey(
        songId: String,
        source: CanvasContentSource,
        quality: String,
    ): String = CanvasCache.key(songId, source.name, quality)

    @Composable
    override fun AnimatedCoverVideo(
        url: String,
        headers: Map<String, String>,
        playbackResource: PlaybackResource?,
        cacheKey: String?,
        videoBytes: ByteArray?,
        clips: List<YouTubeCanvasClip>,
        playing: Boolean,
        onError: (() -> Unit)?,
        onReadyChanged: ((Boolean) -> Unit)?,
        onFrame: ((ImageBitmap?) -> Unit)?,
        modifier: Modifier,
    ) = AndroidAnimatedCoverVideo(
        url = url,
        modifier = modifier,
        headers = headers,
        playbackResource = playbackResource,
        cacheKey = cacheKey,
        playing = playing,
        clips = clips,
        dataSourceFactory = remember(videoBytes) { videoBytes?.let { bytes -> DataSource.Factory { ByteArrayDataSource(bytes) } } },
        onError = onError,
        onReadyChanged = onReadyChanged,
        onFrame = onFrame,
    )

    @Composable
    override fun PlayerMenu(
        viewModel: PlayerViewModel,
        hasSleepTimerButton: Boolean,
        onDismiss: () -> Unit,
        onNavigateToAlbum: (String) -> Unit,
        onNavigateToArtist: (String) -> Unit,
        onNavigateToListenTogether: () -> Unit,
        onShowSongDetails: () -> Unit,
        extraActions: List<PlayerMenuAction>,
    ) {
        val volume by playerConnection.volume.collectAsState()
        val playbackSpeed by playerConnection.playbackSpeedFlow.collectAsState()
        val playbackPitch by playerConnection.playbackPitchFlow.collectAsState()
        AndroidPlayerMenu(
            playerViewModel = viewModel,
            hasSleepTimerButton = hasSleepTimerButton,
            volume = volume,
            onVolumeChange = playerConnection::setVolume,
            playbackSpeed = playbackSpeed,
            onPlaybackSpeedChange = playerConnection::setPlaybackSpeed,
            playbackPitch = playbackPitch,
            onPlaybackPitchChange = playerConnection::setPlaybackPitch,
            onDismiss = onDismiss,
            onNavigateToAlbum = onNavigateToAlbum,
            onNavigateToArtist = onNavigateToArtist,
            onNavigateToListenTogether = onNavigateToListenTogether,
            onShowSongDetails = onShowSongDetails,
            extraActions = extraActions,
        )
    }

    @Composable
    override fun SongDetailsSheet(
        viewModel: PlayerViewModel,
        onDismiss: () -> Unit,
    ) {
        val uiState by viewModel.uiState.collectAsState()
        val detailSong by playerConnection.currentSong.collectAsState()
        val volume by playerConnection.volume.collectAsState()
        AndroidSongDetailsSheet(
            song = detailSong?.let { it.copy(thumbnail = uiState.currentSong?.displayThumbnail ?: it.thumbnail) },
            playbackResource = playerConnection.getCurrentPlaybackResource(),
            volume = volume,
            onDismiss = onDismiss,
        )
    }

    @Composable
    override fun lyricsShareAction(viewModel: PlayerViewModel): ((String) -> Unit)? {
        val uiState by viewModel.uiState.collectAsState()
        val song = uiState.currentSong ?: return null
        val context = LocalContext.current
        var selectedText by remember(song.id) { mutableStateOf<String?>(null) }
        val shareTitle = stringResource(Res.string.share_lyrics)
        val storyTitle = stringResource(Res.string.share_song_to_story)
        PopupContent(selectedText) { text ->
            LyricsShareDialog(
                text = text,
                songId = song.id,
                title = song.title,
                artist = song.artists.joinToString { it.name },
                artworkUrl = song.displayThumbnail,
                exportLabel = storyTitle,
                storyMode = true,
                isLocal = song.isLocal,
                onExport = { shareImage(context, it, storyTitle) },
                onShareText = { content ->
                    context.shareText(content, shareTitle)
                },
                onDismiss = { selectedText = null },
            )
        }
        return { selectedText = it }
    }

    @Composable
    override fun LyricsMenu(
        viewModel: PlayerViewModel,
        onDismiss: () -> Unit,
        onShowLyricsOffset: () -> Unit,
        onOpenLyricsSettings: (SettingsPageId) -> Unit,
    ) {
        val uiState by viewModel.uiState.collectAsState()
        val currentSong = uiState.currentSong ?: return onDismiss()
        val context = LocalContext.current
        val copiedMessage = stringResource(Res.string.copied)
        SharedLyricsMenu(
            song = currentSong.toSongItem(),
            lyricsUiState =
                LyricsUiState(
                    songId = currentSong.id,
                    lyrics = uiState.lyrics,
                    rawLyrics = uiState.rawLyrics,
                    queryTitle = uiState.lyricsQueryTitle,
                    queryArtist = uiState.lyricsQueryArtist,
                    timingOffsetMs = uiState.lyricsOffsetMs,
                    providerSearch = uiState.lyricsProviderSearch,
                    translationProgress = uiState.lyricsTranslationProgress,
                ),
            onWebSearch = { query ->
                try {
                    context.startActivity(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, query))
                    true
                } catch (_: ActivityNotFoundException) {
                    false
                }
            },
            onCopied = { Toast.makeText(context, copiedMessage, Toast.LENGTH_SHORT).show() },
            onDismiss = onDismiss,
            onOpenLyricsSettings = onOpenLyricsSettings,
            onTranslate = viewModel::setManualLyricsTranslation,
            onRefetch = { customTitle, customArtist ->
                currentSong.let { song ->
                    val defaultArtist = song.artists.joinToString { it.name }
                    val resolvedTitle = customTitle?.takeIf { it.isNotBlank() } ?: song.title
                    val resolvedArtist = customArtist?.trim() ?: defaultArtist
                    val isCustomQuery =
                        (customTitle != null || customArtist != null) &&
                            LyricsUtils.isCustomLyricsQuery(resolvedTitle, resolvedArtist, song.title, defaultArtist)
                    viewModel.loadLyrics(
                        songId = song.id,
                        title = resolvedTitle,
                        artist = resolvedArtist,
                        duration = song.duration,
                        album = song.album,
                        skipCache = true,
                        forceAiTranslation = uiState.manualAiTranslationEnabled,
                        isCustomQuery = isCustomQuery,
                    )
                }
            },
            onLoadProviders = { customTitle, customArtist ->
                currentSong.let { song ->
                    val defaultArtist = song.artists.joinToString { it.name }
                    val resolvedTitle = customTitle?.takeIf { it.isNotBlank() } ?: song.title
                    val resolvedArtist = customArtist?.trim() ?: defaultArtist
                    val isCustomQuery =
                        (customTitle != null || customArtist != null) &&
                            LyricsUtils.isCustomLyricsQuery(resolvedTitle, resolvedArtist, song.title, defaultArtist)
                    viewModel.loadLyricsProviderResults(
                        songId = song.id,
                        title = resolvedTitle,
                        artist = resolvedArtist,
                        duration = song.duration,
                        album = song.album,
                        isCustomQuery = isCustomQuery,
                    )
                }
            },
            onSelectProvider = { result ->
                currentSong.let { song -> viewModel.selectLyricsProviderResult(song.id, result) }
            },
            onShowLyricsOffset = onShowLyricsOffset,
            onLyricsChanged = {
                currentSong.let { song -> viewModel.refreshEditedLyrics(song.id) }
            },
        )
    }

    @Composable
    override fun DeviceConnectSheet(
        onDismiss: () -> Unit,
        onNavigateToIntegrations: () -> Unit,
    ) = PlayerDeviceConnectSheet(onDismissRequest = onDismiss, onNavigateToIntegrations = onNavigateToIntegrations)

    @Composable
    override fun ModalSheet(
        onDismissRequest: () -> Unit,
        content: @Composable ColumnScope.() -> Unit,
    ) = AdaptiveModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberModalSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        content = content,
    )

    @Composable
    override fun downloadedSongIds(): Set<String> {
        val database: MusicDatabase = koinInject()
        val downloaded by remember(database) { database.dao().cachedAudioByKind(KIND_DOWNLOAD) }.collectAsState(initial = emptyList())
        return remember(downloaded) { downloaded.mapTo(mutableSetOf()) { it.songId } }
    }

    @Composable
    override fun rememberSongDownloader(): (List<SongItem>) -> Unit {
        val context = LocalContext.current
        val resources = LocalResources.current
        val downloadManager: SongDownloadManager = koinInject()
        val requireDownloadNotifications = rememberDownloadPermissionGate()
        val coroutineScope = rememberCoroutineScope()
        return { songs ->
            requireDownloadNotifications {
                coroutineScope.launch { downloadManager.downloadAllWithToast(context, songs) }
            }
        }
    }

    @Composable
    override fun rememberPlaylistAdder(): (List<SongItem>) -> Unit = LocalPlaylistAdder.current

    @Composable
    override fun QueueMenu(
        song: SongItem,
        isLiked: Boolean,
        onDismiss: () -> Unit,
        onRemoveFromQueue: (() -> Unit)?,
        onPlayNext: () -> Unit,
        onStartRadio: () -> Unit,
        onAddToQueue: () -> Unit,
        onLike: () -> Unit,
        onGoToAlbum: (() -> Unit)?,
        onGoToArtist: (String) -> Unit,
        onShare: () -> Unit,
        onAltShare: (() -> Unit)?,
        onDownload: () -> Unit,
        onNavigateToListenTogether: () -> Unit,
    ) {
        SongMenu(
            song = song,
            isLiked = isLiked,
            onDismiss = onDismiss,
            onStartRadio = onStartRadio,
            onPlayNext = onPlayNext,
            onAddToQueue = onAddToQueue,
            onLike = onLike,
            onShare = onShare,
            onAltShare = onAltShare,
            onGoToAlbum = onGoToAlbum,
            onGoToArtist = onGoToArtist,
            onRemove = onRemoveFromQueue,
            removeLabel = stringResource(Res.string.remove_from_queue),
            additionalActions = listOfNotNull(listenTogetherMenuAction(onDismiss, onNavigateToListenTogether)),
        )
    }

    override fun prepareListenTogetherQueueImport(
        title: String,
        songs: List<SongItem>,
    ) {
        val manager = listenTogetherManager ?: AndroidListenTogetherManager.initialize(activity ?: App.instance, playerConnection)
        manager.prepareQueueImport(title, songs)
    }

    @Composable
    override fun AutomixOverlay(
        onOpenAnalysis: () -> Unit,
        modifier: Modifier,
    ) {
        if (!Settings.shared.automixEnabled || !Settings.shared.automixShowTransitionUi) return
        val liveState by AutomixAnalysisStore.liveState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        AutomixTransitionOverlay(
            state = liveState,
            onClick = onOpenAnalysis,
            modifier = modifier,
        )
    }

    @Composable
    override fun AutomixAnalysisSheet(onDismiss: () -> Unit) {
        val liveState by AutomixAnalysisStore.liveState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        LaunchedEffect(Unit) {
            if (liveState.report == null) playerConnection.analyzeAutomixPair()
        }
        val liquidGlassConfig = LocalLiquidGlassConfig.current
        if (liquidGlassConfig.enabled && !LocalIsTv.current) {
            val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
            val scope = rememberCoroutineScope()
            val density = LocalDensity.current
            val openProgress = remember { Animatable(0f) }
            var dragOffsetY by remember { mutableFloatStateOf(0f) }
            val dismissThresholdPx = with(density) { 120.dp.toPx() }
            val backdropHost = LocalLiquidGlassBackdropHost.current

            LaunchedEffect(Unit) {
                openProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = spring(dampingRatio = 0.74f, stiffness = 400f),
                )
            }

            fun dismissWithAnimation() {
                scope.launch {
                    openProgress.animateTo(0f, animationSpec = tween(durationMillis = 190))
                    onDismiss()
                }
            }

            BackHandler { dismissWithAnimation() }

            val sheetShape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
            val sheetTint =
                if (darkTheme) {
                    Color(0xFF101016).copy(alpha = (0.46f - liquidGlassConfig.clarityFraction * 0.22f).coerceIn(0.22f, 0.50f))
                } else {
                    Color.White.copy(alpha = (0.74f - liquidGlassConfig.clarityFraction * 0.26f).coerceIn(0.44f, 0.80f))
                }

            Box(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.22f * openProgress.value))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = ::dismissWithAnimation,
                            ),
                )
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxSize()
                            .statusBarsPadding()
                            .padding(top = 18.dp)
                            .liquidGlassPourMotion(
                                progress = openProgress.value,
                                transformOrigin = TransformOrigin(0.5f, 1f),
                                verticalOffsetPx = with(density) { 64.dp.toPx() },
                            ).then(
                                if (backdropHost != null) {
                                    Modifier.kyantLiquidGlass(
                                        backdrop = backdropHost.backdrop,
                                        shape = sheetShape,
                                        config = liquidGlassConfig,
                                        darkTheme = darkTheme,
                                        tintOverride = sheetTint,
                                        refractionHeight = 16.dp,
                                        refractionAmount = 28.dp,
                                        depthEffect = true,
                                        chromaticAberration = liquidGlassConfig.fullLiquidGlass,
                                        shadowElevation = 14.dp,
                                        layerBlock = {
                                            translationY = dragOffsetY.coerceAtLeast(0f)
                                        },
                                    )
                                } else {
                                    Modifier
                                        .graphicsLayer {
                                            translationY = dragOffsetY.coerceAtLeast(0f)
                                        }.clip(sheetShape)
                                        .liquidGlassRim(
                                            shape = sheetShape,
                                            config = liquidGlassConfig,
                                            darkTheme = darkTheme,
                                            intensity = 0.95f,
                                        )
                                },
                            ),
                ) {
                    if (backdropHost == null) {
                        LiquidGlassSampledBackdrop(
                            shape = sheetShape,
                            cornerRadius = 32.dp,
                            config = liquidGlassConfig,
                            darkTheme = darkTheme,
                            backdropHost = null,
                            tintOverride = sheetTint,
                            refractionDepth = 0.44f,
                            chromaticAberration = if (liquidGlassConfig.fullLiquidGlass) 0.30f else 0.14f,
                            modifier = Modifier.matchParentSize(),
                            fallbackContent = {
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .background(
                                            if (darkTheme) {
                                                MaterialTheme.colorScheme.surface.copy(alpha = 0.82f)
                                            } else {
                                                MaterialTheme.colorScheme.surface.copy(alpha = 0.90f)
                                            },
                                        ),
                                )
                            },
                        )
                    }
                    Column(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .navigationBarsPadding(),
                    ) {
                        // Drag handle strip supports smooth swipe-down dismissal.
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .pointerInput(Unit) {
                                        detectVerticalDragGestures(
                                            onDragEnd = {
                                                if (dragOffsetY > dismissThresholdPx) {
                                                    dismissWithAnimation()
                                                } else {
                                                    scope.launch {
                                                        Animatable(dragOffsetY).animateTo(
                                                            0f,
                                                            spring(dampingRatio = 0.68f, stiffness = 420f),
                                                        ) { dragOffsetY = value }
                                                    }
                                                }
                                            },
                                            onDragCancel = {
                                                scope.launch {
                                                    Animatable(dragOffsetY).animateTo(0f) { dragOffsetY = value }
                                                }
                                            },
                                            onVerticalDrag = { change, dragAmount ->
                                                dragOffsetY = (dragOffsetY + dragAmount).coerceAtLeast(0f)
                                                change.consume()
                                            },
                                        )
                                    }.padding(top = 12.dp, bottom = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .width(38.dp)
                                        .height(4.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (darkTheme) {
                                                Color.White.copy(alpha = 0.36f)
                                            } else {
                                                Color.Black.copy(alpha = 0.24f)
                                            },
                                        ),
                            )
                        }
                        AutomixAnalysisSheetContent(
                            state = liveState,
                            onReanalyze = playerConnection::analyzeAutomixPair,
                            onDismiss = ::dismissWithAnimation,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        } else {
            ModalSheet(onDismissRequest = onDismiss) {
                AutomixAnalysisSheetContent(
                    state = liveState,
                    onReanalyze = playerConnection::analyzeAutomixPair,
                    onDismiss = onDismiss,
                )
            }
        }
    }

    @Composable
    override fun automixMenuAction(onOpenAnalysis: () -> Unit): PlayerMenuAction? =
        PlayerMenuAction(
            icon = MetrolistIcons.Outlined.AutoAwesome,
            title = stringResource(Res.string.automix_analysis_action),
            onClick = onOpenAnalysis,
        )
}
