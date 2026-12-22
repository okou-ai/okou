package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouIconButton
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.media.R
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.retainLivePageContent
import ai.okou.android.state.rememberArtifactMediaMuted
import ai.okou.android.state.rememberArtifactMediaSpeed
import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.HttpDataSource
import androidx.media3.ui.compose.material3.buttons.PlayPauseButton
import androidx.media3.ui.compose.material3.indicator.PositionAndDurationText
import androidx.media3.ui.compose.material3.indicator.ProgressSlider
import androidx.media3.ui.compose.state.ProgressStateWithTickInterval
import coil3.request.ImageRequest
import coil3.video.VideoFrameDecoder
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

val ArtifactPlaybackSpeeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

fun formatArtifactPlaybackSpeed(speed: Float): String =
    when (speed) {
        0.5f -> "0.5x"
        0.75f -> "0.75x"
        1f -> "1x"
        1.25f -> "1.25x"
        1.5f -> "1.5x"
        2f -> "2x"
        else -> "${speed}x"
    }

private val SingleRowMinSliderWidth = 160.dp
private val ControlBarGap = 4.dp

internal class PlaybackFrame(
    val progress: Float,
    val timeText: String,
    val durationMs: Long,
    val showPlay: Boolean,
    val canPlay: Boolean,
    val canSeek: Boolean,
    val hasAudioTrack: Boolean?,
)

@Stable
class ArtifactMediaController
internal constructor(
    val player: Player?,
    internal val passiveFrame: PlaybackFrame?,
    val opened: Boolean,
    val preparing: Boolean,
    val durationMs: Long,
    val playbackSpeed: Float,
    val muted: Boolean,
    val hasAudioTrack: Boolean?,
    val requestPlay: () -> Unit,
    val savePosition: () -> Unit,
    val setPlaybackSpeed: (Float) -> Unit,
    val toggleMuted: () -> Unit,
) {
    val hasDuration: Boolean
        get() = durationMs != C.TIME_UNSET && durationMs > 0L
}

