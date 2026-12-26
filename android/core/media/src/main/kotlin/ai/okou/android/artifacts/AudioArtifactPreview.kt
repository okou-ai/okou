package ai.okou.android.artifacts

import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.state.rememberSavedFloat
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@Composable
fun AudioArtifactPreview(
    source: MediaAudioSource,
    active: Boolean,
    playerOpened: MutableState<Boolean>,
    playbackPosition: MutableLongState,
    onPlaybackFailure: () -> Unit,
    paging: Boolean = false,
    playbackSpeed: MutableFloatState = rememberSavedFloat(1f),
    muted: MutableState<Boolean> = rememberSavedBoolean(),
) {
    val content = source.stream?.takeIf { !it.video }
    val controller =
        rememberArtifactMediaPlayer(
            content = content,
            video = false,
            active = active,
            paging = paging,
            autoPlay = false,
            localFile = source.localFile,
            playerOpened = playerOpened,
            playbackPosition = playbackPosition,
            failed = false,
            onRenewMediaAccess = source.onRenewMediaAccess,
            onPlaybackFailure = onPlaybackFailure,
            playbackSpeed = playbackSpeed,
            muted = muted,
        )
    val showLoading = rememberPreparationSkeleton(controller.preparing)
    BoxWithConstraints(
        Modifier.fillMaxWidth().heightIn(min = AudioPreviewHeight).testTag("artifact_audio_player"),
        contentAlignment = Alignment.Center,
    ) {
        MediaPlaybackControlBar(
            controller = controller,
            active = active && !paging,
            layout = rememberPlaybackControlsLayout(constraints.maxWidth),
            showBuffering = showLoading,
        )
    }
}
