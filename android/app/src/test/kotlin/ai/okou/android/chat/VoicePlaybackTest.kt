package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LiveTransitionLayer
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.runWithManualClock
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class VoicePlaybackTest : ActivityComposeFixture() {
    private val first = "12345678-1234-4234-8234-123456789abc"
    private val second = "22222222-2222-4222-8222-222222222222"
    private val players = FakeMediaPlayerRegistry()
    private val resolved = CopyOnWriteArrayList<String>()

    private fun desc(@StringRes id: Int) = desc(compose.activity.getString(id))

    private fun play() = desc(R.string.voice_play)

    /** The pill whose state, after its time, says [text]. */
    private fun clip(text: String) =
        node(
            SemanticsMatcher("state contains '$text'") {
                it.config.getOrNull(SemanticsProperties.StateDescription)?.contains(text) == true
            },
        )

    private fun voiceLoading() =
        hasContentDescription(compose.activity.getString(R.string.voice_loading))

    private fun playFailed() = clip(compose.activity.getString(R.string.voice_play_failed))

    private fun waitUntil(predicate: () -> Boolean) = compose.waitUntil(5_000, predicate)

    private fun VoicePlayback.isInactive() = compose.runOnIdle { active == null }

    private fun assertIdleWithoutPlayError() {
        playFailed().assertDoesNotExist()
        play().assertIsEnabled()
    }

    private fun withMessage(
        ids: List<String>,
        localSeconds: Int? = null,
        authorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = {},
        fileUrlResponse: ((String) -> MockResponse?)? = null,
        wrapService: (VoiceService) -> VoiceService = { it },
        interactive: () -> Boolean = { true },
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
                    sentVoiceSeconds = { if (it == first) localSeconds else null },
                )
            app.mediaPlayerFactory = players.factory()
            try {
                compose.setContent {
                    CompositionLocalProvider(LocalVoicePlayback provides playback) {
                        val block = HistoryBlock(HistoryBlockKind.Voice, "", voiceClipIds = ids)
                        val message = HistoryMessage("voice", null, HistoryRole.User, listOf(block))
                        LiveTransitionLayer(interactive(), Lifecycle.State.RESUMED, Modifier) {
                            OkouTheme { ConversationMessageRow(ConversationMessage(message)) }
                        }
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
    fun tappingTheTimePlaysAndPausesWithoutResizingTheBubble() {
        players.defaultDurationMs = 5_000L
        withMessage(listOf(first), localSeconds = 5) {
            val bubble = tag("message_body_voice")
            val bounds = play().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
            clip("0:05").assertIsDisplayed()
            bubble.performTouchInput { click(Offset(width * .85f, center.y)) }
            awaitPlaying(first)
            compose.runOnIdle { checkNotNull(players.current).seekTo(2_300L) }
            assertEquals(bounds, desc(R.string.voice_pause).getUnclippedBoundsInRoot())
            bubble.performTouchInput { click(center) }
            play().assertIsEnabled()
            clip("0:02").assertIsDisplayed()
            play().performClick()
            awaitPlaying(first)
            compose.runOnIdle {
                val player = checkNotNull(players.current)
                assertEquals(2_300L, player.currentPosition)
                player.emitEnded()
            }
            clip("0:05").assertIsDisplayed()
            assertEquals(bounds, play().getUnclippedBoundsInRoot())
        }
    }

    @Test
    fun unknownDurationAndBufferingKeepTheSamePlaybackAction() {
        players.autoReady = false
        withMessage(listOf(first)) {
            clip("–:––").assertIsDisplayed()
            val bounds = play().getUnclippedBoundsInRoot()
            play().performClick()
            awaitPlaying(first)
            advance(300)
            val loading = voiceLoading()
            val pause = node(loading).assertExists()
            assertEquals(bounds, pause.getUnclippedBoundsInRoot())
            compose.runOnIdle { checkNotNull(players.current).emitReady(5_000L) }
            node(loading).assertDoesNotExist()
            compose.runOnIdle { checkNotNull(players.current).emitEnded() }
            clip("0:05").assertIsDisplayed()
            assertEquals(bounds, play().getUnclippedBoundsInRoot())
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
    fun losingInteractionStopsPlaybackAndReturningDoesNotReplay() {
        val interactive = mutableStateOf(true)
        withMessage(listOf(first), localSeconds = 12, interactive = { interactive.value }) {
            playback ->
            play().performClick()
            awaitPlaying(first)
            val pause = desc(R.string.voice_pause)
            pause.assertIsEnabled()
            clip("0:00").assertIsDisplayed()
            compose.runOnIdle { interactive.value = false }
            play().assertDoesNotExist()
            assertTrue(playback.isInactive())
            assertEquals(0, players.activeCount)
            unmergedTag("message_body_voice").performTouchInput {
                click()
            }
            compose.runOnIdle { interactive.value = true }
            play().assertIsEnabled()
            clip("0:12").assertIsDisplayed()
            assertTrue(playback.isInactive())
            assertEquals(listOf(first), resolved)
        }
    }

    @Test
    fun releasingABufferingPlayerClearsLoadingImmediately() {
        players.autoReady = false
        val interactive = mutableStateOf(true)
        withMessage(listOf(first), localSeconds = 12, interactive = { interactive.value }) {
            play().performClick()
            awaitPlaying(first)
            advance(300)
            val loading = voiceLoading()
            node(loading).assertExists()
            compose.runOnIdle { interactive.value = false }
            unmergedNode(loading).assertDoesNotExist()
            assertEquals(0, players.activeCount)
            compose.runOnIdle { interactive.value = true }
            node(loading).assertDoesNotExist()
            play().assertIsEnabled()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun passiveVoiceRowKeepsItsOpacityAndIgnoresTapsUntilReactivated() {
        val interactive = mutableStateOf(true)
        withMessage(listOf(first), localSeconds = 12, interactive = { interactive.value }) {
            playback ->
            val bubble = unmergedTag("message_body_voice")
            val before = bubble.captureToImage().asAndroidBitmap()
            compose.runOnIdle { interactive.value = false }
            play().assertDoesNotExist()
            assertTrue(before.sameAs(bubble.captureToImage().asAndroidBitmap()))
            bubble.performTouchInput { click() }
            compose.runOnIdle { interactive.value = true }
            play().assertIsEnabled()
            assertTrue(playback.isInactive())
            assertTrue(resolved.isEmpty())
        }
    }

    @Test
    fun recordingStopsHistoryPlaybackAndOnlyAnExplicitRetryResolvesAgain() =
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

    @Test
    fun pollingAdvancesElapsedOnStepIntervalAndSeeksReflectImmediately() {
        players.defaultDurationMs = 10_000L
        withMessage(listOf(first), localSeconds = 10) {
            play().performClick()
            awaitPlaying(first)
            clip("0:00").assertIsDisplayed()

            val looper = shadowOf(Looper.getMainLooper())
            val player = checkNotNull(players.current)
            // First verify 50 ms handler polling advances elapsed time without a player event.
            compose.runOnIdle { player.advancePosition(1_100L) }
            looper.idleFor(50, TimeUnit.MILLISECONDS)
            clip("0:01").assertIsDisplayed()

            // Align to a fresh 50 ms handler tick without advancing Compose frames, then verify a
            // single animation frame neither polls player.currentPosition nor advances the UI.
            compose.runWithManualClock {
                val readsBeforeAlign = player.positionReadCount
                var steps = 0
                while (player.positionReadCount == readsBeforeAlign && steps++ < 12) {
                    looper.idleFor(5, TimeUnit.MILLISECONDS)
                }
                assertTrue(
                    "Expected 50 ms handler poll to read position",
                    player.positionReadCount > readsBeforeAlign,
                )

                val readsAtTick = player.positionReadCount
                val uptimeAtTick = SystemClock.uptimeMillis()
                compose.runOnUiThread { player.advancePosition(2_100L) }
                advanceFrame()
                assertEquals(
                    "Frame polled (uptime=${SystemClock.uptimeMillis()}, tick=$uptimeAtTick)",
                    readsAtTick,
                    player.positionReadCount,
                )
                clip("0:01").assertIsDisplayed()
            }

            looper.idleFor(50, TimeUnit.MILLISECONDS)
            clip("0:02").assertIsDisplayed()

            // An explicit seek fires Player.Listener.onEvents and reflects immediately.
            compose.runOnIdle { player.seekTo(4_200L) }
            clip("0:04").assertIsDisplayed()

            // A brief buffering dip that recovers before recomposition must not stop polling.
            compose.runOnIdle {
                player.emitBuffering()
                looper.idleFor(50, TimeUnit.MILLISECONDS)
                player.emitReady(10_000L)
                player.advancePosition(6_300L)
            }
            looper.idleFor(50, TimeUnit.MILLISECONDS)
            clip("0:06").assertIsDisplayed()
        }
    }
}
