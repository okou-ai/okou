package ai.okou.android.artifacts

import ai.okou.android.R
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun ArtifactPlaybackControls(
    playing: Boolean,
    preparing: Boolean,
    position: Int,
    duration: Int,
    active: Boolean,
    onTogglePlayback: () -> Unit,
    onSeek: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var seekPosition by remember(duration) { mutableStateOf<Float?>(null) }
    val slider =
        remember(duration) {
            SliderState(trackRange = 0f..duration.coerceAtLeast(1).toFloat())
        }
    SideEffect {
        slider.value = (seekPosition ?: position.toFloat()).coerceIn(0f, duration.toFloat())
    }
    val playbackLabel = stringResource(R.string.artifact_play_media)
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(enabled = active && !preparing, onClick = onTogglePlayback) {
                Icon(
                    painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow),
                    stringResource(
                        if (playing) R.string.artifact_pause else R.string.artifact_play,
                    ),
                )
            }
            Text(
                DateUtils.formatElapsedTime((seekPosition?.toLong() ?: position.toLong()) / 1000),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (duration > 0) {
                Text(
                    DateUtils.formatElapsedTime(duration.toLong() / 1000),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Slider(
            state = slider,
            onValueChange = { seekPosition = it },
            onValueChangeFinished = {
                seekPosition?.toInt()?.let(onSeek)
                seekPosition = null
            },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = playbackLabel },
            enabled = active && !preparing && duration > 0,
        )
    }
}
