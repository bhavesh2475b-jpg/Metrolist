/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.cd_playback_position
import com.metrolist.shared.generated.resources.lyrics
import com.metrolist.shared.generated.resources.more_options
import com.metrolist.shared.generated.resources.mute
import com.metrolist.shared.generated.resources.next
import com.metrolist.shared.generated.resources.pause
import com.metrolist.shared.generated.resources.play
import com.metrolist.shared.generated.resources.previous
import com.metrolist.shared.generated.resources.queue
import com.metrolist.shared.generated.resources.repeat
import com.metrolist.shared.generated.resources.shuffle
import com.metrolist.shared.generated.resources.sleep_timer
import com.metrolist.shared.generated.resources.unmute
import com.metrolist.shared.generated.resources.volume
import com.metrolist.shared.playback.LocalPlayerSession
import com.metrolist.shared.playback.PendingSeekPosition
import com.metrolist.shared.playback.SleepTimerState
import com.metrolist.shared.playback.interpolatePlaybackPosition
import com.metrolist.shared.ui.components.LiveBadge
import com.metrolist.shared.ui.components.sliders.progressStepDelayMs
import com.metrolist.shared.ui.components.sliders.rememberPendingSeekPosition
import com.metrolist.shared.ui.haptics.HapticEvent
import com.metrolist.shared.ui.haptics.rememberMetrolistHaptics
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.theme.LiquidGlassConfig
import com.metrolist.shared.ui.theme.LocalLiquidGlassConfig
import com.metrolist.shared.ui.theme.liquidGlassRim
import com.metrolist.shared.utils.formatDuration
import com.metrolist.shared.viewmodels.PlayerViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import kotlin.time.TimeSource

/**
 * Slim thumbless capsule slider matching Mornye's `MornyePlayerSlider`:
 * resting height 6.dp expands smoothly to 11.dp while dragging.
 * Used exclusively by [PlayerType.MORNYE] (keeping SliderStyle.DEFAULT stock Material 3).
 */
@Composable
internal fun MornyeCapsuleSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    restingHeight: Dp = 6.dp,
    activeHeight: Dp = 11.dp,
    activeColor: Color = Color.White,
    inactiveColor: Color = Color.White.copy(alpha = 0.22f),
    onValueChangeFinished: (() -> Unit)? = null,
) {
    var dragging by remember { mutableStateOf(false) }
    var widthPx by remember { mutableIntStateOf(1) }
    val clampedValue = value.coerceIn(0f, 1f)
    val trackHeight by animateDpAsState(
        targetValue = if (dragging) activeHeight else restingHeight,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "mornyeSliderHeight",
    )
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentOnFinished by rememberUpdatedState(onValueChangeFinished)
    val haptics = rememberMetrolistHaptics()

    Box(
        modifier =
            modifier
                .height(32.dp)
                .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures { offset ->
                        val frac = (offset.x / widthPx.toFloat()).coerceIn(0f, 1f)
                        haptics.perform(HapticEvent.PRESS)
                        currentOnChange(frac)
                        currentOnFinished?.invoke()
                    }
                }.pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            dragging = true
                            haptics.perform(HapticEvent.PRESS)
                            currentOnChange((offset.x / widthPx.toFloat()).coerceIn(0f, 1f))
                        },
                        onDragEnd = {
                            dragging = false
                            currentOnFinished?.invoke()
                        },
                        onDragCancel = {
                            dragging = false
                            currentOnFinished?.invoke()
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            currentOnChange((change.position.x / widthPx.toFloat()).coerceIn(0f, 1f))
                        },
                    )
                },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(trackHeight)
                    .clip(CircleShape)
                    .background(inactiveColor),
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth(clampedValue)
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(activeColor),
            )
        }
    }
}

/**
 * Playback progress bar wired to [PlayerViewModel] using Mornye's thumbless capsule slider
 * and Apple Music / Mornye elapsed and negative-remaining timestamps below the bar.
 */
