package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.core.media.R as MediaR
import android.view.KeyEvent as AndroidKeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// Use native font metrics for layout and a single Robolectric graphics mode across the fixture.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-rUS-w800dp-h800dp")
internal class ArtifactMediaControlsRootTest : ContentComposeFixture() {

    private val players = FakeMediaPlayerRegistry()
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        app.mediaPlayerFactory = null
    }

    @Test
    fun prePlaySpeedAndMuteSelectionsApplyImmediatelyOnFirstPlay() {
        val mediaState = ArtifactPreviewMediaState()
        val item = ArtifactItem("vid-pre", "Demo", ArtifactKind.Video, null)
        val source = artifactSource(item, "https://cdn.example.test/demo.mp4", video = true)

        setMediaContent {
            VideoViewerPage(
                source = source,
                description = item.title,
                modifier = Modifier.size(360.dp, 640.dp),
                active = true,
                paging = false,
                autoPlay = false,
                playerOpened = mediaState.opened,
                playbackPosition = mediaState.position,
                playbackSpeed = mediaState.speed,
                muted = mediaState.muted,
            )
        }

        // Before Play, player is unmounted yet speed and mute controls are actionable.
        assertNull(players.current)
        val speed = tag("artifact_media_speed").assertDisplayedAndEnabled()
        tag("artifact_media_mute").assertDisplayedAndEnabled()

        speed.clickAndExpect { text("1x · Normal").assertIsDisplayed().assertIsSelected() }
        text("1.5x").clickAndExpect { speed.assertIsNotFocused() }
        desc(string(MediaR.string.artifact_mute)).performClick()
        desc(string(MediaR.string.artifact_unmute)).assertIsDisplayed()
        assertNull(players.current)

        val mounted = playAndAwaitPlayer()
        compose.runOnIdle {
            assertEquals(1.5f, mounted.playbackParameters.speed, 0f)
            assertEquals(1f, mounted.playbackParameters.pitch, 0f)
            assertEquals(0f, mounted.volume, 0f)
        }

        // Live toggle unmutes and updates playback speed on the mounted ExoPlayer.
        desc(string(MediaR.string.artifact_unmute)).performClick()
        clickThrough(speed, text("2x"))
        compose.runOnIdle {
            assertEquals(1f, mounted.volume, 0f)
            assertEquals(2f, mounted.playbackParameters.speed, 0f)
            assertEquals(1f, mounted.playbackParameters.pitch, 0f)
        }
    }

    @Test
    fun audioPreviewSupportsSpeedMenuAndPlayerMute() {
        val mediaState = ArtifactPreviewMediaState()
        val audioSource = audioSource("https://cdn.example.test/briefing.mp3", "audio:briefing")

        setMediaContent {
            Column(Modifier.size(360.dp, 640.dp).padding(horizontal = 20.dp)) {
                AudioArtifactPreview(
                    source = audioSource,
                    active = true,
                    playerOpened = mediaState.opened,
                    playbackPosition = mediaState.position,
                    onPlaybackFailure = {},
                    playbackSpeed = mediaState.speed,
                    muted = mediaState.muted,
                )
            }
        }

        val player = playAndAwaitPlayer()

        clickThrough(tag("artifact_media_speed"), text("0.75x"))
        desc(string(MediaR.string.artifact_mute)).performClick()

        compose.runOnIdle {
            assertEquals(0.75f, player.playbackParameters.speed, 0f)
            assertEquals(1f, player.playbackParameters.pitch, 0f)
            assertEquals(0f, player.volume, 0f)
        }
        val actionLabel = desc(string(MediaR.string.artifact_playback_speed, "0.75x"))
        assertDisplayed(actionLabel, desc(string(MediaR.string.artifact_unmute)))
    }

    @Test
    fun audioBarStopsWithThePlayerAndRestoresItsPositionWithoutReplaying() {
        val media = ArtifactPreviewMediaState()
        val interactive = mutableStateOf(true)
        val source = audioSource("https://cdn.example.test/first.mp3", "first")
        setMediaContent {
            CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                AudioArtifactPreview(
                    source = source,
                    active = true,
                    playerOpened = media.opened,
                    playbackPosition = media.position,
                    onPlaybackFailure = {},
                )
            }
        }
        val player = playAndAwaitPlayer()
        compose.runOnIdle { player.seekTo(3_750L) }
        assertDisplayed("00:03 / 00:12")
        compose.runOnIdle { interactive.value = false }
        compose.runOnIdle {
            assertTrue(player.released)
            assertEquals(0, players.activeCount)
            assertEquals(3_750L, media.position.longValue)
        }
        assertMissing(tag("artifact_media_speed"), tag("artifact_media_mute"))
        unmergedText("00:03 / 00:12").assertDoesNotExist()
        unmergedTag("artifact_media_mute").assertIsEnabled()
        compose.runOnIdle { interactive.value = true }
        desc(string(MediaR.string.artifact_play)).assertIsEnabled()
        assertDisplayed("00:03 / 00:12")
        compose.runOnIdle { assertFalse(checkNotNull(players.current).playWhenReady) }
    }

    @Test
    fun pagingBlocksSeekingAndMuteWithoutDimmingControls() {
        val media = ArtifactPreviewMediaState()
        val paging = mutableStateOf(false)
        val source = audioSource("https://cdn.example.test/first.mp3", "first")
        setMediaContent {
            AudioArtifactPreview(
                source = source,
                active = true,
                paging = paging.value,
                playerOpened = media.opened,
                playbackPosition = media.position,
                onPlaybackFailure = {},
            )
        }
        val player = playAndAwaitPlayer()
        compose.runOnIdle { player.seekTo(3_750L) }
        val sliderLabel = string(MediaR.string.artifact_play_media)
        desc(sliderLabel).assertIsEnabled()
        compose.runOnIdle { paging.value = true }
        assertMissing(desc(sliderLabel), tag("artifact_media_mute"))
        unmergedTag("artifact_media_mute").assertIsEnabled().performTouchInput { click() }
        desc(sliderLabel, useUnmergedTree = true).performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(3_750L, player.currentPosition)
            assertEquals(1f, player.volume, 0f)
            paging.value = false
        }
        desc(sliderLabel).assertIsEnabled()
        tag("artifact_media_mute").performClick()
        compose.runOnIdle { assertEquals(0f, player.volume, 0f) }
    }

    @Test
    fun silentVideoWithoutAudioTrackDisablesMuteControlOnceReady() {
        players.hasAudioTrack = false
        mountVideo(
            url = "https://cdn.example.test/silent-loop.mp4",
            cacheKey = "video:silent",
            description = "Silent loop",
        )

        // Before tracks resolve, mute is enabled; after Play resolves no audio track, it disables.
        tag("artifact_media_mute").assertIsEnabled()
        val player = playAndAwaitPlayer()

        val noAudio = desc(string(MediaR.string.artifact_no_audio_track))
        noAudio.assertIsDisplayed().assertIsNotEnabled()
        tag("artifact_media_speed").assertIsEnabled()

        // Mid-playback rebuffering keeps the resolved no-audio-track state disabled without
        // flickering back to an enabled Mute button.
        compose.runOnIdle { player.emitBuffering() }
        noAudio.assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { player.emitReady() }
        noAudio.assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun muteReflectsNewTrackInformationDuringPaging() {
        players.autoReady = false
        players.hasAudioTrack = false
        val paging = mutableStateOf(false)
        val source =
            mutableStateOf(videoSource("https://cdn.example.test/silent-loop.mp4", "video:silent"))
        val active = mutableStateOf(true)
        setMediaContent {
            VideoViewerPage(
                source = source.value,
                description = "Silent loop",
                modifier = Modifier.size(360.dp, 640.dp),
                active = active.value,
                paging = paging.value,
                autoPlay = false,
            )
        }
        val player = playAndAwaitPlayer()
        val mute = desc(string(MediaR.string.artifact_mute))
        mute.assertIsEnabled()
        compose.runOnIdle { paging.value = true }
        mute.assertDoesNotExist()
        compose.runOnIdle { player.emitReady() }
        unmergedTag("artifact_media_mute").assertIsNotEnabled()

        compose.runOnIdle { paging.value = false }
        desc(string(MediaR.string.artifact_no_audio_track)).assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { active.value = false }
        val button = unmergedTag("artifact_media_mute")
        button.assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(player.released)
            source.value = videoSource("https://cdn.example.test/new.mp4", "video:new")
        }
        button.assertIsEnabled()
    }

    @Test
    fun mixedPagerPreservesSpeedAndMutePerItemAcrossPlayerRecreationWithoutCrossItemLeak() {
        val videoState = ArtifactPreviewMediaState()
        val audioState = ArtifactPreviewMediaState()
        val videoSource = videoSource("https://cdn.example.test/clip.mp4", "video:clip")
        val audioSource = audioSource("https://cdn.example.test/recap.mp3", "audio:recap")

        setMediaContent {
            val pager = rememberPagerState(initialPage = 0, pageCount = { 2 })
            HorizontalPager(state = pager, modifier = Modifier.size(360.dp, 640.dp)) { page ->
                if (page == 0)
                    VideoViewerPage(
                        source = videoSource,
                        description = "Clip",
                        modifier = Modifier.fillMaxSize(),
                        active = pager.currentPage == 0,
                        paging = pager.isScrollInProgress,
                        autoPlay = false,
                        playerOpened = videoState.opened,
                        playbackPosition = videoState.position,
                        playbackSpeed = videoState.speed,
                        muted = videoState.muted,
                    )
                else
                    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
                        AudioArtifactPreview(
                            source = audioSource,
                            active = pager.currentPage == 1,
                            playerOpened = audioState.opened,
                            playbackPosition = audioState.position,
                            onPlaybackFailure = {},
                            paging = pager.isScrollInProgress,
                            playbackSpeed = audioState.speed,
                            muted = audioState.muted,
                        )
                        Box(Modifier.weight(1f).fillMaxWidth().testTag("test_audio_swipe_area"))
                    }
            }
        }

        // Play video, set 1.25x and muted, then swipe to audio page.
        val firstVideoPlayer = playAndAwaitPlayer()
        clickThrough(tag("artifact_media_speed"), text("1.25x"))
        desc(string(MediaR.string.artifact_mute)).performClick()
        compose.runOnIdle { firstVideoPlayer.seekTo(4_000L) }

        tag("artifact_preview_surface").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { firstVideoPlayer.released }

        // Audio page starts at 1x and unmuted (no cross-item mute leak).
        waitDesc(string(MediaR.string.artifact_mute), 5_000)
        desc(string(MediaR.string.artifact_playback_speed, "1x")).assertIsDisplayed()

        // Swipe back to video: a recreated ExoPlayer restores 1.25x, muted, and saved position.
        tag("test_audio_swipe_area").performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { players.current != null && players.current !== firstVideoPlayer }
        val restoredVideoPlayer = checkNotNull(players.current)
        compose.runOnIdle {
            assertEquals(1.25f, restoredVideoPlayer.playbackParameters.speed, 0f)
            assertEquals(0f, restoredVideoPlayer.volume, 0f)
            assertEquals(4_000L, restoredVideoPlayer.currentPosition)
        }
    }

    @Test
    fun stagedVideoFailureBeforeFirstFrameKeepsAutoplayOnTheRemoteStream() {
        players.autoReady = false
        val stream = MediaStream("https://cdn.example.test/clip.mp4".toHttpUrl(), true, "clip")
        val local = openStagedVideo(stream)
        compose.runOnIdle {
            assertTrue(local.playWhenReady)
            assertFalse(local.isPlaying)
            local.emitGenericError()
        }
        compose.runOnIdle {
            val remote = checkNotNull(players.current)
            assertEquals(stream.url.toString(), remote.currentUriString)
            assertEquals(stream.cacheKey, remote.currentCacheKey)
            assertEquals(0L, remote.currentPosition)
            remote.emitReady()
            assertTrue(remote.isPlaying)
            assertEquals(1, players.maxActiveCount)
        }
    }

    @Test
    fun unreadableVideoWithoutAStreamShowsThePlaybackFailure() {
        val local = openStagedVideo(null)
        compose.runOnIdle { local.emitGenericError() }
        assertDisplayed(string(MediaR.string.artifact_preview_unavailable))
        assertEquals(0, players.activeCount)
    }

    @Test
    fun stagedAudioFailureKeepsExplicitPlayAndPlaybackSettings() {
        val local = playStagedAudio()
        clickThrough(tag("artifact_media_speed"), text("1.5x"))
        desc(string(MediaR.string.artifact_mute)).performClick()
        compose.runOnIdle {
            local.advancePosition(4_200L)
            local.emitGenericError()
        }
        compose.runOnIdle {
            val remote = checkNotNull(players.current)
            assertEquals("audio:briefing", remote.currentCacheKey)
            assertTrue(remote.isPlaying)
            assertEquals(4_200L, remote.currentPosition)
            assertEquals(1.5f, remote.playbackParameters.speed, 0f)
            assertEquals(0f, remote.volume, 0f)
            assertEquals(1, players.maxActiveCount)
        }
    }

    @Test
    fun stagedAudioFailureRespectsPause() {
        val local = playStagedAudio()
        desc(string(MediaR.string.artifact_pause)).performClick()
        compose.runOnIdle { local.emitGenericError() }
        assertPausedStream()
    }

    @Test
    fun pagingDuringStagedAudioFailureCancelsPlayback() {
        val paging = mutableStateOf(false)
        val local = playStagedAudio(paging = paging)
        compose.runOnIdle {
            local.emitGenericError()
            paging.value = true
        }
        compose.runOnIdle { paging.value = false }
        assertPausedStream()
    }

    @Test
    fun backgroundingDuringStagedAudioFailureCancelsPlaybackOnReturn() {
        val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
        val local = playStagedAudio(lifecycle = lifecycle)
        compose.runOnIdle {
            local.emitGenericError()
            lifecycle.currentState = Lifecycle.State.STARTED
        }
        compose.runOnUiThread { lifecycle.currentState = Lifecycle.State.RESUMED }
        assertPausedStream()
    }

    @Test
    fun stagedAudioFailureDoesNotStartADifferentStream() {
        val source = mutableStateOf(stagedAudio())
        val local = playStagedAudio(source)
        compose.runOnIdle {
            local.emitGenericError()
            source.value = audioSource("https://cdn.example.test/next.mp3", "audio:next")
        }
        assertPausedStream("audio:next")
    }

    @Test
    fun presignedUrlRenewalPreservesActiveSpeedAndMuteState() {
        val renewals = AtomicInteger(0)
        val renewedUrl = "https://cdn.example.test/clip.mp4?sig=2".toHttpUrl()
        mountVideo(
            url = "https://cdn.example.test/clip.mp4?sig=1",
            cacheKey = "video:renew",
            description = "Renew clip",
            onRenewMediaAccess = {
                renewals.incrementAndGet()
                renewedUrl
            },
        )

        val player = playAndAwaitPlayer()

        clickThrough(tag("artifact_media_speed"), text("1.5x"))
        desc(string(MediaR.string.artifact_mute)).performClick()
        compose.runOnIdle {
            player.seekTo(3_000L)
            player.emitHttpError(403)
        }

        compose.waitUntil(5_000) { player.currentUriString == renewedUrl.toString() }
        compose.runOnIdle {
            assertEquals(1, renewals.get())
            assertEquals(3_000L, player.currentPosition)
            assertEquals(1.5f, player.playbackParameters.speed, 0f)
            assertEquals(0f, player.volume, 0f)
        }
    }

    @Test
    fun hourLongVideoKeepsItsFrameAndCountAt480dp() =
        assertStableVideoLayout(480.dp, 1f, 3_723_000L, "1:02:03")

    @Test
    fun shortVideoKeepsItsFrameAndCountAt480dp() =
        assertStableVideoLayout(480.dp, 1f, 154_000L, "2:34")

    @Test
    fun largeTextReservesTheThirdRowBeforePlay() =
        assertStableVideoLayout(320.dp, 2f, 3_723_000L, "1:02:03")

    @Test
    fun wideVideoKeepsItsSingleRowSliderAndCount() =
        assertStableVideoLayout(720.dp, 1f, 3_723_000L, "1:02:03")

    private fun assertStableVideoLayout(
        width: Dp,
        fontScale: Float,
        durationMs: Long,
        durationLabel: String,
    ) {
        players.autoReady = false
        val source = videoSource("https://cdn.example.test/clip.mp4", "video:counted")
        setMediaContent(fontScale = mutableStateOf(fontScale)) {
            OkouTheme(dark = false) {
                Box(Modifier.size(width, 640.dp)) {
                    ImageViewerGroup(
                        pager = rememberPagerState { 2 },
                        wide = false,
                        activeUnavailable = false,
                        toolbar = { _, _ -> },
                    ) { index, _, _, _, modifier, _ ->
                        if (index == 0) {
                            VideoViewerPage(
                                source = source,
                                description = "Clip",
                                modifier = modifier,
                                active = true,
                                paging = false,
                                autoPlay = false,
                            )
                        } else Box(modifier)
                    }
                }
            }
        }

        val frame = tag("artifact_preview_surface")
        val controls = tag("artifact_video_controls")
        val count = tag("artifact_preview_count").assertTextEquals("1 / 2")
        val slider = desc(string(MediaR.string.artifact_play_media))
        val initialFrame = frame.displayedBounds()
        val initialBar = controls.displayedBounds()
        val initialSlider = slider.displayedBounds()
        val initialCount = count.displayedBounds()
        assertEquals(width, initialBar.width)
        assertEquals(initialFrame.bottom, initialBar.top)
        assertEquals(8.dp, initialBar.top - initialCount.bottom)
        assertTrue(initialSlider.width >= 160.dp)
        fun assertUnchanged() {
            assertEquals(initialFrame, frame.displayedBounds())
            assertEquals(initialBar, controls.displayedBounds())
            assertEquals(initialSlider, slider.displayedBounds())
            assertEquals(initialCount, count.displayedBounds())
        }

        val player = playAndAwaitPlayer()
        waitTag("artifact_video_buffering")
        partialText(durationLabel).assertDoesNotExist()
        assertUnchanged()

        onIdle { player.emitReady(durationMs) }
        val time = awaitMatch(hasText(durationLabel, substring = true)).displayedBounds()
        assertUnchanged()
        val pause = desc(string(MediaR.string.artifact_pause))
        val speed = tag("artifact_media_speed")
        assertTouchTargetAtLeast48dp(pause)
        assertTouchTargetAtLeast48dp(speed)
        assertTouchTargetAtLeast48dp(tag("artifact_media_mute"))
        assertTrue(time.bottom <= initialBar.bottom && time.right <= initialBar.right)
        val pauseBounds = pause.bounds()
        if (width == 720.dp) {
            // Material expands the slider's horizontal semantics bounds for TalkBack.
            val sliderCenter = (initialSlider.left + initialSlider.right) / 2
            assertTrue(sliderCenter > pauseBounds.right && sliderCenter < time.left)
            assertEquals(
                "Expected a single row ($pauseBounds vs $initialSlider)",
                ((pauseBounds.top + pauseBounds.bottom) / 2).value,
                ((initialSlider.top + initialSlider.bottom) / 2).value,
                1f,
            )
        } else assertTrue(initialSlider.bottom <= pauseBounds.top)
        if (fontScale == 2f) assertTrue(time.top >= speed.bounds().bottom)
        else assertTrue(time.right <= speed.bounds().left)
    }

    @Test
    fun shortLandscapeUsesSingleRowAndNarrow200PercentReflowsWith48dpTargets() {
        val viewportWidth = mutableStateOf(720.dp)
        val viewportHeight = mutableStateOf(360.dp)
        val fontScale = mutableStateOf(1.0f)
        val showAudio = mutableStateOf(false)
        val audioItem = ArtifactItem("aud-narrow", "Long briefing", ArtifactKind.Video, null)
        val audioSource =
            artifactSource(audioItem, "https://cdn.example.test/briefing.mp3", video = false)
        players.defaultDurationMs = 3_723_000L
        mountVideo(
            url = "https://cdn.example.test/long.mp4",
            cacheKey = "video:adaptive",
            description = "Adaptive clip",
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            fontScale = fontScale,
            showAudio = showAudio,
            audioSource = audioSource,
        )

        val pauseLabel = string(MediaR.string.artifact_pause)
        val sliderLabel = string(MediaR.string.artifact_play_media)
        desc(string(MediaR.string.artifact_play)).clickAndExpect { waitDesc(pauseLabel, 5_000) }

        // Short landscape (720x360dp, 100%): single row with >= 160dp slider on the same row.
        val playLandscape = desc(pauseLabel).bounds()
        val sliderLandscape = desc(sliderLabel).bounds()
        val muteLandscape = tag("artifact_media_mute").bounds()
        val message = "Expected single-row slider >= 160dp in short landscape, got $sliderLandscape"
        assertTrue(message, sliderLandscape.width >= 160.dp)
        val reason =
            "Expected play and slider on same horizontal row ($playLandscape vs $sliderLandscape)"
        assertTrue(reason, abs((playLandscape.top - sliderLandscape.top).value) <= 12f)
        val diagnostic = "Expected mute on same horizontal row ($muteLandscape vs $sliderLandscape)"
        assertTrue(diagnostic, abs((muteLandscape.top - sliderLandscape.top).value) <= 12f)

        // Narrow phone at 200% font scale (320x640dp): reflowed with >= 48dp touch targets and
        // unclipped time inside the control bar.
        compose.runOnIdle {
            viewportWidth.value = 320.dp
            viewportHeight.value = 640.dp
            fontScale.value = 2.0f
        }
        waitExists(hasText("1:02:03", substring = true), 5_000)

        val controlsBounds = tag("artifact_video_controls").bounds()
        val sliderNarrow = desc(sliderLabel).bounds()
        val durationNarrow = partialText("1:02:03").bounds()
        val failureMessage = "Expected full-width slider >= 96dp, got $sliderNarrow"
        assertTrue(failureMessage, sliderNarrow.width >= 96.dp)
        assertTrue(
            "Expected duration inside controls ($durationNarrow vs $controlsBounds)",
            durationNarrow.bottom <= controlsBounds.bottom + 1.dp &&
                durationNarrow.right <= controlsBounds.right + 1.dp,
        )
        assertTouchTargetAtLeast48dp(desc(pauseLabel))
        assertTouchTargetAtLeast48dp(tag("artifact_media_speed"))
        assertTouchTargetAtLeast48dp(tag("artifact_media_mute"))

        // Narrow phone at 200% font scale also keeps standalone AudioArtifactPreview scrubbable.
        compose.runOnIdle { showAudio.value = true }
        desc(string(MediaR.string.artifact_play)).clickAndExpect { waitDesc(pauseLabel, 5_000) }
        val audioBounds = tag("artifact_audio_player").bounds()
        val audioSlider = desc(sliderLabel).bounds()
        val audioDuration = partialText("1:02:03").bounds()
        assertTrue("Expected scrubbable audio slider, got $audioSlider", audioSlider.width >= 96.dp)
        assertTrue(
            "Expected audio time inside player ($audioDuration vs $audioBounds)",
            audioDuration.bottom <= audioBounds.bottom + 1.dp &&
                audioDuration.right <= audioBounds.right + 1.dp,
        )
    }

    @Test
    fun speedMenuRestoresKeyboardFocusOnEscapeAndSelectionAndKeepsConstantWidth() =
        withTouchMode(false) {
            mountVideo(
                url = "https://cdn.example.test/keyboard.mp4",
                cacheKey = "video:keyboard",
                description = "Keyboard clip",
                inputMode = WorkspaceKeyboardInputModeManager,
            )

            val speedButton = tag("artifact_media_speed")
            val widthAt1x = speedButton.bounds().width
            speedButton.focus().assertIsFocused()

            // Escape closes the menu and restores focus to the speed trigger.
            speedButton.performClick()
            text("1x · Normal").assertDisplayedAndFocused().press(Key.Escape)
            waitGone(hasText("1x · Normal"), 5_000)
            speedButton.assertIsFocused()

            // Selecting a wider rate (1.25x) restores focus without shifting button width.
            clickThrough(speedButton, text("1.25x"))
            waitGone(hasText("1x · Normal"), 5_000)
            speedButton.assertIsFocused()
            assertEquals(widthAt1x, speedButton.bounds().width)
        }

    @Test
    fun videoSpeedMenuSelectionAndDismissalUseCurrentInputMode() =
        withTouchMode(false) {
            val mediaState = ArtifactPreviewMediaState()
            val source = videoSource("https://cdn.example.test/modes.mp4", "video:modes")
            var mode by mutableStateOf(InputMode.Keyboard)
            lateinit var focus: FocusManager
            setMediaContent(inputMode = testInputModeManager({ mode })) {
                focus = LocalFocusManager.current
                VideoViewerPage(
                    source = source,
                    description = "Mode clip",
                    modifier = Modifier.size(360.dp, 640.dp),
                    active = true,
                    paging = false,
                    autoPlay = false,
                    playerOpened = mediaState.opened,
                    playbackPosition = mediaState.position,
                    playbackSpeed = mediaState.speed,
                    muted = mediaState.muted,
                )
            }

            // Pre-play dismissal across all four open/return input-mode combinations.
            assertNull(players.current)
            for ((openMode, returnMode) in speedModeCombinations) {
                openSpeedMenu(focus, openMode) { mode = it }
                onIdle { mode = returnMode }
                dismissSpeedMenu(returnMode)
                desc(string(MediaR.string.artifact_playback_speed, "1x")).assertIsDisplayed()
                assertSpeedReturnFocus(returnMode) { mode = it }
            }

            // Pre-play speed selection across all four open/return input-mode combinations.
            val selections = listOf(1.25f to "1.25x", 1.5f to "1.5x", 0.75f to "0.75x", 2f to "2x")
            for ((modes, selection) in speedModeCombinations.zip(selections)) {
                val (openMode, returnMode) = modes
                val (targetSpeed, targetLabel) = selection
                openSpeedMenu(focus, openMode) { mode = it }
                onIdle { mode = returnMode }
                awaitLabel(targetLabel, 5_000).performClick()
                waitGone(hasTestTag("workspace_popup"), 5_000)
                assertEquals(targetSpeed, mediaState.speed.floatValue, 0f)
                desc(string(MediaR.string.artifact_playback_speed, targetLabel)).assertIsDisplayed()
                assertNull(players.current)
                assertSpeedReturnFocus(returnMode) { mode = it }
            }

            // Live playback preserves position and mute while applying return focus by mode.
            val player = playAndAwaitPlayer()
            onIdle {
                assertEquals(2f, player.playbackParameters.speed, 0f)
                player.seekTo(3_500L)
            }
            desc(string(MediaR.string.artifact_mute)).performClick()
            onIdle { assertEquals(0f, player.volume, 0f) }

            for ((modes, selection) in
                listOf(
                    (InputMode.Touch to InputMode.Keyboard) to (1.25f to "1.25x"),
                    (InputMode.Keyboard to InputMode.Touch) to (0.5f to "0.5x"),
                )) {
                val (openMode, returnMode) = modes
                val (targetSpeed, targetLabel) = selection
                openSpeedMenu(focus, openMode) { mode = it }
                onIdle { mode = returnMode }
                awaitLabel(targetLabel, 5_000).performClick()
                waitGone(hasTestTag("workspace_popup"), 5_000)
                onIdle {
                    assertEquals(targetSpeed, player.playbackParameters.speed, 0f)
                    assertEquals(3_500L, player.currentPosition)
                    assertEquals(0f, player.volume, 0f)
                }
                assertSpeedReturnFocus(returnMode) { mode = it }
            }
        }

    @Test
    fun audioSpeedMenuSelectionAndDismissalUseCurrentInputMode() =
        withTouchMode(false) {
            val mediaState = ArtifactPreviewMediaState()
            val source = audioSource("https://cdn.example.test/modes.mp3", "audio:modes")
            var mode by mutableStateOf(InputMode.Keyboard)
            lateinit var focus: FocusManager
            setMediaContent(inputMode = testInputModeManager({ mode })) {
                focus = LocalFocusManager.current
                Column(Modifier.size(360.dp, 640.dp).padding(horizontal = 20.dp)) {
                    AudioArtifactPreview(
                        source = source,
                        active = true,
                        playerOpened = mediaState.opened,
                        playbackPosition = mediaState.position,
                        onPlaybackFailure = {},
                        playbackSpeed = mediaState.speed,
                        muted = mediaState.muted,
                    )
                }
            }

            val player = playAndAwaitPlayer()
            onIdle { player.seekTo(4_200L) }
            desc(string(MediaR.string.artifact_mute)).performClick()
            onIdle { assertEquals(0f, player.volume, 0f) }

            for ((openMode, returnMode) in speedModeCombinations) {
                openSpeedMenu(focus, openMode) { mode = it }
                onIdle { mode = returnMode }
                dismissSpeedMenu(returnMode)
                onIdle {
                    assertEquals(1f, player.playbackParameters.speed, 0f)
                    assertEquals(4_200L, player.currentPosition)
                    assertEquals(0f, player.volume, 0f)
                }
                assertSpeedReturnFocus(returnMode) { mode = it }
            }

            val selections = listOf(1.25f to "1.25x", 1.5f to "1.5x", 0.75f to "0.75x", 2f to "2x")
            for ((modes, selection) in speedModeCombinations.zip(selections)) {
                val (openMode, returnMode) = modes
                val (targetSpeed, targetLabel) = selection
                openSpeedMenu(focus, openMode) { mode = it }
                onIdle { mode = returnMode }
                awaitLabel(targetLabel, 5_000).performClick()
                waitGone(hasTestTag("workspace_popup"), 5_000)
                onIdle {
                    assertEquals(targetSpeed, player.playbackParameters.speed, 0f)
                    assertEquals(4_200L, player.currentPosition)
                    assertEquals(0f, player.volume, 0f)
                }
                desc(string(MediaR.string.artifact_playback_speed, targetLabel)).assertIsDisplayed()
                assertSpeedReturnFocus(returnMode) { mode = it }
            }
        }

    @Test
    fun touchSpeedMenuPreservesExternalEditorFocusAndSelection() =
        withTouchMode(false) {
            val mediaState = ArtifactPreviewMediaState()
            val source = audioSource("https://cdn.example.test/editor.mp3", "audio:editor")
            var mode by mutableStateOf(InputMode.Touch)
            setMediaContent(inputMode = testInputModeManager({ mode })) {
                OkouTheme(dark = false) {
                    val draftState = rememberTextFieldState("Draft note")
                    Column(Modifier.size(360.dp, 640.dp).padding(horizontal = 20.dp)) {
                        AudioArtifactPreview(
                            source = source,
                            active = true,
                            playerOpened = mediaState.opened,
                            playbackPosition = mediaState.position,
                            onPlaybackFailure = {},
                            playbackSpeed = mediaState.speed,
                            muted = mediaState.muted,
                        )
                        OkouOutlinedTextField(
                            state = draftState,
                            label = "Draft",
                            modifier = Modifier.fillMaxWidth().testTag("external_editor"),
                        )
                    }
                }
            }

            val speedButton = tag("artifact_media_speed")
            val editor = tag("external_editor")
            editor.performClick().assertIsFocused()
            editor.performTextInputSelection(TextRange(2, 7))
            assertEquals(TextRange(2, 7), editor.selectionRange())

            val selectionPopups = onIdle { testPopupWindows().toSet() }
            speedButton.performClick()
            waitTag("workspace_popup", 5_000)
            dismissSpeedMenu(InputMode.Touch, selectionPopups)
            speedButton.assertIsNotFocused()
            editor.assertIsFocused()
            assertEquals(TextRange(2, 7), editor.selectionRange())

            speedButton.performClick()
            waitTag("workspace_popup", 5_000)
            awaitLabel("1.5x", 5_000).performClick()
            waitGone(hasTestTag("workspace_popup"), 5_000)
            assertEquals(1.5f, mediaState.speed.floatValue, 0f)
            speedButton.assertIsNotFocused()
            editor.assertIsFocused()
            assertEquals(TextRange(2, 7), editor.selectionRange())

            onIdle { mode = InputMode.Keyboard }
            compose.waitForIdle()
            speedButton.assertIsNotFocused()
            editor.assertIsFocused()
        }

    @Test
    fun deactivatingOrReplacingPreviewWithSpeedMenuOpenClearsPendingReturnFocus() =
        withTouchMode(false) {
            var active by mutableStateOf(true)
            var paging by mutableStateOf(false)
            var interactive by mutableStateOf(true)
            var source by
                mutableStateOf(videoSource("https://cdn.example.test/first.mp4", "video:first"))
            val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
            setMediaContent(inputMode = WorkspaceKeyboardInputModeManager, lifecycle = lifecycle) {
                Column(Modifier.size(360.dp, 640.dp)) {
                    Button(onClick = {}, modifier = Modifier.testTag("sibling_control")) {
                        Text("Sibling")
                    }
                    CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                        VideoViewerPage(
                            source = source,
                            description = "Clip",
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            active = active,
                            paging = paging,
                            autoPlay = false,
                        )
                    }
                }
            }

            val speedButton = tag("artifact_media_speed")
            val sibling = tag("sibling_control")

            // Preview deactivated while menu is open does not replay focus on reactivation.
            speedButton.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            waitTag("workspace_popup", 5_000)
            onIdle { active = false }
            waitGone(hasTestTag("workspace_popup"), 5_000)
            sibling.focus(assertSuccess = false).assertIsFocused()
            onIdle { active = true }
            compose.waitForIdle()
            tag("workspace_popup").assertDoesNotExist()
            speedButton.assertIsNotFocused()
            sibling.assertIsFocused()

            // Paging started while menu is open clears pending return focus.
            speedButton.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            waitTag("workspace_popup", 5_000)
            onIdle { paging = true }
            waitGone(hasTestTag("workspace_popup"), 5_000)
            sibling.focus(assertSuccess = false).assertIsFocused()
            onIdle { paging = false }
            compose.waitForIdle()
            tag("workspace_popup").assertDoesNotExist()
            speedButton.assertIsNotFocused()
            sibling.assertIsFocused()

            // Host destination losing interactivity while menu is open clears pending return.
            speedButton.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            waitTag("workspace_popup", 5_000)
            onIdle { interactive = false }
            waitGone(hasTestTag("workspace_popup"), 5_000)
            sibling.focus(assertSuccess = false).assertIsFocused()
            onIdle { interactive = true }
            compose.waitForIdle()
            tag("workspace_popup").assertDoesNotExist()
            speedButton.assertIsNotFocused()
            sibling.assertIsFocused()

            // Replacing the preview source in place closes the menu without focusing the new bar.
            speedButton.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            waitTag("workspace_popup", 5_000)
            onIdle { source = videoSource("https://cdn.example.test/second.mp4", "video:second") }
            waitGone(hasTestTag("workspace_popup"), 5_000)
            compose.waitForIdle()
            speedButton.assertIsNotFocused()

            // Clicking while STARTED does not open the menu or schedule focus return on resume.
            sibling.focus(assertSuccess = false).assertIsFocused()
            onIdle { lifecycle.currentState = Lifecycle.State.STARTED }
            compose.waitForIdle()
            speedButton.performClick()
            compose.waitForIdle()
            tag("workspace_popup").assertDoesNotExist()
            onIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
            compose.waitForIdle()
            tag("workspace_popup").assertDoesNotExist()
            speedButton.assertIsNotFocused()
            sibling.assertIsFocused()
        }

    private val speedModeCombinations =
        listOf(
            InputMode.Keyboard to InputMode.Keyboard,
            InputMode.Keyboard to InputMode.Touch,
            InputMode.Touch to InputMode.Keyboard,
            InputMode.Touch to InputMode.Touch,
        )

    private fun openSpeedMenu(
        focus: FocusManager,
        openMode: InputMode,
        setMode: (InputMode) -> Unit,
    ) {
        val speedButton = tag("artifact_media_speed")
        onIdle {
            focus.clearFocus(force = true)
            setMode(openMode)
        }
        if (openMode == InputMode.Keyboard) {
            speedButton.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        } else {
            speedButton.assertIsNotFocused().performClick()
        }
        waitTag("workspace_popup", 5_000)
    }

    private fun dismissSpeedMenu(returnMode: InputMode, existingWindows: Set<View> = emptySet()) {
        onIdle {
            val window = (testPopupWindows() - existingWindows).single()
            if (returnMode == InputMode.Keyboard) {
                for (action in listOf(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.ACTION_UP)) {
                    val event = AndroidKeyEvent(action, AndroidKeyEvent.KEYCODE_BACK)
                    assertTrue(window.dispatchKeyEvent(event))
                }
            } else {
                val outside = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
                try {
                    assertTrue(window.dispatchTouchEvent(outside))
                } finally {
                    outside.recycle()
                }
            }
        }
        waitGone(hasTestTag("workspace_popup"), 5_000)
    }

    private fun assertSpeedReturnFocus(returnMode: InputMode, setMode: (InputMode) -> Unit) {
        val speedButton = tag("artifact_media_speed")
        if (returnMode == InputMode.Keyboard) {
            waitExists(hasTestTag("artifact_media_speed") and isFocused(), 5_000)
        } else {
            compose.waitForIdle()
            speedButton.assertIsDisplayed().assertIsNotFocused()
            onIdle { setMode(InputMode.Keyboard) }
            speedButton.assertIsNotFocused()
        }
    }

    private fun playAndAwaitPlayer(): FakeMediaPlayer {
        desc(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) { players.current != null }
        return checkNotNull(players.current)
    }

    private fun stagedFile() = app.cacheDir.resolve("staged").apply { writeBytes(ByteArray(128)) }

    private fun openStagedVideo(stream: MediaStream?): FakeMediaPlayer {
        val source = MediaVideoSource(stream, localFileState = LocalFileState.Ready(stagedFile()))
        setMediaContent {
            VideoViewerPage(
                source = source,
                description = "Clip",
                modifier = Modifier.fillMaxSize(),
                active = true,
                paging = false,
                autoPlay = true,
            )
        }
        return compose.runOnIdle { checkNotNull(players.current) }
    }

    private fun stagedAudio() =
        audioSource("https://cdn.example.test/briefing.mp3", "audio:briefing")
            .copy(localFile = stagedFile())

    private fun playStagedAudio(
        source: State<MediaAudioSource> = mutableStateOf(stagedAudio()),
        paging: State<Boolean> = mutableStateOf(false),
        lifecycle: TestLifecycleOwner? = null,
    ): FakeMediaPlayer {
        val media = ArtifactPreviewMediaState()
        setMediaContent(lifecycle = lifecycle) {
            AudioArtifactPreview(
                source = source.value,
                active = true,
                paging = paging.value,
                playerOpened = media.opened,
                playbackPosition = media.position,
                onPlaybackFailure = { fail("Expected a remote stream") },
            )
        }
        return playAndAwaitPlayer()
    }

    private fun assertPausedStream(cacheKey: String = "audio:briefing") = compose.runOnIdle {
        val remote = checkNotNull(players.current)
        assertEquals(cacheKey, remote.currentCacheKey)
        assertFalse(remote.playWhenReady)
    }

    private fun artifactSource(item: ArtifactItem, url: String, video: Boolean) =
        ViewerMediaSource.Artifact(
            ArtifactPreviewState(
                item.id,
                item,
                content = ArtifactContent.Media(url.toHttpUrl(), video),
            ),
            model = null,
        )

    private fun audioSource(url: String, cacheKey: String) =
        MediaAudioSource(MediaStream(url = url.toHttpUrl(), video = false, cacheKey = cacheKey))

    private fun videoSource(
        url: String,
        cacheKey: String,
        onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
    ) =
        MediaVideoSource(
            stream = MediaStream(url = url.toHttpUrl(), video = true, cacheKey = cacheKey),
            onRenewMediaAccess = onRenewMediaAccess,
        )

    private fun mountVideo(
        url: String,
        cacheKey: String,
        description: String,
        onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
        viewportWidth: State<Dp>? = null,
        viewportHeight: State<Dp>? = null,
        fontScale: State<Float>? = null,
        inputMode: InputModeManager? = null,
        showAudio: State<Boolean>? = null,
        audioSource: ViewerMediaSource? = null,
    ) {
        val mediaState = ArtifactPreviewMediaState()
        val source = videoSource(url, cacheKey, onRenewMediaAccess)
        setMediaContent(fontScale, inputMode) {
            val container =
                Modifier.size(
                    viewportWidth?.value ?: 360.dp,
                    viewportHeight?.value ?: 640.dp,
                )
            Box(container) {
                if (showAudio?.value == true && audioSource != null)
                    Column(container.padding(horizontal = 20.dp)) {
                        AudioArtifactPreview(
                            source = audioSource,
                            active = true,
                            playerOpened = remember { mutableStateOf(false) },
                            playbackPosition = remember { mutableLongStateOf(0L) },
                            onPlaybackFailure = {},
                        )
                    }
                else
                    VideoViewerPage(
                        source = source,
                        description = description,
                        modifier = Modifier.fillMaxSize(),
                        active = true,
                        paging = false,
                        autoPlay = false,
                        playerOpened = mediaState.opened,
                        playbackPosition = mediaState.position,
                        playbackSpeed = mediaState.speed,
                        muted = mediaState.muted,
                    )
            }
        }
    }

    private fun setMediaContent(
        fontScale: State<Float>? = null,
        inputMode: InputModeManager? = null,
        lifecycle: TestLifecycleOwner? = null,
        content: @Composable () -> Unit,
    ) {
        app.mediaPlayerFactory = players.factory()
        compose.setContent {
            val owner = lifecycle ?: remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
            val baseDensity = LocalDensity.current
            val providers = buildList {
                add(LocalLifecycleOwner provides owner)
                if (fontScale != null)
                    add(
                        LocalDensity provides
                            Density(baseDensity.density, fontScale = fontScale.value),
                    )
                if (inputMode != null) add(LocalInputModeManager provides inputMode)
            }
            CompositionLocalProvider(*providers.toTypedArray()) {
                MaterialTheme { content() }
            }
        }
    }

    private fun assertTouchTargetAtLeast48dp(node: SemanticsNodeInteraction) {
        val touch = node.fetchSemanticsNode().touchBoundsInRoot
        val minWidth = with(compose.density) { touch.width.toDp() }
        val minHeight = with(compose.density) { touch.height.toDp() }
        val diagnostic = "Expected touch target >= 48dp, got ${minWidth}x$minHeight"
        assertTrue(diagnostic, minWidth >= 48.dp && minHeight >= 48.dp)
    }

    private fun string(resId: Int, vararg args: Any): String = app.getString(resId, *args)
}
