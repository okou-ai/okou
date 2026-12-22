package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouIconButton
import ai.okou.android.R
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.artifacts.ArtifactMediaController
import ai.okou.android.artifacts.MediaStream
import ai.okou.android.artifacts.rememberArtifactMediaPlayer
import ai.okou.android.contentFade
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.retainLivePageContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.Player
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

internal class VoicePlayback(
    val service: VoiceService,
    val workspace: String,
    private val authorized: () -> Boolean = { true },
    private val onSessionFailure: (Exception) -> Unit = {},
    val sentVoiceSeconds: (String) -> Int? = { null },
) {
    private val resolvedService =
        (service as? CanonicalVoiceService)?.withReadGate(authorized) ?: service

    // A capture owns the same exclusive slot as a player until the microphone is released.
    var active by mutableStateOf<Any?>(null)

    val recording: Boolean
        get() = active is VoiceCapture

    internal fun isAuthorized(): Boolean = authorized()

    internal suspend fun resolve(fileId: String): HttpUrl {
        if (!authorized()) throw CancellationException("Voice playback retired")
        val url =
            try {
                resolvedService.resolve(fileId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!authorized()) throw CancellationException("Voice playback retired")
                if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
                throw error
            }
        if (!authorized()) throw CancellationException("Voice playback retired")
        return url
    }
}

internal val LocalVoicePlayback = staticCompositionLocalOf<VoicePlayback?> { null }

internal class VoicePlayerState(
    val enabled: Boolean,
    val showPause: Boolean,
    val failed: Boolean,
    val index: Int,
    val durationMs: Long,
    val position: LongState,
    val controller: ArtifactMediaController?,
    val toggle: () -> Unit,
) {
    val durationSeconds: Int?
        get() = if (durationMs > 0L) ((durationMs + 999) / 1000).toInt() else null
}

