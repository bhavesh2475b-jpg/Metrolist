@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.shared.ui.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ShortNavigationBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.metrolist.shared.ui.components.focusOutline
import com.metrolist.shared.ui.haptics.HapticEvent
import com.metrolist.shared.ui.haptics.rememberMetrolistHaptics
import com.metrolist.shared.ui.theme.LiquidGlassSampledBackdrop
import com.metrolist.shared.ui.theme.LocalLiquidGlassBackdropHost
import com.metrolist.shared.ui.theme.LocalLiquidGlassConfig
import com.metrolist.shared.ui.theme.kyantLiquidGlass
import com.metrolist.shared.ui.theme.liquidGlassPress
import com.metrolist.shared.ui.theme.liquidGlassRim
import kotlin.math.roundToInt

val LocalFloatingNavBar = compositionLocalOf { false }

private val FloatingBarHeight = 64.dp
private val FloatingItemHeight = 48.dp
private val FloatingBarShadow = 6.dp
private val GlassNavHeight = 62.dp
private val GlassNavPadding = 4.dp

@Composable
internal fun <T> FloatingNavigation(
    items: List<AdaptiveNavigationItem<T>>,
    selectedKey: T?,
    onSelect: (T) -> Unit,
    navigationVisible: Boolean,
    separateKey: T?,
    itemModifier: @Composable (T) -> Modifier,
    onBarHeightChanged: (Dp) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val liquidGlassConfig = LocalLiquidGlassConfig.current
    // Snap like the classic bar: animating the size clips the pill and moves the mini player every frame.
    if (navigationVisible) {
        val barModifier =
            modifier.onSizeChanged { size ->
                onBarHeightChanged(with(density) { size.height.toDp() })
            }
        if (liquidGlassConfig.enabled) {
            LiquidGlassNavigationBar(
                items = items,
                selectedKey = selectedKey,
                onSelect = onSelect,
                separateKey = separateKey,
                itemModifier = itemModifier,
                modifier = barModifier,
            )
        } else {
            FloatingNavigationBar(
                items = items,
                selectedKey = selectedKey,
                onSelect = onSelect,
                separateKey = separateKey,
                itemModifier = itemModifier,
                modifier = barModifier,
            )
        }
    }
}

/**
 * Mornye-inspired Liquid Glass floating tab bar with live backdrop refraction,
 * specular rim lighting, spring-sliding selection lens pill, and separate Search glass orb.
 */
