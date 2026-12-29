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
        mountVideo()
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
        tag("artifact_media_mute").assertIsEnabled()
        val player = playAndAwaitPlayer()
        val mute = desc(string(MediaR.string.artifact_mute))
        mute.assertIsEnabled()
        compose.runOnIdle { paging.value = true }
        mute.assertDoesNotExist()
        compose.runOnIdle { player.emitReady() }
        unmergedTag("artifact_media_mute").assertIsNotEnabled()

        compose.runOnIdle { paging.value = false }
        val noAudio = desc(string(MediaR.string.artifact_no_audio_track))
        noAudio.assertIsDisplayed().assertIsNotEnabled()
        tag("artifact_media_speed").assertIsEnabled()
        onIdle { player.emitBuffering() }
        noAudio.assertIsDisplayed().assertIsNotEnabled()
        onIdle { player.emitReady() }
        noAudio.assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { active.value = false }
        val button = unmergedTag("artifact_media_mute")
        button.assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(player.released)
            source.value = videoSource("https://cdn.example.test/new.mp4", "video:new")
        }
        button.assertIsEnabled()
    }

    @Test fun hourLongVideoKeepsItsFrameAndCountAt480dp() = assertStableVideoLayout(480.dp, 1f)

    @Test fun largeTextReservesTheThirdRowBeforePlay() = assertStableVideoLayout(320.dp, 2f)

    @Test fun wideVideoReflowsOnResizeWhilePlaying() = assertStableVideoLayout(720.dp, 1f)

    private fun assertStableVideoLayout(
        width: Dp,
        fontScale: Float,
    ) {
        players.autoReady = false
        val source = videoSource("https://cdn.example.test/clip.mp4", "video:counted")
        var narrow by mutableStateOf(false)
        val scale = mutableStateOf(fontScale)
        setMediaContent(fontScale = scale) {
            OkouTheme(dark = false) {
                val size =
                    if (narrow) Modifier.size(320.dp, 640.dp)
                    else Modifier.size(width, if (width == 720.dp) 360.dp else 640.dp)
                Box(size) {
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
        partialText("1:02:03").assertDoesNotExist()
        assertUnchanged()

        onIdle { player.emitReady(3_723_000L) }
        val time = awaitMatch(hasText("1:02:03", substring = true)).displayedBounds()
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
        if (width == 720.dp) {
            compose.runOnIdle {
                narrow = true
                scale.value = 2f
            }
            val resized = partialText("1:02:03").displayedBounds()
            assertTrue(resized.top >= speed.bounds().bottom)
            assertTrue(resized.right <= controls.bounds().right)
            assertTouchTargetAtLeast48dp(pause)
        }
    }

    @Test
    fun narrowAudioAtDoubleTextSizeKeepsTimeAndSliderVisible() {
        players.defaultDurationMs = 3_723_000L
        val audio = audioSource("https://cdn.example.test/briefing.mp3", "audio:long")
        setMediaContent(fontScale = mutableStateOf(2f)) {
            Column(Modifier.size(320.dp, 640.dp).padding(horizontal = 20.dp)) {
                TestAudio(audio)
            }
        }
        playAndAwaitPlayer()
        val bar = tag("artifact_audio_player").displayedBounds()
        val slider = desc(string(MediaR.string.artifact_play_media)).displayedBounds()
        val time = partialText("1:02:03").displayedBounds()
        assertTrue(slider.width >= 96.dp)
        assertTrue(time.bottom <= bar.bottom + 1.dp && time.right <= bar.right + 1.dp)
    }

    @Test
    fun speedMenuRestoresKeyboardFocusOnEscapeAndSelectionAndKeepsConstantWidth() =
        withTouchMode(false) {
            mountVideo(WorkspaceKeyboardInputModeManager)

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
            var mode by mutableStateOf(InputMode.Keyboard)
            val focus = mountVideo(testInputModeManager({ mode }))

            openSpeedMenu(focus, InputMode.Keyboard) { mode = it }
            onIdle { mode = InputMode.Touch }
            dismissSpeedMenu(InputMode.Touch)
            desc(string(MediaR.string.artifact_playback_speed, "1x")).assertIsDisplayed()
            assertSpeedReturnFocus(InputMode.Touch) { mode = it }

            openSpeedMenu(focus, InputMode.Touch) { mode = it }
            onIdle { mode = InputMode.Keyboard }
            awaitLabel("1.25x", 5_000).performClick()
            waitGone(hasTestTag("workspace_popup"), 5_000)
            desc(string(MediaR.string.artifact_playback_speed, "1.25x")).assertIsDisplayed()
            assertNull(players.current)
            assertSpeedReturnFocus(InputMode.Keyboard) { mode = it }
        }

    @Test
    fun audioSpeedMenuSelectionAndDismissalUseCurrentInputMode() =
        withTouchMode(false) {
            val source = audioSource("https://cdn.example.test/modes.mp3", "audio:modes")
            var mode by mutableStateOf(InputMode.Keyboard)
            lateinit var focus: FocusManager
            setMediaContent(inputMode = testInputModeManager({ mode })) {
                focus = LocalFocusManager.current
                Column(Modifier.size(360.dp, 640.dp).padding(horizontal = 20.dp)) {
                    TestAudio(source)
                }
            }

            val player = playAndAwaitPlayer()
            onIdle { player.seekTo(4_200L) }
            desc(string(MediaR.string.artifact_mute)).performClick()
            onIdle { assertEquals(0f, player.volume, 0f) }

            fun assertPlayback(speed: Float) = onIdle {
                assertEquals(speed, player.playbackParameters.speed, 0f)
                assertEquals(1f, player.playbackParameters.pitch, 0f)
                assertEquals(4_200L, player.currentPosition)
                assertEquals(0f, player.volume, 0f)
            }

            openSpeedMenu(focus, InputMode.Touch) { mode = it }
            onIdle { mode = InputMode.Keyboard }
            dismissSpeedMenu(InputMode.Keyboard)
            assertPlayback(1f)
            assertSpeedReturnFocus(InputMode.Keyboard) { mode = it }

            openSpeedMenu(focus, InputMode.Keyboard) { mode = it }
            onIdle { mode = InputMode.Touch }
            awaitLabel("0.75x", 5_000).performClick()
            waitGone(hasTestTag("workspace_popup"), 5_000)
            assertPlayback(0.75f)
            assertDisplayed(
                desc(string(MediaR.string.artifact_playback_speed, "0.75x")),
                desc(string(MediaR.string.artifact_unmute)),
            )
            assertSpeedReturnFocus(InputMode.Touch) { mode = it }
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
                        TestAudio(source, mediaState)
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

            fun openMenu() {
                speedButton.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
                waitTag("workspace_popup", 5_000)
            }

            fun checkInterruption(interrupt: (Boolean) -> Unit) {
                openMenu()
                onIdle { interrupt(true) }
                waitGone(hasTestTag("workspace_popup"), 5_000)
                sibling.focus(assertSuccess = false).assertIsFocused()
                onIdle { interrupt(false) }
                tag("workspace_popup").assertDoesNotExist()
                speedButton.assertIsNotFocused()
                sibling.assertIsFocused()
            }
            checkInterruption { active = !it }
            checkInterruption { paging = it }
            checkInterruption { interactive = !it }

            openMenu()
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

    @Composable
    private fun TestAudio(
        source: MediaAudioSource,
        media: ArtifactPreviewMediaState = remember { ArtifactPreviewMediaState() },
    ) {
        AudioArtifactPreview(
            source,
            active = true,
            playerOpened = media.opened,
            playbackPosition = media.position,
            onPlaybackFailure = {},
            playbackSpeed = media.speed,
            muted = media.muted,
        )
    }

    private fun audioSource(url: String, cacheKey: String) =
        MediaAudioSource(MediaStream(url = url.toHttpUrl(), video = false, cacheKey = cacheKey))

    private fun videoSource(
        url: String,
        cacheKey: String,
    ) =
        MediaVideoSource(
            stream = MediaStream(url = url.toHttpUrl(), video = true, cacheKey = cacheKey),
        )

    private fun mountVideo(inputMode: InputModeManager? = null): FocusManager {
        lateinit var focus: FocusManager
        val source = videoSource("https://cdn.example.test/demo.mp4", "video:demo")
        setMediaContent(inputMode = inputMode) {
            focus = LocalFocusManager.current
            VideoViewerPage(
                source = source,
                description = "Demo",
                modifier = Modifier.size(360.dp, 640.dp),
                active = true,
                paging = false,
                autoPlay = false,
            )
        }
        return focus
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
