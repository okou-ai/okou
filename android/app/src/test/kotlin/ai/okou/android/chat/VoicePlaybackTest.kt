package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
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
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun withMessage(
        ids: List<String>,
        authorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = {},
        fileUrlResponse: ((String) -> MockResponse?)? = null,
        wrapService: (VoiceService) -> VoiceService = { it },
        test: (VoicePlayback) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        ChatListApiFixture().use { api ->
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                if (url.encodedPath == "/api/web/file-url") {
                    val id = checkNotNull(url.queryParameter("file_id"))
                    resolved.add(id)
                    fileUrlResponse?.invoke(id)
                        ?: run {
                            val signed = api.server.url("/audio/$id")
                            jsonResponse(
                                """{"url":"$signed","downloadUrl":"$signed","expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                            )
                        }
                } else null
            }
            val playback =
                VoicePlayback(
                    wrapService(api.service.voiceService),
                    "test",
                    authorized = authorized,
                    onSessionFailure = onSessionFailure,
                )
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

    @Test
    fun unauthorizedInitialResolveReportsSessionFailureWithoutPlayError() {
        val failures = CopyOnWriteArrayList<Exception>()
        withMessage(
            listOf(first),
            onSessionFailure = failures::add,
            fileUrlResponse = { MockResponse().setResponseCode(401) },
        ) { playback ->
            play().performClick()
            compose.waitUntil(5_000) {
                failures.size == 1 && compose.runOnIdle { playback.active == null }
            }
            assertEquals(401, (failures.single() as ApiFailure.Http).status)
            assertEquals(listOf(first), resolved)
            assertNull(compose.runOnIdle { playback.active })
            compose
                .onNodeWithText(compose.activity.getString(R.string.voice_play_failed))
                .assertDoesNotExist()
            play().assertIsEnabled()
        }
    }

    @Test
    fun upgradeRequiredInitialResolveReportsSessionFailureWithoutPlayError() {
        val failures = CopyOnWriteArrayList<Exception>()
        withMessage(
            listOf(first),
            onSessionFailure = failures::add,
            fileUrlResponse = {
                jsonResponse(
                        """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update required"},"minimumSupportedVersion":"0.3.0"}""",
                    )
                    .setResponseCode(426)
            },
        ) { playback ->
            play().performClick()
            compose.waitUntil(5_000) {
                failures.size == 1 && compose.runOnIdle { playback.active == null }
            }
            val failure = failures.single() as ApiFailure.UpdateRequired
            assertEquals("0.3.0", failure.requirement.minimumSupportedVersion)
            assertEquals(listOf(first), resolved)
            compose
                .onNodeWithText(compose.activity.getString(R.string.voice_play_failed))
                .assertDoesNotExist()
            play().assertIsEnabled()
        }
    }

    @Test
    fun transientResolveRetriesThenMediaRenewalUnauthorizedReportsSessionFailure() {
        val failures = CopyOnWriteArrayList<Exception>()
        val attempts = AtomicInteger(0)
        withMessage(
            listOf(first),
            onSessionFailure = failures::add,
            fileUrlResponse = {
                when (attempts.incrementAndGet()) {
                    1 -> MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                    2 -> null
                    else -> MockResponse().setResponseCode(401)
                }
            },
        ) { playback ->
            play().performClick()
            awaitPlaying(first)
            assertEquals(listOf(first, first), resolved)
            assertTrue(failures.isEmpty())

            compose.runOnIdle { checkNotNull(players.current).emitHttpError(401) }
            compose.waitUntil(5_000) {
                failures.size == 1 &&
                    players.activeCount == 0 &&
                    compose.runOnIdle { playback.active == null }
            }
            assertEquals(401, (failures.single() as ApiFailure.Http).status)
            assertEquals(listOf(first, first, first), resolved)
            compose
                .onNodeWithText(compose.activity.getString(R.string.voice_play_failed))
                .assertDoesNotExist()
            play().assertIsEnabled()
        }
    }

    @Test
    fun retiredPlaybackSuppressesStaleUnauthorizedResolve() {
        val authorized = AtomicBoolean(true)
        val failures = CopyOnWriteArrayList<Exception>()
        val started = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<HttpUrl>()
        withMessage(
            listOf(first),
            authorized = authorized::get,
            onSessionFailure = failures::add,
            wrapService = { delegate ->
                object : VoiceService {
                    override suspend fun resolve(fileId: String): HttpUrl {
                        started.complete(Unit)
                        return pending.await()
                    }

                    override suspend fun readClip(file: File?, fileId: String?) =
                        delegate.readClip(file, fileId)

                    override suspend fun dictate(
                        wav: ByteArray,
                        text: String,
                        start: Int,
                        end: Int,
                    ) = delegate.dictate(wav, text, start, end)
                }
            },
        ) { playback ->
            play().performClick()
            compose.waitUntil(5_000) { started.isCompleted }
            authorized.set(false)
            pending.completeExceptionally(ApiFailure.Http(401, null, null, null))
            compose.waitUntil(5_000) { compose.runOnIdle { playback.active == null } }
            assertTrue(failures.isEmpty())
            compose
                .onNodeWithText(compose.activity.getString(R.string.voice_play_failed))
                .assertDoesNotExist()
            play().assertIsEnabled()
        }
    }
}
