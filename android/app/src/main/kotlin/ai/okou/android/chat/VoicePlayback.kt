package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.artifacts.MediaStream
import ai.okou.android.artifacts.rememberArtifactMediaPlayer
import ai.okou.android.rememberDestinationResumed
import android.os.Handler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.Player
import java.io.File
import kotlin.math.abs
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

/** A sent voice message. */
@Composable
internal fun VoiceMessagePlayer(ids: List<String>) {
    val playback = LocalVoicePlayback.current
    val seconds =
        remember(playback, ids) {
            if (playback == null) null else ids.singleOrNull()?.let(playback.sentVoiceSeconds)
        }
    VoicePlayer(ids, null, seconds, VoiceClipStyle.Full)
}

/**
 * A [VoiceClip] that plays. Only the selected row resolves a signed URL or mounts a player.
 *
 * With [onRetry] the recording has not reached the server, and the pill retries that instead.
 */
@Composable
internal fun VoicePlayer(
    ids: List<String>,
    local: File?,
    duration: Int?,
    style: VoiceClipStyle,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onRetry: (() -> Unit)? = null,
) {
    val playback = LocalVoicePlayback.current
    val interactive = LocalDestinationInteractive.current
    val owner = remember(playback, local ?: ids) { Any() }
    var index by remember(owner) { mutableIntStateOf(0) }
    var failed by remember(owner) { mutableStateOf(false) }
    var seconds by remember(owner) { mutableStateOf(duration) }
    val active = playback != null && playback.active === owner && interactive && enabled
    fun stop() {
        if (playback != null && playback.active === owner) playback.active = null
    }
    DisposableEffect(owner, interactive, enabled) { onDispose { stop() } }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { stop() }
    val position = remember(owner, index) { mutableLongStateOf(0L) }
    var playing by remember(owner) { mutableStateOf(false) }
    if (!active && playing) playing = false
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
            val player = controller.player
            if (player != null) {
                fun syncPosition() {
                    val now = player.currentPosition
                    if (now >= 0L && abs(now - position.longValue) >= VoicePositionStepMillis) {
                        position.longValue = now
                    }
                }
                DisposableEffect(player) {
                    fun updatePlayback() {
                        if (playback.active !== owner || index != clipIndex) return
                        playing = player.isPlaying
                        if (player.duration > 0) seconds = ((player.duration + 999) / 1000).toInt()
                        if (player.playbackState == Player.STATE_ENDED) {
                            if (clipIndex + 1 < ids.size) {
                                seconds = null
                                index = clipIndex + 1
                            } else {
                                index = 0
                                stop()
                            }
                        } else {
                            if (player.playbackState == Player.STATE_READY) syncPosition()
                            if (!player.playWhenReady && player.playbackState == Player.STATE_READY)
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
                if (playing && rememberDestinationResumed()) {
                    DisposableEffect(player) {
                        val handler = Handler(player.applicationLooper)
                        var disposed = false
                        val poll =
                            object : Runnable {
                                override fun run() {
                                    if (disposed || playback.active !== owner || index != clipIndex)
                                        return
                                    syncPosition()
                                    if (player.isPlaying) {
                                        handler.postDelayed(this, VoicePositionStepMillis)
                                    }
                                }
                            }
                        poll.run()
                        onDispose {
                            disposed = true
                            handler.removeCallbacks(poll)
                        }
                    }
                }
            }
        }
    }
    val elapsed by
        remember(position) {
            derivedStateOf { if (position.longValue > 0L) position.longValue / 1000L else null }
        }
    val state =
        when {
            onRetry != null || failed -> VoiceClipState.Failed
            active && !playing -> VoiceClipState.Loading
            active -> VoiceClipState.Playing
            elapsed != null -> VoiceClipState.Paused
            else -> VoiceClipState.Ready
        }
    val length = seconds
    val description =
        listOfNotNull(
                if (failed) stringResource(R.string.voice_play_failed) else null,
                if (ids.size > 1) stringResource(R.string.voice_clip, index + 1, ids.size)
                else null,
            )
            .joinToString(", ")
    VoiceClip(
        style = style,
        state = state,
        seconds =
            if (state == VoiceClipState.Playing || state == VoiceClipState.Paused)
                (elapsed ?: 0L).toInt()
            else length,
        onClick = {
            if (!interactive) return@VoiceClip
            if (onRetry != null) onRetry()
            else if (active) stop()
            else if (playback != null && !playback.recording) {
                failed = false
                playback.active = owner
            }
        },
        modifier = modifier,
        enabled =
            enabled &&
                (onRetry != null ||
                    playback != null && !playback.recording && (ids.isNotEmpty() || local != null)),
        description = description.ifEmpty { null },
        progress = {
            if (length == null || length <= 0) 0f else position.longValue / (length * 1000f)
        },
    )
}

/** The pill repaints at most this often: about one bar of a five second clip. */
private const val VoicePositionStepMillis = 50L
