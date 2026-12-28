/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.next
import com.metrolist.shared.generated.resources.pause
import com.metrolist.shared.generated.resources.play
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.previewThumbnailUrl
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.settings.displayNames
import com.metrolist.shared.ui.components.images.AsyncImage
import com.metrolist.shared.ui.haptics.HapticEvent
import com.metrolist.shared.ui.haptics.rememberMetrolistHaptics
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.theme.LiquidGlassSampledBackdrop
import com.metrolist.shared.ui.theme.LocalLiquidGlassBackdropHost
import com.metrolist.shared.ui.theme.LocalLiquidGlassConfig
import com.metrolist.shared.ui.theme.kyantLiquidGlass
import com.metrolist.shared.ui.theme.liquidGlassPress
import com.metrolist.shared.ui.theme.liquidGlassRim
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Floating Liquid Glass mini-player capsule powered by Kyant0's AndroidLiquidGlass `drawBackdrop`:
 * - Full-pill 64.dp capsule floating above the tab bar with real vibrancy, Gaussian blur, analytical
 *   rounded-rect lens refraction, specular Highlight, soft Shadow, and InnerShadow
 * - Compact 44.dp rounded-square cover artwork
 * - Crisp title/artist with marquee & slim inner bottom progress bar
 * - Clean Play/Pause and Next icons + press-give physics + horizontal swipe-to-skip
 */
