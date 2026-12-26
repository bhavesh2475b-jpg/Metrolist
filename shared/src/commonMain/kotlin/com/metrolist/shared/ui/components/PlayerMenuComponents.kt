package com.metrolist.shared.ui.components

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.metrolist.shared.ui.navigation.navigationPopupSource
import com.metrolist.shared.ui.theme.LocalLiquidGlassConfig
import com.metrolist.shared.ui.theme.liquidGlassRim
import com.metrolist.shared.ui.tv.tvFocusHighlight

data class PlayerMenuAction(
    val icon: ImageVector,
    val title: String,
    val description: String? = null,
    val enabled: Boolean = true,
    val selected: Boolean? = null,
    val prominent: Boolean = false,
    val onLongClick: (() -> Unit)? = null,
    val isLoading: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
fun PlayerMenuActionGroup(
    actions: List<PlayerMenuAction>,
    modifier: Modifier = Modifier,
) {
    if (actions.isEmpty()) return
    val liquidGlassConfig = LocalLiquidGlassConfig.current
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val containerColor =
        if (liquidGlassConfig.enabled) {
            if (darkTheme) Color.White.copy(alpha = 0.09f) else Color.White.copy(alpha = 0.54f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        actions.forEachIndexed { index, action ->
            val shape =
                when {
                    actions.size == 1 -> RoundedCornerShape(28.dp)
                    index == 0 -> RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp, bottomStart = 6.dp, bottomEnd = 6.dp)
                    index == actions.lastIndex -> RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 28.dp, bottomEnd = 28.dp)
                    else -> RoundedCornerShape(6.dp)
                }
            Card(
                onClick = action.onClick,
                enabled = action.enabled,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .animateContentSize()
                        .alpha(if (action.enabled) 1f else 0.6f)
                        .then(
                            if (liquidGlassConfig.enabled) {
                                Modifier.liquidGlassRim(
                                    shape = shape,
                                    config = liquidGlassConfig,
                                    darkTheme = darkTheme,
                                    intensity = 0.62f,
                                )
                            } else {
                                Modifier
                            },
                        ).tvFocusHighlight(shape)
                        .navigationPopupSource(shape),
                shape = shape,
                colors =
                    CardDefaults.cardColors(
                        containerColor = containerColor,
                    ),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlayerMenuActionIcon(action, Modifier.size(24.dp))
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = action.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        action.description?.let { description ->
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = description,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PlayerMenuPrimaryActions(
    actions: List<PlayerMenuAction>,
    modifier: Modifier = Modifier,
) {
    if (actions.isEmpty()) return

    val appColorScheme = LocalPlayerAppColorScheme.current ?: MaterialTheme.colorScheme
    val liquidGlassConfig = LocalLiquidGlassConfig.current
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val tileColor =
        if (liquidGlassConfig.enabled) {
            if (darkTheme) Color.White.copy(alpha = 0.14f) else appColorScheme.primary.copy(alpha = 0.14f)
        } else {
            appColorScheme.secondaryContainer
        }
    val tileContentColor =
        if (liquidGlassConfig.enabled) {
            if (darkTheme) Color.White else Color(0xFF141416)
        } else {
            appColorScheme.onSecondaryContainer
        }

    // Intrinsic height keeps every tile as tall as the one whose label wraps.
    Row(
        modifier = modifier.fillMaxWidth().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        actions.forEachIndexed { index, action ->
            val shape = connectedRowShape(index, actions.size)
            Surface(
                shape = shape,
                color = tileColor,
                contentColor = tileContentColor,
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .heightIn(min = 80.dp)
                        .then(
                            if (liquidGlassConfig.enabled) {
                                Modifier.liquidGlassRim(
                                    shape = shape,
                                    config = liquidGlassConfig,
                                    darkTheme = darkTheme,
                                    intensity = 0.78f,
                                )
                            } else {
                                Modifier
                            },
                        ).playerMenuActionClickable(action, shape),
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    PlayerMenuActionIcon(action, Modifier.size(26.dp))
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = action.title,
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Two short actions side by side as one connected pill, like a split button.
 * Falls back to full-width rows when a label would need more than two lines at half width.
 */
@Composable
fun PlayerMenuActionPair(
    actions: List<PlayerMenuAction>,
    modifier: Modifier = Modifier,
) {
    if (actions.isEmpty()) return

    val labelStyle = MaterialTheme.typography.titleSmall
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val gap = 2.dp
        val labelWidth = (maxWidth - gap * (actions.size - 1)) / actions.size - PAIR_LABEL_INSET
        val labelsFit =
            labelWidth > 0.dp &&
                actions.all { action ->
                    !textMeasurer
                        .measure(
                            text = action.title,
                            style = labelStyle,
                            maxLines = 2,
                            constraints = Constraints(maxWidth = with(density) { labelWidth.roundToPx() }),
                        ).hasVisualOverflow
                }
        if (labelsFit) {
            PlayerMenuActionPairRow(actions, labelStyle, gap)
        } else {
            PlayerMenuActionGroup(actions)
        }
    }
}

// Horizontal padding on both sides, the icon and the gap after it.
private val PAIR_LABEL_INSET = 18.dp * 2 + 22.dp + 12.dp

@Composable
private fun PlayerMenuActionPairRow(
    actions: List<PlayerMenuAction>,
    labelStyle: TextStyle,
    gap: Dp,
) {
    val liquidGlassConfig = LocalLiquidGlassConfig.current
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val containerColor =
        if (liquidGlassConfig.enabled) {
            if (darkTheme) Color.White.copy(alpha = 0.09f) else Color.White.copy(alpha = 0.54f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        }
    Row(
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        actions.forEachIndexed { index, action ->
            val shape = connectedRowShape(index, actions.size)
            Surface(
                shape = shape,
                color = containerColor,
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .heightIn(min = 56.dp)
                        .alpha(if (action.enabled) 1f else 0.6f)
                        .then(
                            if (liquidGlassConfig.enabled) {
                                Modifier.liquidGlassRim(
                                    shape = shape,
                                    config = liquidGlassConfig,
                                    darkTheme = darkTheme,
                                    intensity = 0.62f,
                                )
                            } else {
                                Modifier
                            },
                        ).playerMenuActionClickable(action, shape),
            ) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlayerMenuActionIcon(action, Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = action.title,
                        style = labelStyle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun connectedRowShape(
    index: Int,
    count: Int,
): RoundedCornerShape =
    when {
        count == 1 -> RoundedCornerShape(28.dp)
        index == 0 -> RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp, topEnd = 6.dp, bottomEnd = 6.dp)
        index == count - 1 -> RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 28.dp, bottomEnd = 28.dp)
        else -> RoundedCornerShape(6.dp)
    }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.playerMenuActionClickable(
    action: PlayerMenuAction,
    shape: Shape,
): Modifier =
    semantics { role = Role.Button }
        .tvFocusHighlight(shape, outlined = true)
        .navigationPopupSource(shape)
        .clip(shape)
        .then(
            if (action.onLongClick != null) {
                Modifier.combinedClickable(enabled = action.enabled, onClick = action.onClick, onLongClick = action.onLongClick)
            } else {
                Modifier.clickable(enabled = action.enabled, onClick = action.onClick)
            },
        )

@Composable
fun PlayerMenuActionIcon(
    action: PlayerMenuAction,
    modifier: Modifier = Modifier,
) {
    if (action.isLoading) {
        ContainedLoadingIndicator(modifier)
    } else {
        Icon(action.icon, contentDescription = null, modifier = modifier)
    }
}
