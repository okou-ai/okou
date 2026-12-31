package ai.okou.android.chat

import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.OkouTheme
import ai.okou.android.artifacts.MediaTestApplication
import ai.okou.android.core.media.R
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class VoiceTestApplication : MediaTestApplication() {
    val players = FakeMediaPlayerRegistry()

    override fun createMediaPlayer(context: Context, video: Boolean): Player =
        players.factory()(context, video)
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = VoiceTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class VoicePlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    private val first = "a"
    private val players
        get() = ApplicationProvider.getApplicationContext<VoiceTestApplication>().players

    private val resolved = mutableListOf<String>()

    private fun desc(@StringRes id: Int) =
        compose.onNodeWithContentDescription(compose.activity.getString(id))

    private fun play() = desc(R.string.voice_play)

    private fun playback(
        workspace: String = "test",
        localSeconds: Map<String, Int> = emptyMap(),
        recordedSeconds: Double? = null,
    ) =
        VoicePlayback(workspace, sentVoiceSeconds = localSeconds::get) { id ->
            resolved += id
            VoicePlaybackSource(
                "https://example.test/${resolved.size}/$id".toHttpUrl(),
                recordedSeconds,
            )
        }

    private fun playFirstAndAwaitPlayback() {
        play().performClick()
        awaitPlaying(first)
    }

    private fun awaitPlaying(id: String) =
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                val current = players.current
                current?.currentUriString?.endsWith("/$id") == true && current.playWhenReady
            }
        }

    @Test
    fun successiveRenewalsKeepPositionAndReplacingWorkspaceReleasesThePlayer() {
        var current by mutableStateOf(playback())
        compose.setContent {
            CompositionLocalProvider(LocalVoicePlayback provides current) {
                OkouTheme { VoiceMessagePlayer(listOf(first)) }
            }
        }
        playFirstAndAwaitPlayback()
        val player = checkNotNull(players.current)
        // After playback recovers, a later denial must not reuse the first rejected URL.
        for ((grant, position) in listOf(2 to 1_800L, 3 to 3_200L)) {
            compose.runOnIdle {
                player.seekTo(position)
                player.emitHttpError(403)
            }
            compose.waitUntil(5_000) { player.preparedUris.size == grant }
            compose.runOnIdle {
                assertEquals("https://example.test/$grant/$first", player.currentUriString)
                assertEquals("voice:test:$first", player.currentCacheKey)
                assertTrue(player.isPlaying)
                assertEquals(position, player.currentPosition)
            }
        }
        compose.runOnIdle { current = playback(workspace = "next") }
        play().assertIsEnabled()
        assertTrue(player.released)
        assertEquals(0, players.activeCount)
        assertEquals(listOf(first, first, first), resolved)
        playFirstAndAwaitPlayback()
        compose.runOnIdle {
            val replacement = checkNotNull(players.current)
            assertEquals("voice:next:$first", replacement.currentCacheKey)
            assertEquals(0L, replacement.currentPosition)
        }
    }

    @Test
    fun compactRetryUsesTheUploadActionEvenWithoutPlaybackAccess() {
        var failed by mutableStateOf(false)
        var retries = 0
        compose.setContent {
            OkouTheme {
                VoiceDraftPlayer(
                    fileId = null,
                    localFile = null,
                    durationSeconds = 1,
                    enabled = true,
                    onRetry = if (failed) ({ retries++ }) else null,
                )
            }
        }
        val bounds = play().assertIsNotEnabled().getUnclippedBoundsInRoot()
        compose.runOnIdle { failed = true }
        val retry = desc(R.string.voice_retry).assertIsEnabled().assertHasClickAction()
        assertEquals(bounds, retry.getUnclippedBoundsInRoot())
        retry.performClick()
        assertEquals(1, retries)
        assertTrue(players.created.isEmpty())
    }
}