@Composable
internal fun MornyeProgressSeekBar(
    viewModel: PlayerViewModel,
    duration: Long,
    isPlaying: Boolean,
    contentColor: Color,
    canSeek: Boolean,
    isCasting: Boolean,
    songId: String? = null,
    isLive: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val active = LocalPlayerContentActive.current
    val positionActive = LocalPlayerPositionActive.current
    var trackWidthPx by remember { mutableIntStateOf(0) }
    val sampledPositionState = key(songId) { viewModel.currentPosition.collectWhilePlayerActive(positionActive) }
    val playbackSpeed by viewModel.playbackSpeed.collectWhilePlayerActive(positionActive)
    val interpolationSpeed = if (isCasting) 1f else playbackSpeed
    val isPlaybackLoading by viewModel.isPlaybackLoading.collectWhilePlayerActive(positionActive)
    val isProgressAnimating = active && isPlaying && !isPlaybackLoading && !isLive
    val latestSpeed by rememberUpdatedState(interpolationSpeed)
    val latestDuration by rememberUpdatedState(duration)
    val stepDelayMs = progressStepDelayMs(duration, trackWidthPx, interpolationSpeed)
    val displayedPositionState =
        produceState(
            viewModel.currentPosition.value,
            songId,
            positionActive,
            duration,
            interpolationSpeed,
            isProgressAnimating,
            stepDelayMs,
        ) {
            value = viewModel.currentPosition.value
            if (!positionActive) return@produceState
            if (isProgressAnimating) {
                var sampledPosition = viewModel.currentPosition.value
                var sampleMark = TimeSource.Monotonic.markNow()
                while (true) {
                    val newSample = viewModel.currentPosition.value
                    if (newSample != sampledPosition) {
                        sampledPosition = newSample
                        sampleMark = TimeSource.Monotonic.markNow()
                    }
                    value =
                        interpolatePlaybackPosition(
                            sampledPositionMs = sampledPosition,
                            elapsedRealtimeMs = sampleMark.elapsedNow().inWholeMilliseconds,
                            playbackSpeed = latestSpeed,
                            durationMs = latestDuration,
                        )
                    if (stepDelayMs <= 50L) {
                        delay(stepDelayMs)
                    } else {
                        withTimeoutOrNull(stepDelayMs) {
                            viewModel.currentPosition.first { it != sampledPosition && abs(it - value) >= 1_000L }
                        }
                    }
                }
            } else {
                viewModel.currentPosition.collect { value = it }
            }
        }
    var dragFraction by remember { mutableFloatStateOf(-1f) }
    var pendingSeek by rememberPendingSeekPosition(
        songId = songId,
        durationMs = duration,
        enabled = canSeek && !isLive && duration > 0L,
        position = { sampledPositionState.value },
        renderedPosition = { displayedPositionState.value },
    )
    val safeDuration = duration.coerceAtLeast(1L)
    val effectiveMs =
        when {
            dragFraction >= 0f -> (dragFraction * safeDuration).toLong()
            pendingSeek != null -> pendingSeek?.targetMs ?: displayedPositionState.value
            else -> displayedPositionState.value
        }.coerceIn(0L, safeDuration)
    val fraction = if (dragFraction >= 0f) dragFraction else (effectiveMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    val remainingMs = (safeDuration - effectiveMs).coerceAtLeast(0L)
    val positionCd = stringResource(Res.string.cd_playback_position)

    Column(modifier = modifier.fillMaxWidth()) {
        MornyeCapsuleSlider(
            value = fraction,
            enabled = canSeek && !isLive && duration > 0L,
            activeColor = contentColor.copy(alpha = if (dragFraction >= 0f) 1f else 0.88f),
            inactiveColor = contentColor.copy(alpha = 0.22f),
            onValueChange = { newFrac -> dragFraction = newFrac },
            onValueChangeFinished = {
                if (dragFraction >= 0f && canSeek && !isLive && duration > 0L) {
                    val targetFraction = dragFraction.coerceIn(0f, 1f)
                    val seek =
                        PendingSeekPosition(
                            targetMs = (targetFraction.toDouble() * duration).toLong(),
                            previousPositionMs = viewModel.currentPosition.value,
                        )
                    if (viewModel.seekTo(targetFraction, duration, songId)) pendingSeek = seek
                }
                dragFraction = -1f
            },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .onSizeChanged { trackWidthPx = it.width }
                    .semantics { contentDescription = positionCd },
        )
        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isLive) {
                LiveBadge()
            } else {
                Text(
                    text = formatDuration(effectiveMs),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = contentColor.copy(alpha = 0.72f),
                )
                Text(
                    text = "-${formatDuration(remainingMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = contentColor.copy(alpha = 0.72f),
                )
            }
        }
    }
}

/**
 * Unboxed bold transport row matching Mornye / Apple Music Now Playing controls.
 */
