package ai.okou.android.artifacts

import ai.okou.android.R
import ai.okou.android.rememberContentReadSkeleton
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.IOException
import kotlinx.coroutines.delay

@Composable
internal fun AudioArtifactPreview(
    content: ArtifactContent.Media,
    active: Boolean,
    playerOpened: MutableState<Boolean>,
    playbackPosition: MutableIntState,
) {
    var opened by playerOpened
    var position by playbackPosition
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var startRequested by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var duration by remember { mutableStateOf<Int?>(null) }
    var seekPosition by remember { mutableStateOf<Float?>(null) }
    val isActive by rememberUpdatedState(active)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun pause() {
        if (playing) {
            player?.let {
                position = it.currentPosition
                it.pause()
            }
        }
        playing = false
        startRequested = false
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { pause() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (failed) {
            opened = false
            failed = false
        }
    }
    LaunchedEffect(active) { if (!active) pause() }
    LaunchedEffect(playing, active) {
        if (playing && active) {
            val ready = player ?: return@LaunchedEffect
            while (true) {
                position = ready.currentPosition
                delay(250)
            }
        }
    }
    if (opened && active && !failed) {
        DisposableEffect(content.url, lifecycle) {
            val audio = MediaPlayer()
            player = audio
            audio.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            audio.setOnPreparedListener {
                val length = it.duration.coerceAtLeast(0)
                duration = length
                if (position > 0 && length > 0) it.seekTo(position.coerceAtMost(length))
                if (
                    startRequested &&
                        isActive &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                ) {
                    it.start()
                    playing = true
                }
                startRequested = false
            }
            audio.setOnCompletionListener {
                position = duration ?: position
                playing = false
            }
            audio.setOnErrorListener { _, _, _ ->
                failed = true
                playing = false
                true
            }
            try {
                audio.setDataSource(content.url.toString())
                audio.prepareAsync()
            } catch (_: IOException) {
                failed = true
            } catch (_: IllegalArgumentException) {
                failed = true
            } catch (_: SecurityException) {
                failed = true
            }
            onDispose {
                if (duration != null && !failed) position = audio.currentPosition
                audio.release()
                player = null
                duration = null
                playing = false
                startRequested = false
            }
        }
    }

    val preparing = opened && active && duration == null && !failed
    val length = duration ?: 0
    val showLoading = rememberContentReadSkeleton(awaitingRead = preparing)
    if (failed) {
        PreviewStatus(R.string.artifact_preview_unavailable, ratio = false)
        return
    }
    Box(
        Modifier.fillMaxWidth().heightIn(min = AudioPreviewHeight).testTag("artifact_audio_player"),
        contentAlignment = Alignment.Center,
    ) {
        if (showLoading) {
            PreviewLoading(Modifier.fillMaxWidth().height(AudioPreviewHeight))
        } else {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    enabled = active && !preparing,
                    onClick = {
                        val ready = player
                        when {
                            ready == null -> {
                                startRequested = true
                                opened = true
                            }
                            playing -> pause()
                            else -> {
                                if (length > 0 && position >= length) ready.seekTo(0)
                                ready.start()
                                playing = true
                            }
                        }
                    },
                ) {
                    Icon(
                        painterResource(
                            if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow,
                        ),
                        stringResource(
                            if (playing) R.string.artifact_pause else R.string.artifact_play,
                        ),
                    )
                }
                val playback = stringResource(R.string.artifact_play_media)
                val slider =
                    remember(length) {
                        SliderState(trackRange = 0f..length.coerceAtLeast(1).toFloat())
                    }
                SideEffect {
                    slider.value =
                        (seekPosition ?: position.toFloat()).coerceIn(0f, length.toFloat())
                }
                Slider(
                    state = slider,
                    onValueChange = { seekPosition = it },
                    onValueChangeFinished = {
                        seekPosition?.toInt()?.let {
                            player?.seekTo(it)
                            position = it
                        }
                        seekPosition = null
                    },
                    modifier = Modifier.weight(1f).semantics { contentDescription = playback },
                    enabled = active && length > 0,
                )
                if (length > 0) {
                    Text(
                        DateUtils.formatElapsedTime(
                            (seekPosition?.toLong() ?: position.toLong()) / 1000,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