/** Only the selected row resolves a signed URL or mounts a player. */
@Composable
internal fun rememberVoicePlayer(
    ids: List<String>,
    local: File? = null,
    enabled: Boolean = true,
): VoicePlayerState {
    val playback = LocalVoicePlayback.current
    val interactive = LocalDestinationInteractive.current
    val owner = remember(playback, local ?: ids) { Any() }
    var index by remember(owner) { mutableIntStateOf(0) }
    var failed by remember(owner) { mutableStateOf(false) }
    var durationMs by remember(owner, index) { mutableLongStateOf(0L) }
    val active = playback != null && playback.active === owner && interactive && enabled
    fun stop() {
        if (playback != null && playback.active === owner) playback.active = null
    }
    DisposableEffect(owner, interactive, enabled) { onDispose { stop() } }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { stop() }
    val position = remember(owner, index) { mutableLongStateOf(0L) }
    var media: ArtifactMediaController? = null
    if (active) {
        val clipIndex = index
        key(owner, clipIndex) {
            val fileId = ids.getOrNull(clipIndex)
            var content by remember { mutableStateOf<MediaStream?>(null) }
            var readable by remember { mutableStateOf<File?>(null) }
            LaunchedWhenInteractive(owner, clipIndex) {
                try {
                    if (local != null && withContext(Dispatchers.IO) { local.isFile }) {
                        readable = local
                    } else {
                        val url = playback.resolve(checkNotNull(fileId))
                        content =
                            MediaStream(
                                url,
                                video = false,
                                cacheKey = "voice:${playback.workspace}:$fileId",
                            )
                    }
                } catch (cancelled: CancellationException) {
                    if (!playback.isAuthorized()) stop()
                    throw cancelled
                } catch (error: Exception) {
                    if (!error.isWorkspaceSessionFailure()) failed = true
                    stop()
                }
            }
            val controller =
                rememberArtifactMediaPlayer(
                    content = content,
                    video = false,
                    active = true,
                    paging = false,
                    autoPlay = true,
                    localFile = readable,
                    playerOpened = remember { mutableStateOf(false) },
                    playbackPosition = position,
                    failed = failed,
                    onRenewMediaAccess =
                        fileId?.let { id ->
                            suspend {
                                try {
                                    playback.resolve(id)
                                } catch (cancelled: CancellationException) {
                                    if (!playback.isAuthorized()) stop()
                                    throw cancelled
                                } catch (error: Exception) {
                                    if (error.isWorkspaceSessionFailure()) {
                                        stop()
                                        throw CancellationException(
                                            "Voice playback session failed",
                                            error,
                                        )
                                    }
                                    throw error
                                }
                            }
                        },
                    onPlaybackFailure = {
                        failed = true
                        stop()
                    },
                )
            media = controller
            val player = controller.player
            if (player != null) {
                DisposableEffect(player) {
                    fun updatePlayback() {
                        if (playback.active !== owner || index != clipIndex) return
                        if (player.duration > 0) durationMs = player.duration
                        if (player.playbackState == Player.STATE_ENDED) {
                            if (clipIndex + 1 < ids.size) {
                                index = clipIndex + 1
                            } else {
                                index = 0
                                stop()
                            }
                        } else if (
                            !player.playWhenReady && player.playbackState == Player.STATE_READY
                        ) {
                            stop()
                        }
                    }
                    val listener =
                        object : Player.Listener {
                            override fun onEvents(player: Player, events: Player.Events) {
                                updatePlayback()
                            }
                        }
                    player.addListener(listener)
                    // Media3 can finish a short clip before this row observes the mounted player.
                    updatePlayback()
                    onDispose { player.removeListener(listener) }
                }
            }
        }
    }
    val available =
        enabled && playback != null && !playback.recording && (ids.isNotEmpty() || local != null)
    // The retiring row still draws after the live owner releases its player.
    return VoicePlayerState(
        enabled = key(owner) { retainLivePageContent(interactive, available) },
        showPause = key(owner) { retainLivePageContent(interactive, active) },
        failed = failed,
        index = index,
        durationMs = durationMs,
        position = position,
        controller = media,
        toggle = {
            if (active) stop()
            else if (interactive && available && !playback.recording) {
                failed = false
                playback.active = owner
            }
        },
    )
}

@Composable
internal fun VoicePlayIcon(active: Boolean) {
    Icon(
        painterResource(
            if (active) MediaR.drawable.okou_ic_pause else MediaR.drawable.okou_ic_play_arrow,
        ),
        stringResource(if (active) R.string.voice_pause else R.string.voice_play),
        modifier = Modifier.contentFade(active),
    )
}

@Composable
internal fun VoiceDraftPlayer(
    ids: List<String>,
    local: File?,
    duration: Int?,
    modifier: Modifier,
    enabled: Boolean,
    status: (@Composable (String) -> Unit)?,
) {
    val state = rememberVoicePlayer(ids, local, enabled)
    OkouIconButton(
        onClick = state.toggle,
        enabled = state.enabled,
        interactive = LocalDestinationInteractive.current,
        modifier = Modifier.size(48.dp),
    ) {
        VoicePlayIcon(state.showPause)
    }
    val label =
        if (state.failed) stringResource(R.string.voice_play_failed)
        else
            (state.durationSeconds ?: duration)?.let { stringResource(R.string.voice_seconds, it) }
                ?: stringResource(R.string.voice_message)
    Row(
        modifier.contentFade(status != null || state.failed, resetKey = local ?: ids),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (status != null) {
            status(label)
            return@Row
        }
        if (local != null && !state.failed) {
            var levels by remember(local) { mutableStateOf(emptyList<Float>()) }
            LaunchedWhenInteractive(local) { levels = voicePreview(local) }
            Box(Modifier.weight(1f).height(28.dp)) {
                if (levels.isNotEmpty()) VoiceWaveform(levels, Modifier.fillMaxSize())
            }
        }
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
