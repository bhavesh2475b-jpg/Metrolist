@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.shared.ui.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.metrolist.shared.ui.components.focusOutline
import com.metrolist.shared.ui.theme.LiquidGlassSampledBackdrop
import com.metrolist.shared.ui.theme.LocalLiquidGlassConfig
import com.metrolist.shared.ui.theme.liquidGlassRim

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
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val pillItems = items.filter { it.key != separateKey }
    val separateItem = items.firstOrNull { it.key == separateKey }
    val selectedIndex = pillItems.indexOfFirst { it.key == selectedKey }

    val activeColor = MaterialTheme.colorScheme.primary
    val inactiveColor =
        if (darkTheme) {
            Color.White.copy(alpha = 0.72f)
        } else {
            Color(0xFF1C1C1E).copy(alpha = 0.68f)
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
            Box(
                modifier =
                    Modifier
                        .weight(1f, fill = true)
                        .height(GlassNavHeight)
                        .shadow(elevation = 10.dp, shape = CircleShape, clip = false)
                        .clip(CircleShape)
                        .liquidGlassRim(shape = CircleShape, config = config, darkTheme = darkTheme),
            ) {
                LiquidGlassSampledBackdrop(
                    shape = CircleShape,
                    cornerRadius = GlassNavHeight / 2,
                    config = config,
                    darkTheme = darkTheme,
                    refractionDepth = 0.45f,
                    modifier = Modifier.matchParentSize(),
                )
                BoxWithConstraints(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .padding(GlassNavPadding),
                ) {
                    val slotWidth = maxWidth / pillItems.size.coerceAtLeast(1)
                    if (selectedIndex >= 0) {
                        val indicatorOffset by animateDpAsState(
                            targetValue = slotWidth * selectedIndex,
                            animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
                            label = "liquidGlassNavOffset",
                        )
                        val lensFill =
                            if (darkTheme) {
                                Color.White.copy(alpha = 0.16f + (1f - config.clarityFraction) * 0.08f)
                            } else {
                                Color.Black.copy(alpha = 0.08f + (1f - config.clarityFraction) * 0.05f)
                            }
                        // Moving lens pill inside the outer glass capsule (MornyeSelectionPill feel).
                        Box(
                            modifier =
                                Modifier
                                    .offset(x = indicatorOffset)
                                    .width(slotWidth)
                                    .fillMaxHeight()
                                    .clip(CircleShape)
                                    .background(lensFill)
                                    .then(
                                        if (config.outlines) {
                                            Modifier.border(
                                                width = 0.7.dp,
                                                brush =
                                                    Brush.verticalGradient(
                                                        colors =
                                                            if (darkTheme) {
                                                                listOf(
                                                                    Color.White.copy(alpha = 0.28f),
                                                                    Color.White.copy(alpha = 0.04f),
                                                                )
                                                            } else {
                                                                listOf(
                                                                    Color.White.copy(alpha = 0.70f),
                                                                    Color.Black.copy(alpha = 0.06f),
                                                                )
                                                            },
                                                    ),
                                                shape = CircleShape,
                                            )
                                        } else {
                                            Modifier
                                        },
                                    ),
                        )
                    }
                    Row(modifier = Modifier.fillMaxSize()) {
                        pillItems.forEach { item ->
                            val selected = item.key == selectedKey
                            val interactionSource = remember { MutableInteractionSource() }
                            val pressed by interactionSource.collectIsPressedAsState()
                            val pressScale by animateFloatAsState(
                                targetValue = if (pressed) 1.08f else 1f,
                                animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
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
                                            selected = selected,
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
                targetValue = if (pressed) 1.08f else 1f,
                animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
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
            Box(
                modifier =
                    itemModifier(separateItem.key)
                        .size(GlassNavHeight)
                        .graphicsLayer {
                            scaleX = pressScale
                            scaleY = pressScale
                        }.shadow(elevation = 10.dp, shape = CircleShape, clip = false)
                        .clip(CircleShape)
                        .liquidGlassRim(shape = CircleShape, config = config, darkTheme = darkTheme)
                        .focusOutline(CircleShape)
                        .selectable(
                            selected = selected,
                            onClick = { onSelect(separateItem.key) },
                            role = Role.Tab,
                            interactionSource = interactionSource,
                            indication = null,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                LiquidGlassSampledBackdrop(
                    shape = CircleShape,
                    cornerRadius = GlassNavHeight / 2,
                    config = config,
                    darkTheme = darkTheme,
                    tintOverride = orbTint,
                    refractionDepth = 0.50f,
                    modifier = Modifier.matchParentSize(),
                )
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
