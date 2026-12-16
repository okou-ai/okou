package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.jsonResponse
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class VoicePlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val first = "12345678-1234-4234-8234-123456789abc"
    private val second = "22222222-2222-4222-8222-222222222222"
    private val players = FakeMediaPlayerRegistry()
    private val resolved = CopyOnWriteArrayList<String>()

    private fun play() =
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.voice_play))

    private fun withMessage(ids: List<String>, test: (VoicePlayback) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        ChatListApiFixture().use { api ->
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                if (url.encodedPath == "/api/web/file-url") {
                    val id = checkNotNull(url.queryParameter("file_id"))
                    resolved.add(id)
                    val signed = api.server.url("/audio/$id")
                    jsonResponse(
                        """{"url":"$signed","downloadUrl":"$signed","expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                    )
                } else null
            }
            val playback = VoicePlayback(api.service.voiceService, "test")
            app.mediaPlayerFactory = players.factory()
            try {
                compose.setContent {
                    CompositionLocalProvider(LocalVoicePlayback provides playback) {
                        OkouTheme { VoiceMessagePlayer(ids) }
                    }
                }
                play().assertIsEnabled()
                assertTrue(resolved.isEmpty())
                test(playback)
            } finally {
                app.mediaPlayerFactory = null
            }
        }
    }

    private fun awaitPlaying(id: String) {
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                val current = players.current
                current?.currentUriString?.endsWith("/$id") == true && current.playWhenReady
            }
        }
    }

    @Test
    fun immediateCompletionAdvancesOnceAndPauseRetainsTheSecondPosition() {
        players.defaultDurationMs = 150_000L
        players.onPrepare = { player ->
            if (player.currentUriString?.endsWith("/$first") == true) player.emitEnded()
        }
        withMessage(listOf(first, second)) {
            play().performClick()
            awaitPlaying(second)
            assertEquals(listOf(first, second), resolved)
            compose.onNodeWithText("Clip 2 of 2").assertIsDisplayed()
            compose.runOnIdle { checkNotNull(players.current).seekTo(83_500L) }
            compose
                .onNodeWithContentDescription(compose.activity.getString(R.string.voice_pause))
                .performClick()
            play().assertIsEnabled()
            assertEquals(0, players.activeCount)
            play().performClick()
            awaitPlaying(second)
            compose.runOnIdle {
                val resumed = checkNotNull(players.current)
                assertEquals(83_500L, resumed.currentPosition)
                resumed.emitEnded()
            }
            compose.onNodeWithText("Clip 1 of 2").assertIsDisplayed()
            play().assertIsEnabled()
            assertEquals(0, players.activeCount)
            assertEquals(1, players.maxActiveCount)
            assertEquals(listOf(first, second, second), resolved)
        }
    }

    @Test
    fun recordingStopsHistoryPlaybackAndOnlyAnExplicitRetryResolvesAgain() {
        withMessage(listOf(first)) { playback ->
            play().performClick()
            awaitPlaying(first)
            compose.runOnIdle { playback.active = VoiceCapture(holding = false) }
            play().assertIsNotEnabled()
            assertEquals(0, players.activeCount)
            compose.runOnIdle { playback.active = null }
            play().assertIsEnabled()
            assertEquals(listOf(first), resolved)
            play().performClick()
            awaitPlaying(first)
            compose.runOnIdle { checkNotNull(players.current).emitGenericError() }
            compose
                .onNodeWithText(compose.activity.getString(R.string.voice_play_failed))
                .assertIsDisplayed()
            play().performClick()
            awaitPlaying(first)
            assertEquals(listOf(first, first, first), resolved)
            compose.runOnIdle { checkNotNull(players.current).emitEnded() }
            play().assertIsEnabled()
            assertEquals(0, players.activeCount)
        }
    }
}