@OptIn(UnstableApi::class)
@Composable
fun rememberArtifactMediaPlayer(
    content: MediaStream?,
    video: Boolean,
    active: Boolean,
    paging: Boolean,
    autoPlay: Boolean,
    localFile: File?,
    playerOpened: MutableState<Boolean>,
    playbackPosition: MutableLongState,
    failed: Boolean,
    onRenewMediaAccess: (suspend () -> HttpUrl?)?,
    onPlaybackFailure: () -> Unit,
    playbackSpeed: MutableFloatState = rememberArtifactMediaSpeed(),
    muted: MutableState<Boolean> = rememberArtifactMediaMuted(),
): ArtifactMediaController {
    val playbackActive = active && LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    var opened by playerOpened
    var positionMs by playbackPosition
    var speed by playbackSpeed
    var isMuted by muted
    var localFailed by remember(localFile) { mutableStateOf(false) }
    val readableLocal = localFile?.takeUnless { localFailed }
    val mediaKey =
        when {
            readableLocal != null -> "local:${readableLocal.path}"
            content != null -> "remote:${content.cacheKey}"
            else -> null
        }
    val playerActivated = rememberDestinationActivated(mediaKey, active, enabled = active)

    var player by remember(mediaKey) { mutableStateOf<Player?>(null) }
    var startRequested by remember { mutableStateOf(false) }
    var autoPlayPending by remember(autoPlay) { mutableStateOf(autoPlay) }
    var playbackState by remember { mutableIntStateOf(Player.STATE_IDLE) }
    var durationMs by remember(mediaKey) { mutableLongStateOf(C.TIME_UNSET) }
    var hasAudioTrack by remember(mediaKey) { mutableStateOf<Boolean?>(null) }
    var renewing by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val isActive by rememberUpdatedState(playbackActive)
    val isPaging by rememberUpdatedState(paging)
    val latestContent by rememberUpdatedState(content)
    val latestRenew by rememberUpdatedState(onRenewMediaAccess)
    val latestFailure by rememberUpdatedState(onPlaybackFailure)
    val latestSpeed by rememberUpdatedState(speed)
    val latestMuted by rememberUpdatedState(isMuted)

    fun applyPlaybackSpeed(instance: Player, targetSpeed: Float) {
        if (instance.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) {
            instance.playbackParameters = instance.playbackParameters.withSpeed(targetSpeed)
        }
    }

    fun applyMuted(instance: Player, targetMuted: Boolean) {
        if (instance.isCommandAvailable(Player.COMMAND_SET_VOLUME)) {
            if (targetMuted) instance.mute() else instance.unmute()
        }
    }

    fun saveCurrentPosition(instance: Player? = player) {
        val current = instance ?: return
        if (current.playbackState == Player.STATE_ENDED) {
            positionMs = 0L
            return
        }
        val currentPos = current.currentPosition
        if (currentPos >= 0L) positionMs = currentPos
    }

    fun pausePlayback() {
        autoPlayPending = false
        startRequested = false
        player?.let {
            saveCurrentPosition(it)
            it.pause()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { pausePlayback() }
    LaunchedEffect(playbackActive, paging) {
        if (!playbackActive || paging) pausePlayback()
    }
    LaunchedEffect(playbackActive, resumed, paging, mediaKey, failed, autoPlayPending) {
        if (
            autoPlayPending && playbackActive && resumed && !paging && mediaKey != null && !failed
        ) {
            autoPlayPending = false
            startRequested = true
            opened = true
        }
    }

    // Read once before disposal. The bar can be subcomposed after the player has been released.
    val passiveFrame =
        if (!playbackActive || paging) {
            remember(mediaKey) {
                player?.let {
                    // Match PositionAndDurationText's ticks without starting an observer.
                    val clock =
                        ProgressStateWithTickInterval(it, tickIntervalMs = 1_000, scope = scope)
                    // During rebuffering the bar reserves space using the last known duration.
                    val reportedDuration = clock.durationMs
                    PlaybackFrame(
                        progress =
                            if (reportedDuration > 0)
                                it.currentPosition.toFloat() / reportedDuration
                            else 0f,
                        timeText =
                            "${Util.getStringForTime(clock.currentPositionMs)} / ${Util.getStringForTime(reportedDuration)}",
                        durationMs = durationMs,
                        showPlay = Util.shouldShowPlayButton(it),
                        canPlay = Util.shouldEnablePlayPauseButton(it),
                        canSeek =
                            reportedDuration > 0 &&
                                it.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM),
                        hasAudioTrack = hasAudioTrack,
                    )
                }
            }
        } else null
    val playerMounted = playbackActive && playerActivated && opened && !failed && mediaKey != null
    if (playerMounted) {
        DisposableEffect(mediaKey, lifecycle) {
            val host = context.applicationContext as ArtifactMediaHost
            val mediaPlayer = host.createMediaPlayer(context, video)
            player = mediaPlayer
            playbackState = mediaPlayer.playbackState
            durationMs = mediaPlayer.duration
            hasAudioTrack = null
            renewing = false

            var disposed = false
            var renewalJob: Job? = null
            var renewalConsumed = false
            val initialLocal = readableLocal
            var loadedRemoteUrl: HttpUrl? = if (initialLocal == null) latestContent?.url else null
            val remoteCacheKey: String? =
                if (initialLocal == null) latestContent?.cacheKey else null

            fun remoteMediaItem(url: HttpUrl): MediaItem =
                MediaItem.Builder()
                    .setUri(url.toString())
                    .apply { if (remoteCacheKey != null) setCustomCacheKey(remoteCacheKey) }
                    .build()

            fun updateMetrics() {
                playbackState = mediaPlayer.playbackState
                val reported = mediaPlayer.duration
                if (reported != C.TIME_UNSET && reported > 0L) durationMs = reported
                if (
                    (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) &&
                        mediaPlayer.isCommandAvailable(Player.COMMAND_GET_TRACKS)
                ) {
                    hasAudioTrack = mediaPlayer.currentTracks.containsType(C.TRACK_TYPE_AUDIO)
                }
            }

            val listener =
                object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (disposed) return
                        updateMetrics()
                        if (state == Player.STATE_READY) {
                            renewalConsumed = false
                            renewing = false
                        } else if (state == Player.STATE_ENDED) {
                            saveCurrentPosition(mediaPlayer)
                        }
                    }

                    override fun onEvents(player: Player, events: Player.Events) {
                        if (disposed) return
                        updateMetrics()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (disposed) return
                        saveCurrentPosition(mediaPlayer)
                        if (initialLocal != null) {
                            localFailed = true
                            if (latestContent == null) latestFailure()
                            return
                        }
                        val failedUrl = loadedRemoteUrl
                        if (failedUrl != null && error.isAuthHttpFailure() && !renewalConsumed) {
                            val resumePosition = positionMs.coerceAtLeast(0L)
                            val shouldResume = mediaPlayer.playWhenReady
                            val newerUrl = latestContent?.url?.takeIf { it != failedUrl }
                            if (newerUrl != null) {
                                loadedRemoteUrl = newerUrl
                                mediaPlayer.setMediaItem(remoteMediaItem(newerUrl), resumePosition)
                                mediaPlayer.playWhenReady =
                                    shouldResume &&
                                        isActive &&
                                        !isPaging &&
                                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                                mediaPlayer.prepare()
                                return
                            }
                            val renew = latestRenew
                            if (renew != null) {
                                renewalConsumed = true
                                renewing = true
                                renewalJob?.cancel()
                                renewalJob = scope.launch {
                                    val freshUrl =
                                        try {
                                            renew()
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            null
                                        }
                                    if (disposed) return@launch
                                    renewing = false
                                    if (freshUrl != null) {
                                        loadedRemoteUrl = freshUrl
                                        mediaPlayer.setMediaItem(
                                            remoteMediaItem(freshUrl),
                                            resumePosition,
                                        )
                                        mediaPlayer.playWhenReady =
                                            shouldResume &&
                                                mediaPlayer.playWhenReady &&
                                                isActive &&
                                                !isPaging &&
                                                lifecycle.currentState.isAtLeast(
                                                    Lifecycle.State.RESUMED,
                                                )
                                        mediaPlayer.prepare()
                                    } else {
                                        latestFailure()
                                    }
                                }
                                return
                            }
                        }
                        latestFailure()
                    }
                }

            mediaPlayer.addListener(listener)
            applyPlaybackSpeed(mediaPlayer, latestSpeed)
            applyMuted(mediaPlayer, latestMuted)
            val item =
                if (initialLocal != null) MediaItem.fromUri(Uri.fromFile(initialLocal))
                else remoteMediaItem(checkNotNull(loadedRemoteUrl))
            val shouldStart =
                startRequested &&
                    isActive &&
                    !isPaging &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            startRequested = false
            mediaPlayer.setMediaItem(item, positionMs.coerceAtLeast(0L))
            mediaPlayer.playWhenReady = shouldStart
            mediaPlayer.prepare()
            updateMetrics()

            onDispose {
                disposed = true
                renewalJob?.cancel()
                mediaPlayer.removeListener(listener)
                saveCurrentPosition(mediaPlayer)
                mediaPlayer.release()
                if (player === mediaPlayer) player = null
                playbackState = Player.STATE_IDLE
                durationMs = C.TIME_UNSET
                hasAudioTrack = null
                renewing = false
                startRequested = false
            }
        }
    }

    val preparing =
        playerMounted &&
            (renewing ||
                player == null ||
                playbackState == Player.STATE_IDLE ||
                playbackState == Player.STATE_BUFFERING)

    return ArtifactMediaController(
        player = player,
        passiveFrame = passiveFrame,
        opened = opened,
        preparing = preparing,
        durationMs = passiveFrame?.durationMs ?: durationMs,
        playbackSpeed = speed,
        muted = isMuted,
        // A swipe can start while tracks are still unknown and finish after they resolve.
        hasAudioTrack = if (passiveFrame != null) passiveFrame.hasAudioTrack else hasAudioTrack,
        requestPlay = {
            if (
                playbackActive &&
                    !paging &&
                    mediaKey != null &&
                    !failed &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                val ready = player
                if (ready == null) {
                    startRequested = true
                    opened = true
                } else {
                    if (ready.playbackState == Player.STATE_ENDED) ready.seekTo(0L)
                    ready.play()
                }
            }
        },
        savePosition = { saveCurrentPosition() },
        setPlaybackSpeed = { targetSpeed ->
            require(targetSpeed.isFinite() && targetSpeed > 0f) {
                "Playback speed must be positive and finite: $targetSpeed"
            }
            if (playbackActive && !paging) {
                speed = targetSpeed
                player?.let { applyPlaybackSpeed(it, targetSpeed) }
            }
        },
        toggleMuted = {
            if (playbackActive && !paging && hasAudioTrack != false) {
                val nextMuted = !isMuted
                isMuted = nextMuted
                player?.let { applyMuted(it, nextMuted) }
            }
        },
    )
}