@Composable
internal fun MornyePrimaryControls(
    isPlaying: Boolean,
    isLoading: Boolean,
    showLoadingIndicator: Boolean,
    contentColor: Color,
    playPauseFocusRequester: FocusRequester,
    onSkipPrevious: () -> Unit,
    onTogglePlay: () -> Unit,
    onSkipNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MornyeTransportIconButton(
            icon = MetrolistIcons.Rounded.SkipPrevious,
            contentDescription = stringResource(Res.string.previous),
            tint = contentColor,
            size = 64.dp,
            iconSize = 40.dp,
            onClick = onSkipPrevious,
        )
        MornyePlayPauseButton(
            isPlaying = isPlaying,
            isLoading = isLoading,
            showLoadingIndicator = showLoadingIndicator,
            tint = contentColor,
            focusRequester = playPauseFocusRequester,
            onClick = onTogglePlay,
        )
        MornyeTransportIconButton(
            icon = MetrolistIcons.Rounded.SkipNext,
            contentDescription = stringResource(Res.string.next),
            tint = contentColor,
            size = 64.dp,
            iconSize = 40.dp,
            onClick = onSkipNext,
        )
    }
}

@Composable
private fun MornyeTransportIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    size: Dp,
    iconSize: Dp,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.84f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "mornyeTransportScale",
    )
    Box(
        modifier =
            Modifier
                .size(size)
                .clip(CircleShape)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }.background(if (pressed) tint.copy(alpha = 0.14f) else Color.Transparent)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(iconSize),
        )
    }
}

@Composable
private fun MornyePlayPauseButton(
    isPlaying: Boolean,
    isLoading: Boolean,
    showLoadingIndicator: Boolean,
    tint: Color,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.86f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "mornyePlayScale",
    )
    val cd = stringResource(if (isPlaying) Res.string.pause else Res.string.play)
    Box(
        modifier =
            Modifier
                .size(80.dp)
                .focusRequester(focusRequester)
                .focusable()
                .clip(CircleShape)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }.background(if (pressed) tint.copy(alpha = 0.14f) else Color.Transparent)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (isLoading && showLoadingIndicator) {
            CircularProgressIndicator(
                color = tint,
                strokeWidth = 3.dp,
                modifier = Modifier.size(38.dp),
            )
        } else {
            Icon(
                imageVector = if (isPlaying) MetrolistIcons.Rounded.Pause else MetrolistIcons.Rounded.PlayArrow,
                contentDescription = cd,
                tint = tint,
                modifier = Modifier.size(54.dp),
            )
        }
    }
}

/**
 * Mornye-style bottom bar with a slim capsule volume slider and floating Liquid Glass
 * pill buttons (Lyrics, Shuffle, Repeat, Sleep Timer, Queue, More).
 */
