package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.artifacts.MediaStream
import ai.okou.android.artifacts.rememberArtifactMediaPlayer
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.rememberDestinationResumed
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.state.ProgressStateWithTickCount
import androidx.media3.ui.compose.state.ProgressStateWithTickInterval
import androidx.media3.ui.compose.state.rememberProgressStateWithTickCount
import androidx.media3.ui.compose.state.rememberProgressStateWithTickInterval
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class VoicePlayback(
    val service: VoiceService,
    val workspace: String,
    private val authorized: () -> Boolean = { true },
    private val onSessionFailure: (Exception) -> Unit = {},
    val sentVoiceSeconds: (String) -> Int? = { null },
) : ComposerVoicePlayback, ConversationVoicePlayback {
    private val resolvedService =
        (service as? CanonicalVoiceService)?.withReadGate(authorized) ?: service

    // A capture owns the same exclusive slot as a player until the microphone is released.
    var active by mutableStateOf<Any?>(null)
    private var captureOwner by mutableStateOf<Any?>(null)

    override val isRecording: Boolean
        get() = captureOwner != null && active === captureOwner

    val recording: Boolean
        get() = isRecording

    override fun beginCapture(owner: Any) {
        captureOwner = owner
        active = owner
    }

    override fun endCapture(owner: Any) {
        if (captureOwner === owner) captureOwner = null
        if (active === owner) active = null
    }

    override fun stopPlayback() {
        captureOwner = null
        active = null
    }

    @Composable
    override fun DraftClip(
        fileIds: List<String>,
        localFile: File?,
        durationSeconds: Int?,
        modifier: Modifier,
        enabled: Boolean,
        onRetry: (() -> Unit)?,
    ) {
        VoicePlayer(
            ids = fileIds,
            local = localFile,
            duration = durationSeconds,
            style = VoiceClipStyle.Compact,
            modifier = modifier,
            enabled = enabled,
            onRetry = onRetry,
        )
    }

    @Composable
    override fun MessagePlayer(clipIds: List<String>) {
        if (LocalVoicePlayback.current === this) {
            VoiceMessagePlayer(clipIds)
        } else {
            CompositionLocalProvider(LocalVoicePlayback provides this) {
                VoiceMessagePlayer(clipIds)
            }
        }
    }

    internal fun isAuthorized(): Boolean = authorized()

    internal suspend fun resolve(fileId: String): VoicePlaybackSource {
        if (!authorized()) throw CancellationException("Voice playback retired")
        val source =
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
        return source
    }
}

internal val LocalVoicePlayback = staticCompositionLocalOf<VoicePlayback?> { null }

internal val UnboundComposerVoicePlayback: ComposerVoicePlayback =
    object : ComposerVoicePlayback {
        override val isRecording: Boolean = false

        override fun beginCapture(owner: Any) = Unit

        override fun endCapture(owner: Any) = Unit

        override fun stopPlayback() = Unit

        @Composable
        override fun DraftClip(
            fileIds: List<String>,
            localFile: File?,
            durationSeconds: Int?,
            modifier: Modifier,
            enabled: Boolean,
            onRetry: (() -> Unit)?,
        ) {
            VoicePlayer(
                ids = fileIds,
                local = localFile,
                duration = durationSeconds,
                style = VoiceClipStyle.Compact,
                modifier = modifier,
                enabled = enabled,
                onRetry = onRetry,
            )
        }
    }

internal val UnboundConversationVoicePlayback: ConversationVoicePlayback =
    object : ConversationVoicePlayback {
        @Composable
        override fun MessagePlayer(clipIds: List<String>) {
            VoiceMessagePlayer(clipIds)
        }
    }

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
@OptIn(UnstableApi::class)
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
    var seconds by remember(owner, index) { mutableStateOf(duration) }
    val recorded = remember(owner) { mutableStateMapOf<Int, Double>() }
    val recordedSeconds = recorded[index]
    val active = playback != null && playback.active === owner && interactive && enabled
    fun stop() {
        if (playback != null && playback.active === owner) playback.active = null
    }
    DisposableEffect(owner, interactive, enabled) { onDispose { stop() } }
    val position = remember(owner, index) { mutableLongStateOf(0L) }
    var playing by remember(owner) { mutableStateOf(false) }
    if (!active && playing) playing = false
    var liveTime: ProgressStateWithTickInterval? = null
    var liveBars: ProgressStateWithTickCount? = null
    var savePosition: (() -> Unit)? = null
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
                        val source = playback.resolve(checkNotNull(fileId))
                        source.durationSeconds?.let { recorded[clipIndex] = it }
                        content =
                            MediaStream(
                                source.url,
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
                                    playback.resolve(id).url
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
                savePosition = controller.savePosition
                DisposableEffect(player) {
                    fun updatePlayback() {
                        if (playback.active !== owner || index != clipIndex) return
                        playing = player.isPlaying
                        if (recorded[clipIndex] == null && player.duration > 0) {
                            seconds = ((player.duration + 999) / 1000).toInt()
                        }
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
                            controller.savePosition()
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
                if (rememberDestinationResumed()) {
                    liveTime =
                        rememberProgressStateWithTickInterval(
                            player = player,
                            tickIntervalMs = VoiceTimeTickMillis,
                        )
                    if (recordedSeconds == null) {
                        liveBars =
                            rememberProgressStateWithTickCount(
                                player = player,
                                totalTickCount = style.bars,
                            )
                    }
                }
            }
        }
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
            savePosition?.invoke()
            stop()
        }
    }
    val pausedElapsed by
        remember(position) {
            derivedStateOf { if (position.longValue > 0L) position.longValue / 1000L else null }
        }
    val state =
        when {
            onRetry != null || failed -> VoiceClipState.Failed
            active && !playing -> VoiceClipState.Loading
            active -> VoiceClipState.Playing
            pausedElapsed != null -> VoiceClipState.Paused
            else -> VoiceClipState.Ready
        }
    val length = recordedSeconds?.toInt() ?: seconds
    val displaySeconds =
        when (state) {
            VoiceClipState.Playing ->
                (liveTime?.currentPositionMs?.div(1000L) ?: pausedElapsed ?: 0L).toInt()
            VoiceClipState.Paused -> (pausedElapsed ?: 0L).toInt()
            else -> length
        }
    val description =
        listOfNotNull(
                if (failed) stringResource(R.string.voice_play_failed) else null,
                if (ids.size > 1) stringResource(UiR.string.voice_clip, index + 1, ids.size)
                else null,
            )
            .joinToString(", ")
    VoiceClip(
        style = style,
        state = state,
        seconds = displaySeconds,
        onClick = {
            if (!interactive) return@VoiceClip
            if (onRetry != null) {
                onRetry()
            } else if (active) {
                savePosition?.invoke()
                stop()
            } else if (playback != null && !playback.recording) {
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
            val bars = liveBars
            if (recordedSeconds != null) {
                val elapsed = liveTime?.currentPositionMs ?: position.longValue
                (elapsed / (recordedSeconds * 1000)).toFloat().coerceIn(0f, 1f)
            } else if (bars != null && bars.durationMs > 0L) {
                bars.currentPositionProgress
            } else if (length == null || length <= 0) {
                0f
            } else {
                position.longValue / (length * 1000f)
            }
        },
    )
}

/** Elapsed time text ticks once per media second via Media3's progress state. */
private const val VoiceTimeTickMillis = 1_000L
