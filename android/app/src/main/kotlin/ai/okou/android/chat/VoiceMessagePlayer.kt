package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.R
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.retainLivePageContent
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.state.rememberProgressStateWithTickInterval

@OptIn(UnstableApi::class)
@Composable
internal fun VoiceMessagePlayer(ids: List<String>, standalone: Boolean = false) {
    val playback = LocalVoicePlayback.current
    val interactive = LocalDestinationInteractive.current
    val state = rememberVoicePlayer(ids)
    val controller = state.controller
    val player = controller?.player
    val preparing = controller != null && (player == null || controller.preparing)
    val position = state.position
    val showBuffering = rememberPreparationSkeleton(preparing, position)
    val buffering = key(position) { retainLivePageContent(interactive, showBuffering) }
    val progress = player?.let { rememberProgressStateWithTickInterval(it, tickIntervalMs = 100) }
    val elapsed by
        remember(progress, position) {
            derivedStateOf { ((progress?.currentPositionMs ?: position.longValue) / 1000).toInt() }
        }
    val localSeconds =
        remember(playback, ids) {
            if (playback == null) null else ids.singleOrNull()?.let(playback.sentVoiceSeconds)
        }
    val time =
        if (elapsed > 0 || (state.showPause && !preparing) || position.longValue > 0) elapsed
        else state.durationSeconds ?: localSeconds
    val seconds = key(position) { retainLivePageContent(interactive, time) }
    val label =
        when {
            state.failed -> stringResource(R.string.voice_play_failed)
            ids.size > 1 -> stringResource(R.string.voice_clip_position, state.index + 1, ids.size)
            seconds != null -> "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
            else -> stringResource(R.string.voice_short)
        }
    val description =
        when {
            buffering -> stringResource(R.string.voice_loading)
            state.failed -> label
            ids.size > 1 -> stringResource(R.string.voice_clip, state.index + 1, ids.size)
            seconds != null -> stringResource(R.string.voice_seconds, seconds)
            else -> stringResource(R.string.voice_message)
        }
    val width = with(LocalDensity.current) { maxOf(184.dp, 104.dp + 16.sp.toDp() * 5) }
    DisableSelection {
        Row(
            Modifier.width(width)
                .clip(MaterialTheme.shapes.large)
                .clickable(
                    enabled = state.enabled && interactive,
                    role = Role.Button,
                    onClick = state.toggle,
                )
                .semantics { stateDescription = description }
                .heightIn(min = 48.dp)
                .padding(
                    start = if (standalone) 4.dp else 0.dp,
                    end = if (standalone) 16.dp else 0.dp,
                    top = 4.dp,
                    bottom = 4.dp,
                )
                .alpha(if (state.enabled) 1f else .38f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                if (buffering) {
                    OkouCircularProgressIndicator(
                        Modifier.size(40.dp).clearAndSetSemantics {},
                        strokeWidth = 2.dp,
                    )
                }
                VoicePlayIcon(state.showPause)
            }
            if (!state.failed) {
                VoiceProgress(Modifier.weight(1f).height(24.dp)) {
                    val duration = state.durationMs
                    if (duration > 0)
                        (progress?.currentPositionMs ?: position.longValue).toFloat() / duration
                    else 0f
                }
            }
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
            )
        }
    }
}

// Same decorative pattern as Web and iOS. Only the played fraction comes from the media.
private val VoiceBars =
    intArrayOf(5, 9, 16, 12, 6, 18, 24, 14, 7, 13, 20, 10, 5, 11, 18, 23, 14, 6, 12, 17, 8, 4)

@Composable
private fun VoiceProgress(modifier: Modifier, fraction: () -> Float) {
    val colors = MaterialTheme.colorScheme
    Canvas(modifier) {
        val count = minOf(VoiceBars.size, (size.width / 3.dp.toPx()).toInt())
        if (count < 1) return@Canvas
        val stride = size.width / count
        val stroke = minOf(2.5.dp.toPx(), stride * .65f)
        val played = (fraction() * count).toInt()
        for (i in 0 until count) {
            if (played > 0 && i == played) continue
            val x =
                stride * (if (layoutDirection == LayoutDirection.Ltr) i + .5f else count - i - .5f)
            val half = (size.height - stroke) * VoiceBars[i * VoiceBars.size / count] / 48f
            drawLine(
                if (i < played) colors.primary else colors.outline,
                Offset(x, center.y - half),
                Offset(x, center.y + half),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}
