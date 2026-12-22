package ai.okou.android

import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewMediaState
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.AudioArtifactPreview
import ai.okou.android.artifacts.MediaAudioSource
import ai.okou.android.artifacts.MediaStream
import ai.okou.android.artifacts.MediaVideoSource
import ai.okou.android.artifacts.VideoViewerPage
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.core.media.R as MediaR
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w800dp-h800dp", application = TestOkouApplication::class)
internal class ArtifactMediaControlsRootTest : ComposeRuleFixture {
    @get:Rule override val compose = createComposeRule()

    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        app.mediaPlayerFactory = null
    }

    @Test
    fun prePlaySpeedAndMuteSelectionsApplyImmediatelyOnFirstPlay() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val mediaState = ArtifactPreviewMediaState()
        val item = ArtifactItem("vid-pre", "Demo", ArtifactKind.Video, null)
        val source =
            ViewerMediaSource.Artifact(
                ArtifactPreviewState(
                    item.id,
                    item,
                    content =
                        ArtifactContent.Media(
                            "https://cdn.example.test/demo.mp4".toHttpUrl(),
                            true,
                        ),
                ),
                model = null,
            )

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
        val speed = tag("artifact_media_speed").assertIsDisplayed().assertIsEnabled()
        tag("artifact_media_mute").assertIsDisplayed().assertIsEnabled()

        speed.performClick()
        text("1x · Normal").assertIsDisplayed().assertIsSelected()
        text("1.5x").performClick()
        speed.assertIsNotFocused()
        desc(string(MediaR.string.artifact_mute)).performClick()
        desc(string(MediaR.string.artifact_unmute)).assertIsDisplayed()
        assertNull(players.current)

        val mounted = playAndAwaitPlayer(players)
        compose.runOnIdle {
            assertEquals(1.5f, mounted.playbackParameters.speed, 0f)
            assertEquals(1f, mounted.playbackParameters.pitch, 0f)
            assertEquals(0f, mounted.volume, 0f)
        }

        // Live toggle unmutes and updates playback speed on the mounted ExoPlayer.
        desc(string(MediaR.string.artifact_unmute)).performClick()
        speed.performClick()
        text("2x").performClick()
        compose.runOnIdle {
            assertEquals(1f, mounted.volume, 0f)
            assertEquals(2f, mounted.playbackParameters.speed, 0f)
            assertEquals(1f, mounted.playbackParameters.pitch, 0f)
        }
    }

    @Test
    fun audioPreviewSupportsSpeedMenuAndPlayerMute() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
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

        val player = playAndAwaitPlayer(players)

        tag("artifact_media_speed").performClick()
        text("0.75x").performClick()
        desc(string(MediaR.string.artifact_mute)).performClick()

        compose.runOnIdle {
            assertEquals(0.75f, player.playbackParameters.speed, 0f)
            assertEquals(1f, player.playbackParameters.pitch, 0f)
            assertEquals(0f, player.volume, 0f)
        }
        assertDisplayed(
            desc(string(MediaR.string.artifact_playback_speed, "0.75x")),
            desc(string(MediaR.string.artifact_unmute)),
        )
    }

    @Test
    fun audioBarStopsWithThePlayerAndRestoresItsPositionWithoutReplaying() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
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
        val player = playAndAwaitPlayer(players)
        compose.runOnIdle { player.seekTo(3_750L) }
        text("00:03 / 00:12").assertIsDisplayed()
        compose.runOnIdle { interactive.value = false }
        compose.runOnIdle {
            assertTrue(player.released)
            assertEquals(0, players.activeCount)
            assertEquals(3_750L, media.position.longValue)
        }
        tag("artifact_media_speed").assertDoesNotExist()
        tag("artifact_media_mute").assertDoesNotExist()
        compose.onNodeWithText("00:03 / 00:12", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("artifact_media_mute", useUnmergedTree = true).assertIsEnabled()
        compose.runOnIdle { interactive.value = true }
        desc(string(MediaR.string.artifact_play)).assertIsEnabled()
        text("00:03 / 00:12").assertIsDisplayed()
        compose.runOnIdle { assertFalse(checkNotNull(players.current).playWhenReady) }
    }

    @Test
    fun pagingBlocksSeekingAndMuteWithoutDimmingControls() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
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
        val player = playAndAwaitPlayer(players)
        compose.runOnIdle { player.seekTo(3_750L) }
        val sliderLabel = string(MediaR.string.artifact_play_media)
        desc(sliderLabel).assertIsEnabled()
        compose.runOnIdle { paging.value = true }
        desc(sliderLabel).assertDoesNotExist()
        tag("artifact_media_mute").assertDoesNotExist()
        compose
            .onNodeWithTag("artifact_media_mute", useUnmergedTree = true)
            .assertIsEnabled()
            .performTouchInput { click() }
        compose
            .onNodeWithContentDescription(sliderLabel, useUnmergedTree = true)
            .performTouchInput { click() }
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
        val players =
            mountVideo(
                url = "https://cdn.example.test/silent-loop.mp4",
                cacheKey = "video:silent",
                description = "Silent loop",
                players = FakeMediaPlayerRegistry(hasAudioTrack = false),
            )

        // Before tracks resolve, mute is enabled; after Play resolves no audio track, it disables.
        tag("artifact_media_mute").assertIsEnabled()
        val player = playAndAwaitPlayer(players)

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
        val players = FakeMediaPlayerRegistry(autoReady = false, hasAudioTrack = false)
        app.mediaPlayerFactory = players.factory()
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
        val player = playAndAwaitPlayer(players)
        val mute = desc(string(MediaR.string.artifact_mute))
        mute.assertIsEnabled()
        compose.runOnIdle { paging.value = true }
        mute.assertDoesNotExist()
        compose.runOnIdle { player.emitReady() }
        compose.onNodeWithTag("artifact_media_mute", useUnmergedTree = true).assertIsNotEnabled()

        compose.runOnIdle { paging.value = false }
        desc(string(MediaR.string.artifact_no_audio_track)).assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { active.value = false }
        val button = compose.onNodeWithTag("artifact_media_mute", useUnmergedTree = true)
        button.assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(player.released)
            source.value = videoSource("https://cdn.example.test/new.mp4", "video:new")
        }
        button.assertIsEnabled()
    }

    @Test
    fun mixedPagerPreservesSpeedAndMutePerItemAcrossPlayerRecreationWithoutCrossItemLeak() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val videoState = ArtifactPreviewMediaState()
        val audioState = ArtifactPreviewMediaState()
        val videoSource = videoSource("https://cdn.example.test/clip.mp4", "video:clip")
        val audioSource = audioSource("https://cdn.example.test/recap.mp3", "audio:recap")

        setMediaContent {
            val pager = rememberPagerState(initialPage = 0, pageCount = { 2 })
            HorizontalPager(state = pager, modifier = Modifier.size(360.dp, 640.dp)) { page ->
                if (page == 0) {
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
                } else {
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
        }

        // Play video, set 1.25x and muted, then swipe to audio page.
        val firstVideoPlayer = playAndAwaitPlayer(players)
        tag("artifact_media_speed").performClick()
        text("1.25x").performClick()
        desc(string(MediaR.string.artifact_mute)).performClick()
        compose.runOnIdle { firstVideoPlayer.seekTo(4_000L) }

        tag("artifact_preview_surface").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { firstVideoPlayer.released }

        // Audio page starts at 1x and unmuted (no cross-item mute leak).
        waitDesc(string(MediaR.string.artifact_mute), 5_000)
        desc(string(MediaR.string.artifact_playback_speed, "1x")).assertIsDisplayed()

        // Swipe back to video: a recreated ExoPlayer restores 1.25x, muted, and saved position.
        tag("test_audio_swipe_area").performTouchInput { swipeRight() }
        compose.waitUntil(5_000) {
            players.current != null && players.current !== firstVideoPlayer
        }
        val restoredVideoPlayer = checkNotNull(players.current)
        compose.runOnIdle {
            assertEquals(1.25f, restoredVideoPlayer.playbackParameters.speed, 0f)
            assertEquals(0f, restoredVideoPlayer.volume, 0f)
            assertEquals(4_000L, restoredVideoPlayer.currentPosition)
        }
    }

    @Test
    fun presignedUrlRenewalPreservesActiveSpeedAndMuteState() {
        val renewals = AtomicInteger(0)
        val renewedUrl = "https://cdn.example.test/clip.mp4?sig=2".toHttpUrl()
        val players =
            mountVideo(
                url = "https://cdn.example.test/clip.mp4?sig=1",
                cacheKey = "video:renew",
                description = "Renew clip",
                onRenewMediaAccess = {
                    renewals.incrementAndGet()
                    renewedUrl
                },
            )

        val player = playAndAwaitPlayer(players)

        tag("artifact_media_speed").performClick()
        text("1.5x").performClick()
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
    fun shortLandscapeUsesSingleRowAndNarrow200PercentReflowsWith48dpTargets() {
        val viewportWidth = mutableStateOf(720.dp)
        val viewportHeight = mutableStateOf(360.dp)
        val fontScale = mutableStateOf(1.0f)
        val showAudio = mutableStateOf(false)
        val audioItem = ArtifactItem("aud-narrow", "Long briefing", ArtifactKind.Video, null)
        val audioSource =
            ViewerMediaSource.Artifact(
                ArtifactPreviewState(
                    audioItem.id,
                    audioItem,
                    content =
                        ArtifactContent.Media(
                            "https://cdn.example.test/briefing.mp3".toHttpUrl(),
                            video = false,
                        ),
                ),
                model = null,
            )
        mountVideo(
            url = "https://cdn.example.test/long.mp4",
            cacheKey = "video:adaptive",
            description = "Adaptive clip",
            players = FakeMediaPlayerRegistry(defaultDurationMs = 3_723_000L),
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            fontScale = fontScale,
            showAudio = showAudio,
            audioSource = audioSource,
        )

        val pauseLabel = string(MediaR.string.artifact_pause)
        val sliderLabel = string(MediaR.string.artifact_play_media)
        desc(string(MediaR.string.artifact_play)).performClick()
        waitDesc(pauseLabel, 5_000)

        // Short landscape (720x360dp, 100%): single row with >= 160dp slider on the same row.
        val playLandscape = desc(pauseLabel).bounds()
        val sliderLandscape = desc(sliderLabel).bounds()
        val muteLandscape = tag("artifact_media_mute").bounds()
        assertTrue(
            "Expected single-row slider >= 160dp in short landscape, got $sliderLandscape",
            sliderLandscape.width >= 160.dp,
        )
        assertTrue(
            "Expected play and slider on same horizontal row ($playLandscape vs $sliderLandscape)",
            abs((playLandscape.top - sliderLandscape.top).value) <= 12f,
        )
        assertTrue(
            "Expected mute on same horizontal row ($muteLandscape vs $sliderLandscape)",
            abs((muteLandscape.top - sliderLandscape.top).value) <= 12f,
        )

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
        val durationNarrow = text("1:02:03", substring = true).bounds()
        assertTrue(
            "Expected full-width slider >= 96dp, got $sliderNarrow",
            sliderNarrow.width >= 96.dp,
        )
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
        desc(string(MediaR.string.artifact_play)).performClick()
        waitDesc(pauseLabel, 5_000)
        val audioBounds = tag("artifact_audio_player").bounds()
        val audioSlider = desc(sliderLabel).bounds()
        val audioDuration = text("1:02:03", substring = true).bounds()
        assertTrue(
            "Expected scrubbable audio slider, got $audioSlider",
            audioSlider.width >= 96.dp,
        )
        assertTrue(
            "Expected audio time inside player ($audioDuration vs $audioBounds)",
            audioDuration.bottom <= audioBounds.bottom + 1.dp &&
                audioDuration.right <= audioBounds.right + 1.dp,
        )
    }

    @Test
    fun speedMenuRestoresKeyboardFocusOnEscapeAndSelectionAndKeepsConstantWidth() =
        withTouchModeDisabled {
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
            text("1x · Normal").assertIsDisplayed().assertIsFocused().press(Key.Escape)
            waitGone(hasText("1x · Normal"), 5_000)
            speedButton.assertIsFocused()

            // Selecting a wider rate (1.25x) restores focus without shifting button width.
            speedButton.performClick()
            text("1.25x").performClick()
            waitGone(hasText("1x · Normal"), 5_000)
            speedButton.assertIsFocused()
            assertEquals(widthAt1x, speedButton.bounds().width)
        }

    private fun playAndAwaitPlayer(players: FakeMediaPlayerRegistry): FakeMediaPlayer {
        desc(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) { players.current != null }
        return checkNotNull(players.current)
    }

    private fun audioSource(url: String, cacheKey: String) =
        MediaAudioSource(
            stream = MediaStream(url = url.toHttpUrl(), video = false, cacheKey = cacheKey),
            localFile = null,
            onRenewMediaAccess = null,
        )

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
        players: FakeMediaPlayerRegistry = FakeMediaPlayerRegistry(),
        onRenewMediaAccess: (suspend () -> HttpUrl?)? = null,
        viewportWidth: State<Dp>? = null,
        viewportHeight: State<Dp>? = null,
        fontScale: State<Float>? = null,
        inputMode: InputModeManager? = null,
        showAudio: State<Boolean>? = null,
        audioSource: ViewerMediaSource? = null,
    ): FakeMediaPlayerRegistry {
        app.mediaPlayerFactory = players.factory()
        val mediaState = ArtifactPreviewMediaState()
        val source = videoSource(url, cacheKey, onRenewMediaAccess)
        compose.setContent {
            val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
            val baseDensity = LocalDensity.current
            val providers = buildList {
                add(LocalLifecycleOwner provides lifecycle)
                if (fontScale != null) {
                    add(
                        LocalDensity provides
                            Density(baseDensity.density, fontScale = fontScale.value),
                    )
                }
                if (inputMode != null) add(LocalInputModeManager provides inputMode)
            }
            CompositionLocalProvider(*providers.toTypedArray()) {
                MaterialTheme {
                    val container =
                        Modifier.size(
                            viewportWidth?.value ?: 360.dp,
                            viewportHeight?.value ?: 640.dp,
                        )
                    Box(container) {
                        if (showAudio?.value == true && audioSource != null) {
                            Column(container.padding(horizontal = 20.dp)) {
                                AudioArtifactPreview(
                                    source = audioSource,
                                    active = true,
                                    playerOpened = remember { mutableStateOf(false) },
                                    playbackPosition = remember { mutableLongStateOf(0L) },
                                    onPlaybackFailure = {},
                                )
                            }
                        } else {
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
            }
        }
        return players
    }

    private fun setMediaContent(content: @Composable () -> Unit) {
        compose.setContent {
            val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                MaterialTheme { content() }
            }
        }
    }

    private fun assertTouchTargetAtLeast48dp(node: SemanticsNodeInteraction) {
        val touch = node.fetchSemanticsNode().touchBoundsInRoot
        val minWidth = with(compose.density) { touch.width.toDp() }
        val minHeight = with(compose.density) { touch.height.toDp() }
        assertTrue(
            "Expected touch target >= 48dp, got ${minWidth}x$minHeight",
            minWidth >= 48.dp && minHeight >= 48.dp,
        )
    }

    private fun string(resId: Int, vararg args: Any): String = app.getString(resId, *args)
}
