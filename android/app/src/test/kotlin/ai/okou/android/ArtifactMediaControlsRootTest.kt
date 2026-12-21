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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w800dp-h800dp", application = TestOkouApplication::class)
class ArtifactMediaControlsRootTest {
    @get:Rule val compose = createComposeRule()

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
        compose.onNodeWithTag("artifact_media_speed").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("artifact_media_mute").assertIsDisplayed().assertIsEnabled()

        compose.onNodeWithTag("artifact_media_speed").performClick()
        compose.onNodeWithText("1x · Normal").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithText("1.5x").performClick()
        compose.onNodeWithTag("artifact_media_speed").assertIsNotFocused()
        compose.onNodeWithContentDescription(string(MediaR.string.artifact_mute)).performClick()
        compose
            .onNodeWithContentDescription(string(MediaR.string.artifact_unmute))
            .assertIsDisplayed()
        assertNull(players.current)

        compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) { players.current != null }
        val mounted = checkNotNull(players.current)
        compose.runOnIdle {
            assertEquals(1.5f, mounted.playbackParameters.speed, 0f)
            assertEquals(1f, mounted.playbackParameters.pitch, 0f)
            assertEquals(0f, mounted.volume, 0f)
        }

        // Live toggle unmutes and updates playback speed on the mounted ExoPlayer.
        compose.onNodeWithContentDescription(string(MediaR.string.artifact_unmute)).performClick()
        compose.onNodeWithTag("artifact_media_speed").performClick()
        compose.onNodeWithText("2x").performClick()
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
        val audioSource =
            MediaAudioSource(
                stream =
                    MediaStream(
                        url = "https://cdn.example.test/briefing.mp3".toHttpUrl(),
                        video = false,
                        cacheKey = "audio:briefing",
                    ),
                localFile = null,
                onRenewMediaAccess = null,
            )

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

        compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) { players.current != null }
        val player = checkNotNull(players.current)

        compose.onNodeWithTag("artifact_media_speed").performClick()
        compose.onNodeWithText("0.75x").performClick()
        compose.onNodeWithContentDescription(string(MediaR.string.artifact_mute)).performClick()

        compose.runOnIdle {
            assertEquals(0.75f, player.playbackParameters.speed, 0f)
            assertEquals(1f, player.playbackParameters.pitch, 0f)
            assertEquals(0f, player.volume, 0f)
        }
        compose
            .onNodeWithContentDescription(string(MediaR.string.artifact_playback_speed, "0.75x"))
            .assertIsDisplayed()
        compose
            .onNodeWithContentDescription(string(MediaR.string.artifact_unmute))
            .assertIsDisplayed()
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
        compose.onNodeWithTag("artifact_media_mute").assertIsEnabled()
        compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) { players.current != null }

        compose
            .onNodeWithContentDescription(string(MediaR.string.artifact_no_audio_track))
            .assertIsDisplayed()
            .assertIsNotEnabled()
        compose.onNodeWithTag("artifact_media_speed").assertIsEnabled()

        // Mid-playback rebuffering keeps the resolved no-audio-track state disabled without
        // flickering back to an enabled Mute button.
        compose.runOnIdle { checkNotNull(players.current).emitBuffering() }
        compose
            .onNodeWithContentDescription(string(MediaR.string.artifact_no_audio_track))
            .assertIsDisplayed()
            .assertIsNotEnabled()
        compose.runOnIdle { checkNotNull(players.current).emitReady() }
        compose
            .onNodeWithContentDescription(string(MediaR.string.artifact_no_audio_track))
            .assertIsDisplayed()
            .assertIsNotEnabled()
    }

    @Test
    fun mixedPagerPreservesSpeedAndMutePerItemAcrossPlayerRecreationWithoutCrossItemLeak() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val videoState = ArtifactPreviewMediaState()
        val audioState = ArtifactPreviewMediaState()
        val videoSource = videoSource("https://cdn.example.test/clip.mp4", "video:clip")
        val audioSource =
            MediaAudioSource(
                stream =
                    MediaStream(
                        url = "https://cdn.example.test/recap.mp3".toHttpUrl(),
                        video = false,
                        cacheKey = "audio:recap",
                    ),
                localFile = null,
                onRenewMediaAccess = null,
            )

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
        compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) { players.current != null }
        val firstVideoPlayer = checkNotNull(players.current)
        compose.onNodeWithTag("artifact_media_speed").performClick()
        compose.onNodeWithText("1.25x").performClick()
        compose.onNodeWithContentDescription(string(MediaR.string.artifact_mute)).performClick()
        compose.runOnIdle { firstVideoPlayer.seekTo(4_000L) }

        compose.onNodeWithTag("artifact_preview_surface").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { firstVideoPlayer.released }

        // Audio page starts at 1x and unmuted (no cross-item mute leak).
        compose.waitUntil(5_000) {
            compose
                .onAllNodes(hasContentDescription(string(MediaR.string.artifact_mute)))
                .fetchSemanticsNodes()
                .size == 1
        }
        compose
            .onNodeWithContentDescription(string(MediaR.string.artifact_playback_speed, "1x"))
            .assertIsDisplayed()

        // Swipe back to video: a recreated ExoPlayer restores 1.25x, muted, and saved position.
        compose.onNodeWithTag("test_audio_swipe_area").performTouchInput { swipeRight() }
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

        compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) { players.current != null }
        val player = checkNotNull(players.current)

        compose.onNodeWithTag("artifact_media_speed").performClick()
        compose.onNodeWithText("1.5x").performClick()
        compose.onNodeWithContentDescription(string(MediaR.string.artifact_mute)).performClick()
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

        compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) {
            compose
                .onAllNodes(hasContentDescription(string(MediaR.string.artifact_pause)))
                .fetchSemanticsNodes()
                .size == 1
        }

        // Short landscape (720x360dp, 100%): single row with >= 160dp slider on the same row.
        val playLandscape =
            compose
                .onNodeWithContentDescription(string(MediaR.string.artifact_pause))
                .getUnclippedBoundsInRoot()
        val sliderLandscape =
            compose
                .onNodeWithContentDescription(string(MediaR.string.artifact_play_media))
                .getUnclippedBoundsInRoot()
        val muteLandscape = compose.onNodeWithTag("artifact_media_mute").getUnclippedBoundsInRoot()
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
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("1:02:03", substring = true)).fetchSemanticsNodes().size == 1
        }

        val controlsBounds =
            compose.onNodeWithTag("artifact_video_controls").getUnclippedBoundsInRoot()
        val sliderNarrow =
            compose
                .onNodeWithContentDescription(string(MediaR.string.artifact_play_media))
                .getUnclippedBoundsInRoot()
        val durationNarrow =
            compose.onNodeWithText("1:02:03", substring = true).getUnclippedBoundsInRoot()
        val pauseTouch =
            compose
                .onNodeWithContentDescription(string(MediaR.string.artifact_pause))
                .fetchSemanticsNode()
                .touchBoundsInRoot
        val speedTouch =
            compose.onNodeWithTag("artifact_media_speed").fetchSemanticsNode().touchBoundsInRoot
        val muteTouch =
            compose.onNodeWithTag("artifact_media_mute").fetchSemanticsNode().touchBoundsInRoot
        assertTrue(
            "Expected full-width slider >= 96dp, got $sliderNarrow",
            sliderNarrow.width >= 96.dp,
        )
        assertTrue(
            "Expected duration inside controls ($durationNarrow vs $controlsBounds)",
            durationNarrow.bottom <= controlsBounds.bottom + 1.dp &&
                durationNarrow.right <= controlsBounds.right + 1.dp,
        )
        assertTouchTargetAtLeast48dp(pauseTouch.width, pauseTouch.height)
        assertTouchTargetAtLeast48dp(speedTouch.width, speedTouch.height)
        assertTouchTargetAtLeast48dp(muteTouch.width, muteTouch.height)

        // Narrow phone at 200% font scale also keeps standalone AudioArtifactPreview scrubbable.
        compose.runOnIdle { showAudio.value = true }
        compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) {
            compose
                .onAllNodes(hasContentDescription(string(MediaR.string.artifact_pause)))
                .fetchSemanticsNodes()
                .size == 1
        }
        val audioBounds = compose.onNodeWithTag("artifact_audio_player").getUnclippedBoundsInRoot()
        val audioSlider =
            compose
                .onNodeWithContentDescription(string(MediaR.string.artifact_play_media))
                .getUnclippedBoundsInRoot()
        val audioDuration =
            compose.onNodeWithText("1:02:03", substring = true).getUnclippedBoundsInRoot()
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

            val speedButton = compose.onNodeWithTag("artifact_media_speed")
            val widthAt1x = speedButton.getUnclippedBoundsInRoot().width
            speedButton.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            speedButton.assertIsFocused()

            // Escape closes the menu and restores focus to the speed trigger.
            speedButton.performClick()
            compose.onNodeWithText("1x · Normal").assertIsDisplayed().assertIsFocused()
            compose.onNodeWithText("1x · Normal").performKeyInput { pressKey(Key.Escape) }
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("1x · Normal")).fetchSemanticsNodes().isEmpty()
            }
            speedButton.assertIsFocused()

            // Selecting a wider rate (1.25x) restores focus without shifting button width.
            speedButton.performClick()
            compose.onNodeWithText("1.25x").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("1x · Normal")).fetchSemanticsNodes().isEmpty()
            }
            speedButton.assertIsFocused()
            assertEquals(widthAt1x, speedButton.getUnclippedBoundsInRoot().width)
        }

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

    private fun assertTouchTargetAtLeast48dp(widthPx: Float, heightPx: Float) {
        val minWidth: Dp
        val minHeight: Dp
        with(compose.density) {
            minWidth = widthPx.toDp()
            minHeight = heightPx.toDp()
        }
        assertTrue(
            "Expected touch target >= 48dp, got ${minWidth}x$minHeight",
            minWidth >= 48.dp && minHeight >= 48.dp,
        )
    }

    private fun string(resId: Int, vararg args: Any): String = app.getString(resId, *args)
}
