package com.metrolist.shared.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarData
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.metrolist.shared.ui.theme.LocalLiquidGlassBackdropHost
import com.metrolist.shared.ui.theme.LocalLiquidGlassConfig
import com.metrolist.shared.ui.theme.kyantLiquidGlass
import com.metrolist.shared.ui.theme.liquidGlassRim
import com.metrolist.shared.ui.theme.overlayGlassColor

@Composable
fun DynamicNotificationPill(
    snackbarData: SnackbarData,
    modifier: Modifier = Modifier,
) {
    val liquidGlassConfig = LocalLiquidGlassConfig.current
    if (!liquidGlassConfig.enabled) {
        Snackbar(
            snackbarData = snackbarData,
            modifier =
                modifier
                    .padding(horizontal = 16.dp)
                    .widthIn(min = 120.dp, max = 400.dp)
                    .wrapContentWidth(),
            actionOnNewLine = true,
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            actionColor = MaterialTheme.colorScheme.inversePrimary,
        )
        return
    }
    val darkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val backdropHost = LocalLiquidGlassBackdropHost.current
    val pillShape = RoundedCornerShape(26.dp)
    val glassModifier =
        if (backdropHost != null) {
            Modifier.kyantLiquidGlass(
                backdrop = backdropHost.backdrop,
                shape = pillShape,
                config = liquidGlassConfig,
                darkTheme = darkTheme,
                refractionHeight = 10.dp,
                refractionAmount = 18.dp,
                shadowElevation = 8.dp,
            )
        } else {
            Modifier.liquidGlassRim(
                shape = pillShape,
                config = liquidGlassConfig,
                darkTheme = darkTheme,
            )
        }
    Box(
        modifier =
            modifier
                .padding(horizontal = 16.dp)
                .widthIn(min = 120.dp, max = 400.dp)
                .wrapContentWidth()
                .then(glassModifier),
    ) {
        Snackbar(
            snackbarData = snackbarData,
            actionOnNewLine = true,
            shape = pillShape,
            containerColor = if (backdropHost != null) Color.Transparent else liquidGlassConfig.overlayGlassColor(darkTheme),
            contentColor = if (darkTheme) Color.White else Color(0xFF141418),
            actionColor = MaterialTheme.colorScheme.primary,
        )
    }
}
