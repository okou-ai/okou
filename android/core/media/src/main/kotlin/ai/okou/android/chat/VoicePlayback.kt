package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.artifacts.MediaStream
import ai.okou.android.artifacts.rememberArtifactMediaPlayer
import ai.okou.android.core.media.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberPreparationSkeleton
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.state.ProgressStateWithTickCount
import androidx.media3.ui.compose.state.ProgressStateWithTickInterval
import androidx.media3.ui.compose.state.rememberProgressStateWithTickCount
import androidx.media3.ui.compose.state.rememberProgressStateWithTickInterval
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

data class VoicePlaybackSource(val url: HttpUrl, val durationSeconds: Double?)

/** A workspace has one audio slot. A microphone capture holds it until the recorder releases it. */
@Stable
class VoicePlayback(
    internal val workspace: String,
    internal val sentVoiceSeconds: (String) -> Int? = { null },
    internal val resolve: suspend (String) -> VoicePlaybackSource,
) {
    private object Capture

    private var active by mutableStateOf<Any?>(null)
    private var mountedPlayers by mutableIntStateOf(0)

    val isRecording: Boolean
        get() = active === Capture

    suspend fun <T> withCapture(record: suspend () -> T): T {
        check(!isRecording)
        active = Capture
        try {
            // Changing the selection schedules disposal. The recorder can start on IO immediately.
            if (mountedPlayers > 0) snapshotFlow { mountedPlayers }.first { it == 0 }
            return record()
        } finally {
            active = null
        }
    }

    @Composable
    internal fun TrackPlayerLifetime() {
        DisposableEffect(this) {
            mountedPlayers++
            onDispose { mountedPlayers-- }
        }
    }

    fun stopPlayback() {
        if (!isRecording) active = null
    }

    internal fun play(owner: Any) {
        if (!isRecording) active = owner
    }

    internal fun isActive(owner: Any): Boolean = active === owner

    internal fun stop(owner: Any) {
        if (isActive(owner)) active = null
    }
}

val LocalVoicePlayback = staticCompositionLocalOf<VoicePlayback?> { null }

@Composable
fun VoiceDraftPlayer(
    fileId: String?,
    localFile: File?,
    durationSeconds: Int?,
    enabled: Boolean,
    onRetry: (() -> Unit)?,
) {
    VoicePlayer(
        ids = listOfNotNull(fileId),
        local = localFile,
        duration = durationSeconds,
        style = VoiceClipStyle.Compact,
        enabled = enabled,
        onRetry = onRetry,
    )
}

/** A sent voice message. */
@Composable
fun VoiceMessagePlayer(ids: List<String>) {
    VoicePlayer(ids, local = null, duration = null, style = VoiceClipStyle.Full)
}

// Keep the precise recording length for progress when Media3 can only estimate it.
private data class ClipDuration(val seconds: Int, val recordedSeconds: Double? = null)

/**
 * A [VoiceClip] that plays. Only the selected row resolves a signed URL or mounts a player.
 *
 * With [onRetry] the recording has not reached the server, and the pill retries that instead.
 */
@OptIn(UnstableApi::class)
@Composable
private fun VoicePlayer(
    ids: List<String>,
    local: File?,
    duration: Int?,
    style: VoiceClipStyle,
    enabled: Boolean = true,
    onRetry: (() -> Unit)? = null,
) {
    val playback = LocalVoicePlayback.current
    val interactive = LocalDestinationInteractive.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val owner = remember(playback, local ?: ids) { Any() }
    var index by remember(owner) { mutableIntStateOf(0) }
    var failed by remember(owner) { mutableStateOf(false) }
    val fileId = ids.getOrNull(index)
    val durations = remember(owner) { mutableStateMapOf<Int, ClipDuration>() }
    val timing = durations[index]
    val recordedSeconds = timing?.recordedSeconds
    val length =
        timing?.seconds
            ?: duration
            ?: remember(playback, fileId) {
                if (playback == null) null else fileId?.let(playback.sentVoiceSeconds)
            }
    val canPlay = interactive && enabled && onRetry == null
    val active = canPlay && playback != null && playback.isActive(owner)
    fun stop() {
        playback?.stop(owner)
    }
    // A pause can arrive after the tap but before the first frame that mounts the player.
    if (canPlay && playback != null) {
        LifecycleResumeEffect(owner) { onPauseOrDispose { stop() } }
    }
    val position = remember(owner, index) { mutableLongStateOf(0L) }
    var playbackReady = false
    var showLoading = false
    var liveTime: ProgressStateWithTickInterval? = null
    var liveBars: ProgressStateWithTickCount? = null
    var savePosition: (() -> Unit)? = null
    if (active) {
        val clipIndex = index
        key(owner, clipIndex) {
            var content by remember { mutableStateOf<MediaStream?>(null) }
            var readable by remember { mutableStateOf<File?>(null) }

            suspend fun resolve(id: String): HttpUrl {
                val source =
                    try {
                        playback.resolve(id)
                    } catch (cancelled: CancellationException) {
                        // A disposed request may finish after the same row has been selected again.
                        if (currentCoroutineContext().isActive) stop()
                        throw cancelled
                    }
                source.durationSeconds?.let { durations[clipIndex] = ClipDuration(it.toInt(), it) }
                // The controller treats a different content URL as a newer grant on the next 403.
                content =
                    MediaStream(
                        source.url,
                        video = false,
                        cacheKey = "voice:${playback.workspace}:$id",
                    )
                return source.url
            }

            LaunchedWhenInteractive(owner, clipIndex) {
                try {
                    if (local != null && withContext(Dispatchers.IO) { local.isFile }) {
                        readable = local
                    } else {
                        resolve(checkNotNull(fileId))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                    stop()
                }
            }
            // Effects dispose in reverse order. Release the player before admitting the microphone.
            playback.TrackPlayerLifetime()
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
                    onRenewMediaAccess = fileId?.let { id -> suspend { resolve(id) } },
                    onPlaybackFailure = {
                        failed = true
                        stop()
                    },
                )
            val player = controller.player
            // A ready player can be silent during a transient loss of audio focus.
            playbackReady = player != null && !controller.preparing
            showLoading = rememberPreparationSkeleton(preparing = !playbackReady)
            if (player != null) {
                savePosition = controller.savePosition
                DisposableEffect(player) {
                    fun updatePlayback() {
                        if (!playback.isActive(owner) || index != clipIndex) return
                        if (durations[clipIndex]?.recordedSeconds == null && player.duration > 0) {
                            durations[clipIndex] =
                                ClipDuration(((player.duration + 999) / 1000).toInt())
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
    }
    val elapsedMs = liveTime?.currentPositionMs ?: position.longValue
    val state =
        when {
            onRetry != null || failed -> VoiceClipState.Failed
            showLoading -> VoiceClipState.Loading
            active -> VoiceClipState.Playing
            else -> VoiceClipState.Ready
        }
    // Keep the duration until playback starts and the elapsed time across buffering dips.
    val displaySeconds =
        if (state != VoiceClipState.Failed && (playbackReady || elapsedMs > 0L)) {
            (elapsedMs / 1000L).toInt()
        } else length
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
            } else if (
                playback != null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                failed = false
                playback.play(owner)
            }
        },
        enabled =
            enabled &&
                (onRetry != null ||
                    playback != null &&
                        !playback.isRecording &&
                        (ids.isNotEmpty() || local != null)),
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
