package ai.okou.android

import android.content.Context
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
internal class FakeMediaPlayerRegistry(
    var autoReady: Boolean = true,
    var defaultDurationMs: Long = 12_000L,
    var hasAudioTrack: Boolean = true,
    var onPrepare: ((FakeMediaPlayer) -> Unit)? = null,
) {
    val created = CopyOnWriteArrayList<FakeMediaPlayer>()
    private val active = AtomicInteger()
    private val peakActive = AtomicInteger()

    val activeCount: Int
        get() = active.get()

    val maxActiveCount: Int
        get() = peakActive.get()

    val current: FakeMediaPlayer?
        get() = created.lastOrNull { !it.released }

    fun factory(): (Context, Boolean) -> Player = { _, video ->
        val count = active.incrementAndGet()
        peakActive.accumulateAndGet(count, ::maxOf)
        FakeMediaPlayer(
                video = video,
                autoReady = autoReady,
                durationMs = defaultDurationMs,
                hasAudioTrack = hasAudioTrack,
                onPrepare = onPrepare,
                onRelease = { active.decrementAndGet() },
            )
            .also(created::add)
    }
}

@OptIn(UnstableApi::class)
internal class FakeMediaPlayer(
    val video: Boolean,
    private val autoReady: Boolean = true,
    durationMs: Long = 12_000L,
    hasAudioTrack: Boolean = true,
    private val onPrepare: ((FakeMediaPlayer) -> Unit)? = null,
    private val onRelease: () -> Unit = {},
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var mediaItems: List<MediaItem> = emptyList()
    private var playbackStateValue: Int = Player.STATE_IDLE
    private var playWhenReadyValue: Boolean = false
    private var positionMsValue: Long = 0L
    private var durationMsValue: Long = durationMs
    private var playbackParametersValue: PlaybackParameters = PlaybackParameters.DEFAULT
    private var volumeValue: Float = 1f
    private var unmuteVolumeValue: Float = 1f
    private var hasAudioTrackValue: Boolean = hasAudioTrack
    private var errorValue: PlaybackException? = null
    private var firstFrameRendered: Boolean = false
    private var releasedValue: Boolean = false

    val released: Boolean
        get() = releasedValue

    val currentItem: MediaItem?
        get() = mediaItems.firstOrNull()

    val currentUriString: String?
        get() = currentItem?.localConfiguration?.uri?.toString()

    val currentCacheKey: String?
        get() = currentItem?.localConfiguration?.customCacheKey

    val preparedUris = CopyOnWriteArrayList<String>()

    var positionReadCount: Int = 0
        private set

    override fun getState(): State {
        val commands =
            Player.Commands.Builder()
                .addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_PREPARE,
                    Player.COMMAND_STOP,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                    Player.COMMAND_SET_SPEED_AND_PITCH,
                    Player.COMMAND_GET_VOLUME,
                    Player.COMMAND_SET_VOLUME,
                    Player.COMMAND_GET_TRACKS,
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_TIMELINE,
                    Player.COMMAND_SET_MEDIA_ITEM,
                    Player.COMMAND_CHANGE_MEDIA_ITEMS,
                    Player.COMMAND_SET_VIDEO_SURFACE,
                    Player.COMMAND_RELEASE,
                )
                .build()
        val resolvedTracks =
            if (
                (playbackStateValue == Player.STATE_READY ||
                    playbackStateValue == Player.STATE_ENDED) && hasAudioTrackValue
            ) {
                defaultAudioTracks
            } else {
                Tracks.EMPTY
            }
        val playlist = mediaItems.mapIndexed { index, item ->
            MediaItemData.Builder("item-$index-${item.localConfiguration?.uri}")
                .setMediaItem(item)
                .setIsSeekable(durationMsValue > 0L)
                .setTracks(resolvedTracks)
                .setDurationUs(
                    if (
                        playbackStateValue == Player.STATE_READY ||
                            playbackStateValue == Player.STATE_ENDED
                    )
                        durationMsValue * 1000L
                    else C.TIME_UNSET,
                )
                .build()
        }
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(playlist)
            .setPlaybackState(playbackStateValue)
            .setPlayWhenReady(playWhenReadyValue, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackParameters(playbackParametersValue)
            .setVolume(volumeValue)
            .setUnmuteVolume(unmuteVolumeValue)
            .setContentPositionMs(PositionSupplier { readPositionMs() })
            .setPlayerError(errorValue)
            .setVideoSize(
                if (video && playbackStateValue == Player.STATE_READY) VideoSize(1280, 720)
                else VideoSize.UNKNOWN,
            )
            .setNewlyRenderedFirstFrame(firstFrameRendered)
            .build()
            .also { firstFrameRendered = false }
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        this.mediaItems = mediaItems.toList()
        this.positionMsValue =
            if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs.coerceAtLeast(0L)
        this.errorValue = null
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        currentUriString?.let(preparedUris::add)
        errorValue = null
        playbackStateValue = if (autoReady) Player.STATE_READY else Player.STATE_BUFFERING
        if (autoReady && video) firstFrameRendered = true
        invalidateState()
        onPrepare?.invoke(this)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReadyValue = playWhenReady
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(
        playbackParameters: PlaybackParameters,
    ): ListenableFuture<*> {
        this.playbackParametersValue = playbackParameters
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVolume(volume: Float, volumeOperationType: Int): ListenableFuture<*> {
        val constrained = volume.coerceIn(0f, 1f)
        if (constrained != 0f) {
            this.unmuteVolumeValue = constrained
        } else if (this.volumeValue != 0f) {
            this.unmuteVolumeValue = this.volumeValue
        }
        this.volumeValue = constrained
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        this.positionMsValue = if (positionMs == C.TIME_UNSET) 0L else positionMs.coerceAtLeast(0L)
        if (playbackStateValue == Player.STATE_ENDED) {
            playbackStateValue = Player.STATE_READY
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> =
        Futures.immediateVoidFuture()

    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> =
        Futures.immediateVoidFuture()

    override fun handleStop(): ListenableFuture<*> {
        playbackStateValue = Player.STATE_IDLE
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        if (!releasedValue) {
            releasedValue = true
            playbackStateValue = Player.STATE_IDLE
            playWhenReadyValue = false
            onRelease()
        }
        return Futures.immediateVoidFuture()
    }

    fun advancePosition(positionMs: Long) {
        this.positionMsValue = positionMs.coerceAtLeast(0L)
    }

    private fun readPositionMs(): Long {
        positionReadCount += 1
        return positionMsValue
    }

    fun emitReady(durationMs: Long = this.durationMsValue) {
        this.durationMsValue = durationMs
        this.errorValue = null
        this.playbackStateValue = Player.STATE_READY
        if (video) this.firstFrameRendered = true
        invalidateState()
    }

    fun emitBuffering() {
        this.errorValue = null
        this.playbackStateValue = Player.STATE_BUFFERING
        invalidateState()
    }

    fun emitEnded() {
        this.positionMsValue = this.durationMsValue
        this.playbackStateValue = Player.STATE_ENDED
        invalidateState()
    }

    fun emitHttpError(responseCode: Int) {
        val uri =
            currentItem?.localConfiguration?.uri
                ?: android.net.Uri.parse("https://example.test/media")
        val cause =
            HttpDataSource.InvalidResponseCodeException(
                responseCode,
                "HTTP $responseCode",
                IOException("HTTP $responseCode"),
                emptyMap(),
                DataSpec(uri),
                ByteArray(0),
            )
        emitError(
            PlaybackException(
                "HTTP $responseCode",
                cause,
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            ),
        )
    }

    fun emitGenericError(message: String = "Playback failed") {
        emitError(
            PlaybackException(
                message,
                IOException(message),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            ),
        )
    }

    private fun emitError(exception: PlaybackException) {
        this.errorValue = exception
        this.playbackStateValue = Player.STATE_IDLE
        invalidateState()
    }

    companion object {
        private val defaultAudioTracks =
            Tracks(
                listOf(
                    Tracks.Group(
                        TrackGroup(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()),
                        false,
                        intArrayOf(C.FORMAT_HANDLED),
                        booleanArrayOf(true),
                    ),
                ),
            )
    }
}
