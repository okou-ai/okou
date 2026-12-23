package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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

    private fun desc(@StringRes id: Int) =
        compose.onNodeWithContentDescription(compose.activity.getString(id))

    private fun play() = desc(R.string.voice_play)

    /** The pill whose state, after its time, says [text]. */
    private fun clip(text: String) =
        compose.onNode(
            SemanticsMatcher("state contains '$text'") {
                it.config.getOrNull(SemanticsProperties.StateDescription)?.contains(text) == true
            },
        )

    private fun playFailed() = clip(compose.activity.getString(R.string.voice_play_failed))

    private fun waitUntil(predicate: () -> Boolean) = compose.waitUntil(5_000, predicate)

    private fun VoicePlayback.isInactive() = compose.runOnIdle { active == null }

    private fun assertIdleWithoutPlayError() {
        playFailed().assertDoesNotExist()
        play().assertIsEnabled()
    }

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

    private fun awaitPlaying(id: String) = waitUntil {
        compose.runOnIdle {
            val current = players.current
            current?.currentUriString?.endsWith("/$id") == true && current.playWhenReady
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
            clip("Clip 2 of 2").assertIsDisplayed()
            compose.runOnIdle { checkNotNull(players.current).seekTo(83_500L) }
            desc(R.string.voice_pause).performClick()
            play().assertIsEnabled()
            assertEquals(0, players.activeCount)
            play().performClick()
            awaitPlaying(second)
            compose.runOnIdle {
                val resumed = checkNotNull(players.current)
                assertEquals(83_500L, resumed.currentPosition)
                resumed.emitEnded()
            }
            clip("Clip 1 of 2").assertIsDisplayed()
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
            playFailed().assertIsDisplayed()
            desc(R.string.voice_retry).performClick()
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
            fileUrlResponse = { httpStatusResponse(401) },
        ) { playback ->
            play().performClick()
            waitUntil { failures.size == 1 && playback.isInactive() }
            assertEquals(401, (failures.single() as ApiFailure.Http).status)
            assertEquals(listOf(first), resolved)
            assertNull(compose.runOnIdle { playback.active })
            assertIdleWithoutPlayError()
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
                    1 -> httpStatusResponse(503, "0")
                    2 -> null
                    else -> httpStatusResponse(401)
                }
            },
        ) { playback ->
            play().performClick()
            awaitPlaying(first)
            assertEquals(listOf(first, first), resolved)
            assertTrue(failures.isEmpty())

            compose.runOnIdle { checkNotNull(players.current).emitHttpError(401) }
            waitUntil { failures.size == 1 && players.activeCount == 0 && playback.isInactive() }
            assertEquals(401, (failures.single() as ApiFailure.Http).status)
            assertEquals(listOf(first, first, first), resolved)
            assertIdleWithoutPlayError()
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
            waitUntil { started.isCompleted }
            authorized.set(false)
            pending.completeExceptionally(ApiFailure.Http(401, null, null, null))
            waitUntil { playback.isInactive() }
            assertTrue(failures.isEmpty())
            assertIdleWithoutPlayError()
        }
    }
}