@Composable
internal fun MornyeBottomBar(
    isLyricsVisible: Boolean,
    onToggleLyrics: () -> Unit,
    isShuffleOn: Boolean,
    onToggleShuffle: (() -> Unit)?,
    repeatMode: Int,
    onToggleRepeat: () -> Unit,
    sleepTimerState: SleepTimerState,
    onShowSleepTimer: () -> Unit,
    onOpenQueue: () -> Unit,
    onShowPlayerMenu: () -> Unit,
    contentColor: Color,
    navigationBarBottomPadding: Dp,
    modifier: Modifier = Modifier,
) {
    val playerConnection = LocalPlayerSession.current
    val volume by playerConnection?.volume?.collectAsState() ?: remember { mutableFloatStateOf(1f) }
    var lastAudibleVolume by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(volume) {
        if (volume > 0.01f) lastAudibleVolume = volume
    }
    val config = LocalLiquidGlassConfig.current
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val haptics = rememberMetrolistHaptics()
    val effectiveConfig = if (config.enabled) config else config.copy(enabled = true)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = navigationBarBottomPadding + 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Slim capsule volume bar matching Mornye / Apple Music.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector =
                    if (volume > 0.01f) {
                        MetrolistIcons.AutoMirrored.Filled.VolumeDown
                    } else {
                        MetrolistIcons.AutoMirrored.Filled.VolumeOff
                    },
                contentDescription = stringResource(if (volume > 0.01f) Res.string.mute else Res.string.unmute),
                tint = contentColor.copy(alpha = 0.72f),
                modifier =
                    Modifier
                        .size(20.dp)
                        .clickable {
                            haptics.perform(HapticEvent.PRESS)
                            if (volume > 0.01f) {
                                playerConnection?.setVolume(0f)
                            } else {
                                playerConnection?.setVolume(lastAudibleVolume.coerceAtLeast(0.25f))
                            }
                        },
            )
            MornyeCapsuleSlider(
                value = volume.coerceIn(0f, 1f),
                restingHeight = 5.dp,
                activeHeight = 9.dp,
                activeColor = contentColor.copy(alpha = 0.85f),
                inactiveColor = contentColor.copy(alpha = 0.22f),
                onValueChange = { playerConnection?.setVolume(it) },
                modifier =
                    Modifier
                        .weight(1f)
                        .semantics { contentDescription = "" },
            )
            Icon(
                imageVector = MetrolistIcons.AutoMirrored.Filled.VolumeUp,
                contentDescription = stringResource(Res.string.volume),
                tint = contentColor.copy(alpha = 0.72f),
                modifier =
                    Modifier
                        .size(20.dp)
                        .clickable {
                            haptics.perform(HapticEvent.PRESS)
                            playerConnection?.setVolume(1f)
                        },
            )
        }

        // Floating glass action pill row.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MornyeGlassActionCircle(
                icon = MetrolistIcons.Default.Lyrics,
                contentDescription = stringResource(Res.string.lyrics),
                active = isLyricsVisible,
                contentColor = contentColor,
                config = effectiveConfig,
                darkTheme = darkTheme,
                onClick = {
                    haptics.toggle(!isLyricsVisible)
                    onToggleLyrics()
                },
            )
            if (onToggleShuffle != null) {
                MornyeGlassActionCircle(
                    icon = MetrolistIcons.Rounded.Shuffle,
                    contentDescription = stringResource(Res.string.shuffle),
                    active = isShuffleOn,
                    contentColor = contentColor,
                    config = effectiveConfig,
                    darkTheme = darkTheme,
                    onClick = {
                        haptics.toggle(!isShuffleOn)
                        onToggleShuffle()
                    },
                )
            }
            MornyeGlassActionCircle(
                icon = if (repeatMode == 1) MetrolistIcons.Rounded.RepeatOne else MetrolistIcons.Rounded.Repeat,
                contentDescription = stringResource(Res.string.repeat),
                active = repeatMode != 0,
                contentColor = contentColor,
                config = effectiveConfig,
                darkTheme = darkTheme,
                onClick = {
                    haptics.perform(HapticEvent.PRESS)
                    onToggleRepeat()
                },
            )
            MornyeGlassActionCircle(
                icon = MetrolistIcons.Default.Bedtime,
                contentDescription = stringResource(Res.string.sleep_timer),
                active = sleepTimerState.isActive,
                contentColor = contentColor,
                config = effectiveConfig,
                darkTheme = darkTheme,
                onClick = {
                    haptics.perform(HapticEvent.PRESS)
                    onShowSleepTimer()
                },
            )
            MornyeGlassActionCircle(
                icon = MetrolistIcons.AutoMirrored.Rounded.QueueMusic,
                contentDescription = stringResource(Res.string.queue),
                active = false,
                contentColor = contentColor,
                config = effectiveConfig,
                darkTheme = darkTheme,
                onClick = {
                    haptics.perform(HapticEvent.PRESS)
                    onOpenQueue()
                },
            )
            MornyeGlassActionCircle(
                icon = MetrolistIcons.Default.MoreVert,
                contentDescription = stringResource(Res.string.more_options),
                active = false,
                contentColor = contentColor,
                config = effectiveConfig,
                darkTheme = darkTheme,
                onClick = {
                    haptics.perform(HapticEvent.PRESS)
                    onShowPlayerMenu()
                },
            )
        }
    }
}

@Composable
private fun MornyeGlassActionCircle(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    contentColor: Color,
    config: LiquidGlassConfig,
    darkTheme: Boolean,
    onClick: () -> Unit,
) {
    val bg by animateColorAsState(
        targetValue =
            if (active) {
                contentColor.copy(alpha = 0.90f)
            } else {
                Color.White.copy(alpha = 0.14f)
            },
        label = "mornyeActionBg",
    )
    val fg by animateColorAsState(
        targetValue =
            if (active) {
                if (contentColor.luminance() > 0.5f) Color.Black else Color.White
            } else {
                contentColor.copy(alpha = 0.88f)
            },
        label = "mornyeActionFg",
    )
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMedium),
        label = "mornyeActionScale",
    )
    Box(
        modifier =
            Modifier
                .size(42.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }.clip(CircleShape)
                .background(bg)
                .liquidGlassRim(
                    shape = CircleShape,
                    config = config,
                    darkTheme = darkTheme,
                    intensity = if (active) 0.6f else 1f,
                ).clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = fg,
            modifier = Modifier.size(20.dp),
        )
    }
}