@Composable
private fun <T> LiquidGlassNavigationBar(
    items: List<AdaptiveNavigationItem<T>>,
    selectedKey: T?,
    onSelect: (T) -> Unit,
    separateKey: T?,
    itemModifier: @Composable (T) -> Modifier,
    modifier: Modifier = Modifier,
) {
    val config = LocalLiquidGlassConfig.current
    val haptics = rememberMetrolistHaptics()
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val pillItems = items.filter { it.key != separateKey }
    val separateItem = items.firstOrNull { it.key == separateKey }
    val selectedIndex = pillItems.indexOfFirst { it.key == selectedKey }

    val activeColor = MaterialTheme.colorScheme.primary
    val inactiveColor =
        if (darkTheme) {
            Color.White.copy(alpha = 0.82f)
        } else {
            Color(0xFF16161A).copy(alpha = 0.78f)
        }

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .windowInsetsPadding(ShortNavigationBarDefaults.windowInsets)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (pillItems.isNotEmpty()) {
            val parentBackdropHost = LocalLiquidGlassBackdropHost.current
            val tabsBackdrop = rememberLayerBackdrop()
            Box(
                modifier =
                    Modifier
                        .weight(1f, fill = true)
                        .height(GlassNavHeight)
                        .then(
                            if (parentBackdropHost != null) {
                                Modifier.kyantLiquidGlass(
                                    backdrop = parentBackdropHost.backdrop,
                                    shape = CircleShape,
                                    config = config,
                                    darkTheme = darkTheme,
                                    refractionHeight = 14.dp,
                                    refractionAmount = 26.dp,
                                    depthEffect = true,
                                    chromaticAberration = config.fullLiquidGlass,
                                    shadowElevation = 10.dp,
                                    exportedBackdrop = tabsBackdrop,
                                )
                            } else {
                                Modifier
                                    .shadow(elevation = 10.dp, shape = CircleShape, clip = false)
                                    .clip(CircleShape)
                                    .liquidGlassRim(shape = CircleShape, config = config, darkTheme = darkTheme)
                            },
                        ).liquidGlassPress(
                            enabled = true,
                            maxSwellDp = 3.dp,
                            maxLeanDp = 2.5.dp,
                            highlightAlpha = if (darkTheme) 0.14f else 0.22f,
                            highlightShape = CircleShape,
                        ),
            ) {
                if (parentBackdropHost == null) {
                    LiquidGlassSampledBackdrop(
                        shape = CircleShape,
                        cornerRadius = GlassNavHeight / 2,
                        config = config,
                        darkTheme = darkTheme,
                        backdropHost = null,
                        refractionDepth = 0.58f,
                        modifier = Modifier.matchParentSize(),
                    )
                }
                BoxWithConstraints(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .padding(GlassNavPadding),
                ) {
                    val density = LocalDensity.current
                    val itemCount = pillItems.size.coerceAtLeast(1)
                    val slotWidth = maxWidth / itemCount
                    val slotWidthPx = with(density) { slotWidth.toPx() }
                    val trackWidthPx = with(density) { maxWidth.toPx() }

                    var isDraggingLens by remember { mutableStateOf(false) }
                    var dragCenterPx by remember { mutableFloatStateOf(0f) }
                    var lastHapticSlot by remember { mutableIntStateOf(selectedIndex) }

                    val targetCenterPx =
                        if (isDraggingLens) {
                            dragCenterPx
                        } else {
                            (selectedIndex.coerceAtLeast(0) + 0.5f) * slotWidthPx
                        }
                    val animatedCenterPx by animateFloatAsState(
                        targetValue = targetCenterPx,
                        animationSpec =
                            if (isDraggingLens) {
                                spring(dampingRatio = 0.86f, stiffness = 920f)
                            } else {
                                spring(dampingRatio = 0.68f, stiffness = 380f)
                            },
                        label = "liquidGlassLensCenter",
                    )
                    val lensScaleX by animateFloatAsState(
                        targetValue = if (isDraggingLens) 1.18f else 1f,
                        animationSpec = spring(dampingRatio = 0.60f, stiffness = 420f),
                        label = "liquidGlassLensScaleX",
                    )
                    val lensScaleY by animateFloatAsState(
                        targetValue = if (isDraggingLens) 1.20f else 1f,
                        animationSpec = spring(dampingRatio = 0.60f, stiffness = 420f),
                        label = "liquidGlassLensScaleY",
                    )
                    val lensAlpha by animateFloatAsState(
                        targetValue = if (isDraggingLens) 0.24f else 0.16f,
                        label = "liquidGlassLensAlpha",
                    )

                    if (selectedIndex >= 0 || isDraggingLens) {
                        val lensFill =
                            if (darkTheme) {
                                Color.White.copy(alpha = lensAlpha + (1f - config.clarityFraction) * 0.08f)
                            } else {
                                Color.Black.copy(alpha = (lensAlpha * 0.55f) + (1f - config.clarityFraction) * 0.05f)
                            }
                        val combinedBackdrop =
                            if (parentBackdropHost != null) {
                                rememberCombinedBackdrop(parentBackdropHost.backdrop, tabsBackdrop)
                            } else {
                                null
                            }
                        // Moving lens pill that swells & tracks horizontal drag (Kyant0 LiquidBottomTabs dual-layer refraction).
                        Box(
                            modifier =
                                Modifier
                                    .offset {
                                        IntOffset((animatedCenterPx - slotWidthPx * 0.5f).roundToInt(), 0)
                                    }.width(slotWidth)
                                    .fillMaxHeight()
                                    .then(
                                        if (combinedBackdrop != null) {
                                            Modifier.kyantLiquidGlass(
                                                backdrop = combinedBackdrop,
                                                shape = CircleShape,
                                                config = config,
                                                darkTheme = darkTheme,
                                                tintOverride = lensFill,
                                                blurRadiusOverride = if (isDraggingLens) 1.dp else 3.dp,
                                                refractionHeight = if (isDraggingLens) 12.dp else 8.dp,
                                                refractionAmount = if (isDraggingLens) 22.dp else 14.dp,
                                                depthEffect = true,
                                                chromaticAberration = isDraggingLens || config.fullLiquidGlass,
                                                highlightIntensity = if (isDraggingLens) 1f else 0.72f,
                                                layerBlock = {
                                                    scaleX = lensScaleX
                                                    scaleY = lensScaleY
                                                },
                                            )
                                        } else {
                                            Modifier
                                                .graphicsLayer {
                                                    scaleX = lensScaleX
                                                    scaleY = lensScaleY
                                                }.clip(CircleShape)
                                                .background(lensFill)
                                                .then(
                                                    if (config.outlines) {
                                                        Modifier.border(
                                                            width = if (isDraggingLens) 1.dp else 0.7.dp,
                                                            brush =
                                                                Brush.verticalGradient(
                                                                    colors =
                                                                        if (darkTheme) {
                                                                            listOf(
                                                                                Color.White.copy(alpha = if (isDraggingLens) 0.44f else 0.28f),
                                                                                Color.White.copy(alpha = if (isDraggingLens) 0.10f else 0.04f),
                                                                            )
                                                                        } else {
                                                                            listOf(
                                                                                Color.White.copy(alpha = if (isDraggingLens) 0.88f else 0.70f),
                                                                                Color.Black.copy(alpha = 0.06f),
                                                                            )
                                                                        },
                                                                ),
                                                            shape = CircleShape,
                                                        )
                                                    } else {
                                                        Modifier
                                                    },
                                                )
                                        },
                                    ),
                        )
                    }
                    Row(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .pointerInput(pillItems, slotWidthPx, trackWidthPx, selectedKey) {
                                    detectHorizontalDragGestures(
                                        onDragStart = { start ->
                                            val minCenter = slotWidthPx * 0.5f
                                            val maxCenter = (trackWidthPx - slotWidthPx * 0.5f).coerceAtLeast(minCenter)
                                            isDraggingLens = true
                                            dragCenterPx = start.x.coerceIn(minCenter, maxCenter)
                                            lastHapticSlot = (dragCenterPx / slotWidthPx).toInt().coerceIn(0, pillItems.lastIndex)
                                        },
                                        onHorizontalDrag = { change, dragAmount ->
                                            val minCenter = slotWidthPx * 0.5f
                                            val maxCenter = (trackWidthPx - slotWidthPx * 0.5f).coerceAtLeast(minCenter)
                                            dragCenterPx = (dragCenterPx + dragAmount).coerceIn(minCenter, maxCenter)
                                            val hoveredSlot = (dragCenterPx / slotWidthPx).toInt().coerceIn(0, pillItems.lastIndex)
                                            if (hoveredSlot != lastHapticSlot) {
                                                lastHapticSlot = hoveredSlot
                                                haptics.perform(HapticEvent.PRESS)
                                            }
                                            change.consume()
                                        },
                                        onDragEnd = {
                                            val targetIdx = (dragCenterPx / slotWidthPx).toInt().coerceIn(0, pillItems.lastIndex)
                                            val targetItem = pillItems[targetIdx]
                                            isDraggingLens = false
                                            if (targetItem.key != selectedKey) {
                                                onSelect(targetItem.key)
                                            }
                                        },
                                        onDragCancel = {
                                            isDraggingLens = false
                                        },
                                    )
                                },
                    ) {
                        val activeHoverIndex =
                            if (isDraggingLens && slotWidthPx > 0f) {
                                (dragCenterPx / slotWidthPx).toInt().coerceIn(0, pillItems.lastIndex)
                            } else {
                                selectedIndex
                            }
                        pillItems.forEachIndexed { index, item ->
                            val selected = index == activeHoverIndex
                            val interactionSource = remember { MutableInteractionSource() }
                            val pressed by interactionSource.collectIsPressedAsState()
                            val pressScale by animateFloatAsState(
                                targetValue = if (pressed || (isDraggingLens && selected)) 1.09f else 1f,
                                animationSpec = spring(dampingRatio = 0.60f, stiffness = Spring.StiffnessMedium),
                                label = "liquidGlassTabScale",
                            )
                            val itemColor by animateColorAsState(
                                targetValue = if (selected) activeColor else inactiveColor,
                                label = "liquidGlassTabColor",
                            )
                            Column(
                                modifier =
                                    itemModifier(item.key)
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(CircleShape)
                                        .focusOutline(CircleShape)
                                        .selectable(
                                            selected = item.key == selectedKey,
                                            onClick = { onSelect(item.key) },
                                            role = Role.Tab,
                                            interactionSource = interactionSource,
                                            indication = null,
                                        ).graphicsLayer {
                                            scaleX = pressScale
                                            scaleY = pressScale
                                        },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = if (selected) item.selectedIcon else item.icon,
                                    contentDescription = item.label,
                                    tint = itemColor,
                                    modifier = Modifier.size(22.dp),
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = item.label,
                                    color = itemColor,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (separateItem != null) {
            val selected = separateItem.key == selectedKey
            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val pressScale by animateFloatAsState(
                targetValue = if (pressed) 1.10f else 1f,
                animationSpec = spring(dampingRatio = 0.60f, stiffness = Spring.StiffnessMedium),
                label = "liquidGlassSearchScale",
            )
            val orbTint =
                if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = if (darkTheme) 0.34f else 0.22f)
                } else {
                    config.bodyTintColor(darkTheme)
                }
            val contentTint by animateColorAsState(
                targetValue = if (selected) activeColor else inactiveColor,
                label = "liquidGlassSearchTint",
            )
            val orbBackdropHost = LocalLiquidGlassBackdropHost.current
            Box(
                modifier =
                    itemModifier(separateItem.key)
                        .size(GlassNavHeight)
                        .then(
                            if (orbBackdropHost != null) {
                                Modifier.kyantLiquidGlass(
                                    backdrop = orbBackdropHost.backdrop,
                                    shape = CircleShape,
                                    config = config,
                                    darkTheme = darkTheme,
                                    tintOverride = orbTint,
                                    refractionHeight = 14.dp,
                                    refractionAmount = 26.dp,
                                    depthEffect = true,
                                    chromaticAberration = true,
                                    shadowElevation = 10.dp,
                                    layerBlock = {
                                        scaleX = pressScale
                                        scaleY = pressScale
                                    },
                                )
                            } else {
                                Modifier
                                    .graphicsLayer {
                                        scaleX = pressScale
                                        scaleY = pressScale
                                    }.shadow(elevation = 10.dp, shape = CircleShape, clip = false)
                                    .clip(CircleShape)
                                    .liquidGlassRim(shape = CircleShape, config = config, darkTheme = darkTheme)
                            },
                        ).liquidGlassPress(
                            enabled = true,
                            maxSwellDp = 3.5.dp,
                            maxLeanDp = 3.dp,
                            highlightAlpha = if (darkTheme) 0.18f else 0.26f,
                            highlightShape = CircleShape,
                        ).focusOutline(CircleShape)
                        .selectable(
                            selected = selected,
                            onClick = { onSelect(separateItem.key) },
                            role = Role.Tab,
                            interactionSource = interactionSource,
                            indication = null,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                if (orbBackdropHost == null) {
                    LiquidGlassSampledBackdrop(
                        shape = CircleShape,
                        cornerRadius = GlassNavHeight / 2,
                        config = config,
                        darkTheme = darkTheme,
                        backdropHost = null,
                        tintOverride = orbTint,
                        refractionDepth = 0.62f,
                        modifier = Modifier.matchParentSize(),
                    )
                }
                Icon(
                    imageVector = if (selected) separateItem.selectedIcon else separateItem.icon,
                    contentDescription = separateItem.label,
                    tint = contentTint,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

@Composable
private fun <T> FloatingNavigationBar(
    items: List<AdaptiveNavigationItem<T>>,
    selectedKey: T?,
    onSelect: (T) -> Unit,
    separateKey: T?,
    itemModifier: @Composable (T) -> Modifier,
    modifier: Modifier = Modifier,
) {
    val pillItems = items.filter { it.key != separateKey }
    val separateItem = items.firstOrNull { it.key == separateKey }

    Row(
        modifier =
            modifier
                .wrapContentWidth()
                .windowInsetsPadding(ShortNavigationBarDefaults.windowInsets)
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            modifier = Modifier.wrapContentWidth().height(FloatingBarHeight),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shadowElevation = FloatingBarShadow,
        ) {
            Row(
                modifier = Modifier.wrapContentWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                pillItems.forEach { item ->
                    FloatingNavigationItem(
                        item = item,
                        selected = item.key == selectedKey,
                        onClick = { onSelect(item.key) },
                        modifier = itemModifier(item.key),
                    )
                }
            }
        }

        if (separateItem != null) {
            val selected = separateItem.key == selectedKey
            val container by animateColorAsState(
                if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                label = "floatingSearchContainer",
            )
            val content by animateColorAsState(
                if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                label = "floatingSearchContent",
            )
            Surface(
                onClick = { onSelect(separateItem.key) },
                modifier = Modifier.size(FloatingBarHeight).then(itemModifier(separateItem.key)),
                shape = CircleShape,
                color = container,
                contentColor = content,
                shadowElevation = FloatingBarShadow,
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    Icon(
                        imageVector = if (selected) separateItem.selectedIcon else separateItem.icon,
                        contentDescription = separateItem.label,
                    )
                }
            }
        }
    }
}

@Composable
private fun <T> FloatingNavigationItem(
    item: AdaptiveNavigationItem<T>,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val indicator by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0f),
        label = "floatingItemIndicator",
    )
    val contentColor by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        label = "floatingItemContent",
    )
    Row(
        modifier =
            modifier
                .height(FloatingItemHeight)
                .clip(CircleShape)
                .background(indicator)
                .focusOutline(CircleShape)
                .selectable(
                    selected = selected,
                    onClick = onClick,
                    role = Role.Tab,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = ripple(enableFocusIndication = false),
                ).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        AnimatedVisibility(
            visible = selected,
            enter = fadeIn() + expandHorizontally(spring(dampingRatio = 0.9f, stiffness = 700f)),
            exit = fadeOut() + shrinkHorizontally(spring(dampingRatio = 0.9f, stiffness = 700f)),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(imageVector = item.selectedIcon, contentDescription = null, tint = contentColor)
                Spacer(Modifier.width(8.dp))
            }
        }
        Text(
            text = item.label,
            color = contentColor,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