@Composable
fun MornyeLiquidGlassMiniPlayer(
    song: SongItem,
    isPlaying: Boolean,
    isLoading: Boolean,
    progress: () -> Float,
    canSkipNext: Boolean,
    canSkipPrevious: Boolean,
    playbackEnabled: Boolean,
    marqueeModifier: Modifier,
    onTogglePlay: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberMetrolistHaptics()
    val config = LocalLiquidGlassConfig.current
    val backdropHost = LocalLiquidGlassBackdropHost.current
    val sheetContainer = LocalPlayerSheetContainer.current
    val effectiveConfig = if (config.enabled) config else config.copy(enabled = true)
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val contentColor = if (darkTheme) Color.White else Color(0xFF101014)
    val secondaryColor = contentColor.copy(alpha = if (darkTheme) 0.80f else 0.76f)
    val capsuleShape = CircleShape
    // Slightly higher frosted opacity on the mini-player keeps title/artist legible over scrolled content.
    val miniPlayerTint =
        if (darkTheme) {
            val base = if (effectiveConfig.pureBlack) Color(0xFF0A0A0D) else Color(0xFF18181D)
            base.copy(alpha = (0.68f - effectiveConfig.clarityFraction * 0.24f).coerceIn(0.42f, 0.74f))
        } else {
            Color(0xFFFCFCFE).copy(alpha = (0.86f - effectiveConfig.clarityFraction * 0.20f).coerceIn(0.62f, 0.90f))
        }
    val sheetStyle =
        remember {
            PlayerSheetContainerStyle(
                color = Color.Transparent,
                cornerRadius = 32.dp,
                expressive = false,
                elevation = 0.dp,
                border = null,
            )
        }
    SideEffect { sheetContainer?.style = sheetStyle }

    val layoutDirection = LocalLayoutDirection.current
    val coroutineScope = rememberCoroutineScope()
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var returnAnimation by remember { mutableStateOf<Job?>(null) }
    val sensitivityFactor = (173f - Settings.shared.swipeSensitivity.coerceIn(0f, 100f)) / 100f
    val swipeThreshold = with(LocalDensity.current) { 80.dp.toPx() } * sensitivityFactor

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.992f else 1f,
        animationSpec = spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMedium),
        label = "mornyeMiniPressScale",
    )

    val playLabel = stringResource(if (isPlaying) Res.string.pause else Res.string.play)
    val nextLabel = stringResource(Res.string.next)
    val artShape = RoundedCornerShape(10.dp)

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .height(64.dp)
                .then(
                    if (sheetContainer == null) {
                        Modifier
                    } else {
                        Modifier.onGloballyPositioned { child ->
                            sheetContainer.coordinates?.takeIf { it.isAttached }?.let { parent ->
                                sheetContainer.bounds =
                                    Rect(
                                        parent.localPositionOf(child, Offset.Zero),
                                        parent.localPositionOf(child, Offset(child.size.width.toFloat(), child.size.height.toFloat())),
                                    )
                            }
                        }
                    },
                ).then(
                    if (backdropHost != null) {
                        Modifier.kyantLiquidGlass(
                            backdrop = backdropHost.backdrop,
                            shape = capsuleShape,
                            config = effectiveConfig,
                            darkTheme = darkTheme,
                            tintOverride = miniPlayerTint,
                            refractionHeight = 14.dp,
                            refractionAmount = 26.dp,
                            depthEffect = true,
                            chromaticAberration = effectiveConfig.fullLiquidGlass,
                            shadowElevation = 10.dp,
                            layerBlock = {
                                translationX = dragOffsetX
                                scaleX = pressScale
                                scaleY = pressScale
                            },
                        )
                    } else {
                        Modifier
                            .graphicsLayer {
                                translationX = dragOffsetX
                                scaleX = pressScale
                                scaleY = pressScale
                            }.shadow(elevation = 10.dp, shape = capsuleShape, clip = false)
                            .clip(capsuleShape)
                            .liquidGlassRim(
                                shape = capsuleShape,
                                config = effectiveConfig,
                                darkTheme = darkTheme,
                            )
                    },
                ).liquidGlassPress(
                    enabled = true,
                    maxSwellDp = 3.5.dp,
                    maxLeanDp = 3.dp,
                    highlightAlpha = if (darkTheme) 0.16f else 0.24f,
                    highlightShape = capsuleShape,
                ).pointerInput(canSkipNext, canSkipPrevious, layoutDirection, swipeThreshold) {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            returnAnimation?.cancel()
                            dragOffsetX = 0f
                        },
                        onDragEnd = {
                            val logicalOffset = if (layoutDirection == LayoutDirection.Rtl) -dragOffsetX else dragOffsetX
                            if (logicalOffset < -swipeThreshold && canSkipNext) {
                                onSkipNext()
                            } else if (logicalOffset > swipeThreshold && canSkipPrevious) {
                                onSkipPrevious()
                            }
                            returnAnimation?.cancel()
                            returnAnimation =
                                coroutineScope.launch {
                                    Animatable(dragOffsetX).animateTo(
                                        targetValue = 0f,
                                        animationSpec =
                                            spring(
                                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                                stiffness = Spring.StiffnessLow,
                                            ),
                                    ) { dragOffsetX = value }
                                }
                        },
                        onDragCancel = {
                            returnAnimation?.cancel()
                            returnAnimation =
                                coroutineScope.launch {
                                    Animatable(dragOffsetX).animateTo(0f) { dragOffsetX = value }
                                }
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            dragOffsetX += dragAmount
                            change.consume()
                        },
                    )
                }.clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onExpand,
                ),
    ) {
        if (backdropHost == null) {
            LiquidGlassSampledBackdrop(
                shape = capsuleShape,
                cornerRadius = 32.dp,
                config = effectiveConfig,
                darkTheme = darkTheme,
                backdropHost = null,
                tintOverride = miniPlayerTint,
                refractionDepth = 0.54f,
                modifier = Modifier.matchParentSize(),
                fallbackContent =
                    song.previewThumbnailUrl?.let { url ->
                        {
                            AsyncImage(
                                url = url,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    },
            )
        }

        Row(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(start = 10.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AsyncImage(
                url = song.previewThumbnailUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier
                        .size(44.dp)
                        .shadow(elevation = 4.dp, shape = artShape, clip = false)
                        .clip(artShape),
            )
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = marqueeModifier,
                )
                val artistText = song.artists.displayNames()
                if (artistText.isNotEmpty()) {
                    Text(
                        text = artistText,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(6.dp))
            Box(
                modifier =
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(
                            enabled = playbackEnabled && !isLoading,
                            role = Role.Button,
                            onClick = {
                                haptics.toggle(!isPlaying)
                                onTogglePlay()
                            },
                        ).semantics { contentDescription = playLabel },
                contentAlignment = Alignment.Center,
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        color = contentColor,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Icon(
                        imageVector = if (isPlaying) MetrolistIcons.Rounded.Pause else MetrolistIcons.Rounded.PlayArrow,
                        contentDescription = playLabel,
                        tint = contentColor,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
            Box(
                modifier =
                    Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .clickable(
                            enabled = canSkipNext,
                            role = Role.Button,
                            onClick = {
                                haptics.perform(HapticEvent.PRESS)
                                onSkipNext()
                            },
                        ).semantics { contentDescription = nextLabel },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = MetrolistIcons.Rounded.SkipNext,
                    contentDescription = nextLabel,
                    tint = if (canSkipNext) contentColor else contentColor.copy(alpha = 0.35f),
                    modifier = Modifier.size(24.dp),
                )
            }
        }

        // Slim inset progress line tucked along the bottom edge of the floating capsule.
        if (!song.isLive) {
            val frac = progress().coerceIn(0f, 1f)
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 3.dp)
                        .height(2.dp)
                        .clip(CircleShape)
                        .background(contentColor.copy(alpha = 0.20f)),
            ) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth(frac)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(contentColor.copy(alpha = 0.86f)),
                )
            }
        }
    }
}
