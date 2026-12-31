package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.core.media.R as MediaR
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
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

    private fun playAndAwaitPlayer(): FakeMediaPlayer {
        desc(string(MediaR.string.artifact_play)).performClick()
        compose.waitUntil(5_000) { players.current != null }
        return checkNotNull(players.current)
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

    private fun string(resId: Int, vararg args: Any): String = app.getString(resId, *args)
}
