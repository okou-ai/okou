package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.core.media.R as MediaR
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w800dp-h800dp")
internal class ArtifactStagedMediaPlaybackTest : ContentComposeFixture() {
    private val players = FakeMediaPlayerRegistry()
    private val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
    private val audioState = ArtifactPreviewMediaState()
    private var paging by mutableStateOf(false)
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        app.mediaPlayerFactory = null
    }

    @Test
    fun stagedAudioFailureRespectsPause() {
        val local = playStagedAudio()
        desc(app.getString(MediaR.string.artifact_pause)).performClick()
        compose.runOnIdle { local.emitGenericError() }
        assertPausedStream()
    }

    @Test
    fun pagingDuringStagedAudioFailureCancelsPlayback() {
        val local = playStagedAudio()
        compose.runOnIdle {
            local.emitGenericError()
            paging = true
        }
        compose.runOnIdle { paging = false }
        assertPausedStream()
    }

    @Test
    fun backgroundingDuringStagedAudioFailureCancelsPlaybackOnReturn() {
        val local = playStagedAudio()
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

    private fun setMediaContent(content: @Composable () -> Unit) {
        app.mediaPlayerFactory = players.factory()
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                MaterialTheme { content() }
            }
        }
    }

    private fun audioSource(url: String, cacheKey: String) =
        MediaAudioSource(MediaStream(url.toHttpUrl(), video = false, cacheKey = cacheKey))

    private fun stagedFile() = app.cacheDir.resolve("staged").apply { writeBytes(ByteArray(128)) }

    private fun stagedAudio() =
        audioSource("https://cdn.example.test/briefing.mp3", "audio:briefing")
            .copy(localFile = stagedFile())

    private fun playStagedAudio(
        source: State<MediaAudioSource> = mutableStateOf(stagedAudio()),
    ): FakeMediaPlayer {
        setMediaContent {
            AudioArtifactPreview(
                source = source.value,
                active = true,
                paging = paging,
                playerOpened = audioState.opened,
                playbackPosition = audioState.position,
                playbackSpeed = audioState.speed,
                muted = audioState.muted,
                onPlaybackFailure = { fail("Expected a remote stream") },
            )
        }
        desc(app.getString(MediaR.string.artifact_play)).performClick()
        return compose.runOnIdle { checkNotNull(players.current) }
    }

    private fun assertPausedStream(cacheKey: String = "audio:briefing") = compose.runOnIdle {
        val remote = checkNotNull(players.current)
        assertEquals(cacheKey, remote.currentCacheKey)
        assertFalse(remote.playWhenReady)
    }
}
