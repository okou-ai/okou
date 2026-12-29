package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.core.media.R
import ai.okou.android.httpStatusResponse
import androidx.annotation.StringRes
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.*
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class WorkspaceVoicePlaybackTest : ActivityComposeFixture() {
    private val first = "12345678-1234-4234-8234-123456789abc"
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

    private fun assertIdleWithoutPlayError() {
        waitDesc(compose.activity.getString(R.string.voice_play), 5_000)
        playFailed().assertDoesNotExist()
        play().assertIsEnabled()
        assertEquals(0, players.activeCount)
    }

    private fun withMessage(
        localSeconds: Int? = null,
        authorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = {},
        fileUrlResponse: ((String) -> MockResponse?)? = null,
        wrapService: (VoiceService) -> VoiceService = { it },
        interactive: () -> Boolean = { true },
        test: () -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            api.commandResponse = { request ->
                val url = checkNotNull(request.requestUrl)
                if (url.encodedPath == "/api/web/file-url") {
                    val id = checkNotNull(url.queryParameter("file_id"))
                    resolved.add(id)
                    fileUrlResponse?.invoke(id)
                        ?: run {
                            val signed = api.server.url("/audio/$id")
                            """{"url":"$signed","downloadUrl":"$signed","expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}"""
                                .toJsonResponse()
                        }
                } else null
            }
            val playback =
                workspaceVoicePlayback(
                    wrapService(api.service.composer.voiceService),
                    "test",
                    authorized = authorized,
                    onSessionFailure = onSessionFailure,
                    sentVoiceSeconds = { if (it == first) localSeconds else null },
                )
            withFakeMediaPlayers(players) {
                compose.setContent {
                    CompositionLocalProvider(
                        LocalVoicePlayback provides playback,
                    ) {
                        val block =
                            HistoryBlock(HistoryBlockKind.Voice, "", voiceClipIds = listOf(first))
                        val message = HistoryMessage("voice", null, HistoryRole.User, listOf(block))
                        LiveTransitionLayer(interactive(), Lifecycle.State.RESUMED, Modifier) {
                            OkouTheme { ConversationMessageRow(ConversationMessage(message)) }
                        }
                    }
                }
                play().assertIsEnabled()
                assertTrue(resolved.isEmpty())
                test()
            }
        }
    }

    private fun playFirstAndAwaitPlayback() {
        play().clickAndExpect { awaitPlaying(first) }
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
        withMessage(localSeconds = 5) {
            val bubble = tag("message_body_voice")
            val bounds = play().assertHeightIsAtLeast(48.dp).bounds()
            clip("0:05").assertIsDisplayed()
            bubble.performTouchInput { click(Offset(width * .85f, center.y)) }
            awaitPlaying(first)
            compose.runOnIdle { checkNotNull(players.current).seekTo(2_300L) }
            assertEquals(bounds, desc(R.string.voice_pause).bounds())
            bubble.performTouchInput { click(center) }
            play().assertIsEnabled()
            clip("0:02").assertIsDisplayed()
            playFirstAndAwaitPlayback()
            compose.runOnIdle {
                val player = checkNotNull(players.current)
                assertEquals(2_300L, player.currentPosition)
                player.emitEnded()
            }
            clip("0:05").assertIsDisplayed()
            assertEquals(bounds, play().bounds())
        }
    }

    @Test
    fun losingInteractionStopsPlaybackAndReturningDoesNotReplay() {
        val interactive = mutableStateOf(true)
        withMessage(localSeconds = 12, interactive = { interactive.value }) {
            playFirstAndAwaitPlayback()
            desc(R.string.voice_pause).assertIsEnabled()
            clip("0:00").assertIsDisplayed()
            compose.runOnIdle { interactive.value = false }
            play().assertDoesNotExist()
            assertEquals(0, players.activeCount)
            unmergedTag("message_body_voice").performTouchInput { click() }
            compose.runOnIdle { interactive.value = true }
            play().assertIsEnabled()
            clip("0:12").assertIsDisplayed()
            assertEquals(listOf(first), resolved)
        }
    }

    @Test
    fun releasingABufferingPlayerClearsLoadingImmediately() {
        players.autoReady = false
        val interactive = mutableStateOf(true)
        withMessage(localSeconds = 12, interactive = { interactive.value }) {
            playFirstAndAwaitPlayback()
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
        withMessage(localSeconds = 12, interactive = { interactive.value }) {
            val bubble = unmergedTag("message_body_voice")
            val before = bubble.captureToImage().asAndroidBitmap()
            compose.runOnIdle { interactive.value = false }
            play().assertDoesNotExist()
            assertTrue(before.sameAs(bubble.captureToImage().asAndroidBitmap()))
            bubble.performTouchInput { click() }
            compose.runOnIdle { interactive.value = true }
            play().assertIsEnabled()
            assertTrue(resolved.isEmpty())
        }
    }

    @Test
    fun unauthorizedInitialResolveReportsSessionFailureWithoutPlayError() {
        val failures = CopyOnWriteArrayList<Exception>()
        withMessage(
            onSessionFailure = failures::add,
            fileUrlResponse = { httpStatusResponse(401) },
        ) {
            play().clickAndExpect { waitUntil { failures.size == 1 } }
            assertEquals(401, (failures.single() as ApiFailure.Http).status)
            assertEquals(listOf(first), resolved)
            assertIdleWithoutPlayError()
        }
    }

    @Test
    fun transientResolveRetriesThenMediaRenewalUnauthorizedReportsSessionFailure() {
        val failures = CopyOnWriteArrayList<Exception>()
        val attempts = AtomicInteger(0)
        withMessage(
            onSessionFailure = failures::add,
            fileUrlResponse = {
                when (attempts.incrementAndGet()) {
                    1 -> httpStatusResponse(503, "0")
                    2 -> null
                    else -> httpStatusResponse(401)
                }
            },
        ) {
            playFirstAndAwaitPlayback()
            assertEquals(listOf(first, first), resolved)
            assertTrue(failures.isEmpty())
            compose.runOnIdle { checkNotNull(players.current).emitHttpError(401) }
            waitUntil { failures.size == 1 && players.activeCount == 0 }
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
        val pending = CompletableDeferred<VoicePlaybackSource>()
        withMessage(
            authorized = authorized::get,
            onSessionFailure = failures::add,
            wrapService = { delegate ->
                object : VoiceService by delegate {
                    override suspend fun resolve(fileId: String): VoicePlaybackSource {
                        started.complete(Unit)
                        return pending.await()
                    }
                }
            },
        ) {
            play().clickAndExpect { waitUntil { started.isCompleted } }
            authorized.set(false)
            pending.completeExceptionally(ApiFailure.Http(401, null, null, null))
            assertIdleWithoutPlayError()
            assertTrue(failures.isEmpty())
        }
    }
}
