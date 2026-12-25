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
import com.metrolist.shared.generated.resources.automix_status_analysis_unavailable
import com.metrolist.shared.generated.resources.automix_status_analyzing_incoming
import com.metrolist.shared.generated.resources.automix_status_analyzing_outgoing
import com.metrolist.shared.generated.resources.automix_status_bypassed
import com.metrolist.shared.generated.resources.automix_status_dj_active
import com.metrolist.shared.generated.resources.automix_status_fallback_active
import com.metrolist.shared.generated.resources.automix_status_on
import com.metrolist.shared.generated.resources.automix_status_preparing_transition
import com.metrolist.shared.generated.resources.automix_status_transition_failed
import com.metrolist.shared.generated.resources.automix_status_with_track
import com.metrolist.shared.playback.automix.AutomixStatus
import com.metrolist.shared.playback.automix.AutomixUiState
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.stringResource

/**
 * Compact Material 3 Expressive status pill shown on the Now Playing screen
 * only while Automix is enabled. Clearly distinguishes real DJ transitions
 * from fallback crossfades, analysis states, and failures.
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
                    AutomixStatus.ANALYZING_OUTGOING -> Res.string.automix_status_analyzing_outgoing
                    AutomixStatus.ANALYZING_INCOMING -> Res.string.automix_status_analyzing_incoming
                    AutomixStatus.PREPARING_TRANSITION -> Res.string.automix_status_preparing_transition
                    AutomixStatus.DJ_TRANSITION_ACTIVE -> Res.string.automix_status_dj_active
                    AutomixStatus.FALLBACK_CROSSFADE_ACTIVE -> Res.string.automix_status_fallback_active
                    AutomixStatus.ANALYSIS_UNAVAILABLE -> Res.string.automix_status_analysis_unavailable
                    AutomixStatus.TRANSITION_FAILED -> Res.string.automix_status_transition_failed
                    AutomixStatus.BYPASSED -> Res.string.automix_status_bypassed
                },
            )
        val displayText =
            if (!state.incomingTitle.isNullOrBlank()) {
                stringResource(Res.string.automix_status_with_track, statusLabel, state.incomingTitle)
            } else {
                statusLabel
            }
        val isActiveTransition =
            state.status == AutomixStatus.DJ_TRANSITION_ACTIVE ||
                state.status == AutomixStatus.FALLBACK_CROSSFADE_ACTIVE
        val containerColor =
            when (state.status) {
                AutomixStatus.DJ_TRANSITION_ACTIVE -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.9f)
                AutomixStatus.FALLBACK_CROSSFADE_ACTIVE -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.88f)
                AutomixStatus.TRANSITION_FAILED -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.88f)
                else -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f)
            }
        val contentColor =
            when (state.status) {
                AutomixStatus.DJ_TRANSITION_ACTIVE -> MaterialTheme.colorScheme.onPrimaryContainer
                AutomixStatus.FALLBACK_CROSSFADE_ACTIVE -> MaterialTheme.colorScheme.onSecondaryContainer
                AutomixStatus.TRANSITION_FAILED -> MaterialTheme.colorScheme.onErrorContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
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
                if (isActiveTransition) {
                    LinearProgressIndicator(
                        progress = { state.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                    )
                }
            }
        }
    }
}
