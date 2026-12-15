package ai.okou.android.artifacts

import ai.okou.android.rememberPreparationSkeleton
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

@Composable
internal fun AudioArtifactPreview(
    source: ViewerMediaSource,
    active: Boolean,
    playerOpened: MutableState<Boolean>,
    playbackPosition: MutableLongState,
    failed: Boolean,
    onPlaybackFailure: () -> Unit,
    paging: Boolean = false,
    hybridReadability: LocalFileReadability? = null,
) {
    val content = (source.preview?.content as? ArtifactContent.Media)?.takeIf { !it.video }
    val hybridLocal = (source as? ViewerMediaSource.Hybrid)?.localFile
    val resolvedHybridReadability = hybridReadability ?: rememberLocalFileReadability(hybridLocal)
    val checkingLocal =
        source is ViewerMediaSource.Hybrid &&
            resolvedHybridReadability == LocalFileReadability.Checking
    val readableLocal =
        when (source) {
            is ViewerMediaSource.Local -> (source.file as? LocalFileState.Ready)?.file
            is ViewerMediaSource.Hybrid ->
                source.localFile.takeIf {
                    resolvedHybridReadability == LocalFileReadability.Readable
                }
            is ViewerMediaSource.Remote -> null
        }
    val controller =
        rememberArtifactMediaPlayer(
            content = content.takeUnless { checkingLocal },
            video = false,
            active = active,
            paging = paging,
            autoPlay = false,
            localFile = readableLocal,
            playerOpened = playerOpened,
            playbackPosition = playbackPosition,
            failed = failed,
            onRenewMediaAccess = source.onRenewMediaAccess,
            onPlaybackFailure = onPlaybackFailure,
        )
    val showLoading = rememberPreparationSkeleton(controller.preparing)
    Box(
        Modifier.fillMaxWidth().heightIn(min = AudioPreviewHeight).testTag("artifact_audio_player"),
        contentAlignment = Alignment.Center,
    ) {
        if (showLoading) {
            PreviewLoading(Modifier.fillMaxWidth().height(AudioPreviewHeight))
        } else {
            MediaPlaybackControlBar(
                controller = controller,
                active = active && !paging && !failed,
            )
        }
    }
}