@OptIn(UnstableApi::class)
@Composable
fun MediaPlaybackControlBar(
    controller: ArtifactMediaController,
    active: Boolean,
    modifier: Modifier = Modifier,
    showBuffering: Boolean = false,
    bufferingTag: String = "artifact_audio_buffering",
) {
    val playbackLabel = stringResource(R.string.artifact_play_media)
    val bufferingLabel = stringResource(R.string.artifact_preview_loading)
    val interactive = LocalDestinationInteractive.current && active
    val reducedMotion = rememberReducedMotion()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player = controller.player.takeIf { interactive }
    val frame = controller.passiveFrame
    val buffering = retainLivePageContent(interactive || frame == null, showBuffering)
    val timeStyle = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum")
    val speedStyle = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val sampleTime =
        if (controller.durationMs >= 3_600_000L) "00:00:00 / 00:00:00" else "00:00 / 00:00"
    val reservedTimeWidth =
        remember(measurer, density, timeStyle, sampleTime) {
            with(density) {
                measurer.measure(sampleTime, timeStyle, softWrap = false).size.width.toDp()
            }
        }
    val reservedSpeedWidth =
        remember(measurer, density, speedStyle) {
            with(density) {
                val width =
                    measurer.measure("1.25x", speedStyle, softWrap = false).size.width.toDp()
                maxOf(48.dp, width + 16.dp)
            }
        }

    var speedMenuOpen by remember { mutableStateOf(false) }
    var speedFocused by remember { mutableStateOf(false) }
    var restoreSpeedFocus by remember { mutableStateOf(false) }
    val speedFocusRequester = remember { FocusRequester() }
    LaunchedEffect(interactive) {
        if (!interactive) {
            speedMenuOpen = false
            restoreSpeedFocus = false
        }
    }
    LaunchedWhenInteractive(speedMenuOpen, restoreSpeedFocus, interactive) {
        if (!speedMenuOpen && restoreSpeedFocus) {
            restoreSpeedFocus = false
            if (interactive) speedFocusRequester.requestFocus()
        }
    }

    @Composable
    fun playPauseSlot(content: @Composable () -> Unit) {
        Box(contentAlignment = Alignment.Center) {
            if (buffering) {
                OkouCircularProgressIndicator(
                    modifier =
                        Modifier.size(40.dp)
                            .semantics {
                                contentDescription = bufferingLabel
                                if (interactive) liveRegion = LiveRegionMode.Polite
                            }
                            .testTag(bufferingTag),
                    strokeWidth = 2.dp,
                    reducedMotion = reducedMotion,
                )
            }
            content()
        }
    }

    @Composable
    fun playPauseAction() {
        if (player == null) {
            playPauseSlot {
                val showPlay = frame?.showPlay != false
                OkouIconButton(
                    onClick = controller.requestPlay,
                    interactive = interactive,
                    enabled = frame?.canPlay ?: !controller.preparing,
                ) {
                    Icon(
                        painterResource(
                            if (showPlay) R.drawable.okou_ic_play_arrow
                            else R.drawable.okou_ic_pause,
                        ),
                        stringResource(
                            if (showPlay) R.string.artifact_play else R.string.artifact_pause,
                        ),
                    )
                }
            }
        } else {
            playPauseSlot {
                PlayPauseButton(
                    player = player,
                    painter = {
                        painterResource(
                            if (showPlay) R.drawable.okou_ic_play_arrow
                            else R.drawable.okou_ic_pause,
                        )
                    },
                    contentDescription = {
                        stringResource(
                            if (showPlay) R.string.artifact_play else R.string.artifact_pause,
                        )
                    },
                    onClick = {
                        if (interactive) {
                            if (!showPlay) {
                                controller.savePosition()
                                onClick()
                            } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                onClick()
                            }
                        }
                    },
                )
            }
        }
    }

    @Composable
    fun sliderControl(sliderModifier: Modifier) {
        if (player == null) {
            val idleSlider =
                remember(frame) {
                    SliderState(value = frame?.progress ?: 0f, trackRange = 0f..1f)
                }
            val colors = SliderDefaults.colors()
            Slider(
                state = idleSlider,
                onValueChange = {},
                enabled = false,
                colors =
                    if (frame?.canSeek == true)
                        colors.copy(
                            disabledThumbColor = colors.thumbColor,
                            disabledActiveTrackColor = colors.activeTrackColor,
                            disabledInactiveTrackColor = colors.inactiveTrackColor,
                            disabledActiveTickColor = colors.activeTickColor,
                            disabledInactiveTickColor = colors.inactiveTickColor,
                        )
                    else colors,
                modifier = sliderModifier.semantics { contentDescription = playbackLabel },
            )
        } else {
            ProgressSlider(
                player = player,
                modifier = sliderModifier.semantics { contentDescription = playbackLabel },
            )
        }
    }

    @Composable
    fun durationControl() {
        if (!controller.hasDuration) return
        ProvideTextStyle(timeStyle) {
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            if (frame != null) {
                Text(
                    frame.timeText,
                    color = color,
                    maxLines = 1,
                    softWrap = false,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
            } else if (player != null) {
                PositionAndDurationText(player = player, separator = " / ", color = color)
            }
        }
    }

    @Composable
    fun speedControl() {
        val speedText = formatArtifactPlaybackSpeed(controller.playbackSpeed)
        val speedDescription = stringResource(R.string.artifact_playback_speed, speedText)
        val normalLabel =
            stringResource(
                R.string.artifact_playback_speed_normal,
                formatArtifactPlaybackSpeed(1f),
            )
        val speedColor =
            if (controller.playbackSpeed == 1f) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.primary
        Box {
            TextButton(
                onClick = {
                    if (interactive) {
                        restoreSpeedFocus = speedFocused
                        speedMenuOpen = true
                    }
                },
                enabled = interactive,
                modifier =
                    Modifier.sizeIn(minWidth = reservedSpeedWidth, minHeight = 48.dp)
                        .focusRequester(speedFocusRequester)
                        .onFocusChanged { speedFocused = it.isFocused }
                        .semantics { contentDescription = speedDescription }
                        .testTag("artifact_media_speed"),
                colors =
                    ButtonDefaults.textButtonColors(
                        contentColor = speedColor,
                        disabledContentColor = speedColor,
                    ),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                Text(
                    text = speedText,
                    modifier = Modifier.clearAndSetSemantics {},
                    style = speedStyle,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            val menuVisible = speedMenuOpen && interactive
            fun closeSpeedMenu() {
                speedMenuOpen = false
            }
            WorkspaceMenu(
                expanded = menuVisible,
                items =
                    if (menuVisible) {
                        ArtifactPlaybackSpeeds.map { option ->
                            val label =
                                if (option == 1f) normalLabel
                                else formatArtifactPlaybackSpeed(option)
                            WorkspaceMenuItem(
                                label = label,
                                selected = option == controller.playbackSpeed,
                                key = option,
                                onClick = {
                                    controller.setPlaybackSpeed(option)
                                    closeSpeedMenu()
                                },
                            )
                        }
                    } else emptyList(),
                close = ::closeSpeedMenu,
                showSelectedOnOpen = true,
            )
        }
    }

    @Composable
    fun muteControl() {
        val audioTrackMissing = controller.hasAudioTrack == false
        val showMuted = audioTrackMissing || controller.muted
        val muteDescription =
            stringResource(
                when {
                    audioTrackMissing -> R.string.artifact_no_audio_track
                    controller.muted -> R.string.artifact_unmute
                    else -> R.string.artifact_mute
                },
            )
        OkouIconButton(
            onClick = controller.toggleMuted,
            enabled = !audioTrackMissing,
            interactive = interactive,
            modifier = Modifier.testTag("artifact_media_mute"),
        ) {
            Icon(
                painterResource(
                    if (showMuted) R.drawable.okou_ic_volume_off else R.drawable.okou_ic_volume_up,
                ),
                contentDescription = muteDescription,
            )
        }
    }

    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .focusProperties {
                canFocus = false
                if (!interactive) onEnter = { cancelFocusChange() }
            }
            .focusGroup(),
    ) {
        val singleRowSliderWidth =
            maxWidth - 48.dp - 48.dp - reservedTimeWidth - reservedSpeedWidth - ControlBarGap * 4
        val twoRowActionsWidth =
            48.dp + reservedTimeWidth + reservedSpeedWidth + 48.dp + ControlBarGap * 4
        when {
            singleRowSliderWidth >= SingleRowMinSliderWidth ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(ControlBarGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    playPauseAction()
                    sliderControl(Modifier.weight(1f))
                    durationControl()
                    speedControl()
                    muteControl()
                }
            twoRowActionsWidth <= maxWidth ->
                Column(Modifier.fillMaxWidth()) {
                    sliderControl(Modifier.fillMaxWidth())
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        horizontalArrangement = Arrangement.spacedBy(ControlBarGap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        playPauseAction()
                        durationControl()
                        Spacer(Modifier.weight(1f))
                        speedControl()
                        muteControl()
                    }
                }
            else ->
                Column(Modifier.fillMaxWidth()) {
                    sliderControl(Modifier.fillMaxWidth())
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        horizontalArrangement = Arrangement.spacedBy(ControlBarGap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        playPauseAction()
                        Spacer(Modifier.weight(1f))
                        speedControl()
                        muteControl()
                    }
                    if (controller.hasDuration) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                            durationControl()
                        }
                    }
                }
        }
    }
}

@Composable
fun VideoPlayBadge(
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    iconSize: Dp = 24.dp,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier.size(size).background(colors.secondaryContainer.copy(alpha = 0.92f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(R.drawable.okou_ic_play_arrow),
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            tint = colors.onSecondaryContainer,
        )
    }
}

fun localVideoFrameRequest(context: Context, file: File): ImageRequest =
    ImageRequest.Builder(context)
        .data(file)
        // Staged attachments use extensionless UUID filenames; their kind is already known.
        .decoderFactory { result, options, _ -> VideoFrameDecoder(result.source, options) }
        .build()

@OptIn(UnstableApi::class)
private fun PlaybackException.isAuthHttpFailure(): Boolean {
    var cause: Throwable? = this.cause
    var depth = 0
    while (cause != null && depth++ < 8) {
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            return cause.responseCode == 401 || cause.responseCode == 403
        }
        cause = cause.cause
    }
    return false
}
