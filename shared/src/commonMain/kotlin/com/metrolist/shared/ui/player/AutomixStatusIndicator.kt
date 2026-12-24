package com.metrolist.shared.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.automix_status_bypassed
import com.metrolist.shared.generated.resources.automix_status_fallback
import com.metrolist.shared.generated.resources.automix_status_mixing
import com.metrolist.shared.generated.resources.automix_status_on
import com.metrolist.shared.generated.resources.automix_status_preparing
import com.metrolist.shared.generated.resources.automix_status_ready
import com.metrolist.shared.generated.resources.automix_status_with_track
import com.metrolist.shared.playback.automix.AutomixStatus
import com.metrolist.shared.playback.automix.AutomixUiState
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.stringResource

/**
 * Compact Material 3 Expressive status pill shown on the Now Playing screen
 * only while Automix is enabled. Displays current preparation/mixing status,
 * incoming track title when available, and live transition progress.
 */
@Composable
fun AutomixStatusIndicator(
    state: AutomixUiState,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = state.enabled && state.status != AutomixStatus.DISABLED,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        val statusLabel =
            stringResource(
                when (state.status) {
                    AutomixStatus.DISABLED, AutomixStatus.IDLE -> Res.string.automix_status_on
                    AutomixStatus.PREPARING -> Res.string.automix_status_preparing
                    AutomixStatus.READY -> Res.string.automix_status_ready
                    AutomixStatus.MIXING -> Res.string.automix_status_mixing
                    AutomixStatus.FALLBACK -> Res.string.automix_status_fallback
                    AutomixStatus.BYPASSED -> Res.string.automix_status_bypassed
                },
            )
        val displayText =
            if (!state.incomingTitle.isNullOrBlank()) {
                stringResource(Res.string.automix_status_with_track, statusLabel, state.incomingTitle)
            } else {
                statusLabel
            }
        val isMixing = state.status == AutomixStatus.MIXING
        val containerColor =
            if (isMixing) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f)
            }
        val contentColor =
            if (isMixing) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }

        Surface(
            shape = RoundedCornerShape(50),
            color = containerColor,
            contentColor = contentColor,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = MetrolistIcons.Outlined.Equalizer,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = displayText,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isMixing) {
                    LinearProgressIndicator(
                        progress = { state.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                    )
                }
            }
        }
    }
}
