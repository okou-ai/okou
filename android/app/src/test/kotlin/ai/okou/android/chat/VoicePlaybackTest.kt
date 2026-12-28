package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.httpStatusResponse
import ai.okou.android.runWithManualClock
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.*
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class VoicePlaybackTest : ActivityComposeFixture() {
    private val first = "12345678-1234-4234-8234-123456789abc"
    private val second = "22222222-2222-4222-8222-222222222222"
    private val players = FakeMediaPlayerRegistry()
    private val resolved = CopyOnWriteArrayList<String>()

    private fun desc(@StringRes id: Int) = desc(compose.activity.getString(id))

    private fun play() = desc(ConversationR.string.voice_play)

    /** The pill whose state, after its time, says [text]. */
    private fun clip(text: String) =
        node(
            SemanticsMatcher("state contains '$text'") {
                it.config.getOrNull(SemanticsProperties.StateDescription)?.contains(text) == true
            },
        )

    private fun voiceLoading() =
        hasContentDescription(compose.activity.getString(ConversationR.string.voice_loading))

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
        recordedSeconds: Double? = null,
        authorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = {},
        fileUrlResponse: ((String) -> MockResponse?)? = null,
        wrapService: (VoiceService) -> VoiceService = { it },
        interactive: () -> Boolean = { true },
        test: (VoicePlayback) -> Unit,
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
                            val timing =
                                recordedSeconds?.let { ""","voiceDurationSeconds":$it""" }.orEmpty()
                            """{"url":"$signed","downloadUrl":"$signed","expiresAt":"2099-01-01T00:00:00Z","publicUrl":null$timing}"""
                                .toJsonResponse()
                        }
                } else null
            }
            val playback =
                VoicePlayback(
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
                        LocalConversationVoicePlayback provides playback,
                    ) {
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
        withMessage(listOf(first), localSeconds = 5) {
            val bubble = tag("message_body_voice")
            val bounds = play().assertHeightIsAtLeast(48.dp).bounds()
            clip("0:05").assertIsDisplayed()
            bubble.performTouchInput { click(Offset(width * .85f, center.y)) }
            awaitPlaying(first)
            compose.runOnIdle { checkNotNull(players.current).seekTo(2_300L) }
            assertEquals(bounds, desc(ConversationR.string.voice_pause).bounds())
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
    fun recordedDurationSurvivesAnInaccuratePlayerEstimate() {
        players.defaultDurationMs = 704_000L
        withMessage(listOf(first), recordedSeconds = 308.544) {
            playFirstAndAwaitPlayback()
            compose.runOnIdle { checkNotNull(players.current).emitEnded() }
            clip("5:08").assertIsDisplayed()
        }
    }

    @Test
    fun unknownDurationAndBufferingKeepTheSamePlaybackAction() {
        players.autoReady = false
        withMessage(listOf(first)) {
            clip("–:––").assertIsDisplayed()
            val bounds = play().bounds()
            playFirstAndAwaitPlayback()
            advance(300)
            val loading = voiceLoading()
            assertEquals(bounds, node(loading).assertExists().bounds())
            compose.runOnIdle { checkNotNull(players.current).emitReady(5_000L) }
            node(loading).assertDoesNotExist()
            compose.runOnIdle { checkNotNull(players.current).emitEnded() }
            clip("0:05").assertIsDisplayed()
            assertEquals(bounds, play().bounds())
        }
    }

    @Test
    fun immediateCompletionAdvancesOnceAndPauseRetainsTheSecondPosition() {
        players.defaultDurationMs = 150_000L
        players.onPrepare = { if (it.currentUriString?.endsWith("/$first") == true) it.emitEnded() }
        withMessage(listOf(first, second)) {
            play().clickAndExpect { awaitPlaying(second) }
            assertEquals(listOf(first, second), resolved)
            clip("Clip 2 of 2").assertIsDisplayed()
            compose.runOnIdle { checkNotNull(players.current).seekTo(83_500L) }
            desc(ConversationR.string.voice_pause).clickAndExpect { play().assertIsEnabled() }
            assertEquals(0, players.activeCount)
            play().clickAndExpect { awaitPlaying(second) }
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
            playFirstAndAwaitPlayback()
            desc(ConversationR.string.voice_pause).assertIsEnabled()
            clip("0:00").assertIsDisplayed()
            compose.runOnIdle { interactive.value = false }
            play().assertDoesNotExist()
            assertTrue(playback.isInactive())
            assertEquals(0, players.activeCount)
            unmergedTag("message_body_voice").performTouchInput { click() }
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
            playFirstAndAwaitPlayback()
            val capture = Any()
            compose.runOnIdle { playback.beginCapture(capture) }
            play().assertIsNotEnabled()
            assertEquals(0, players.activeCount)
            compose.runOnIdle { playback.endCapture(capture) }
            play().assertIsEnabled()
            assertEquals(listOf(first), resolved)
            playFirstAndAwaitPlayback()
            compose.runOnIdle { checkNotNull(players.current).emitGenericError() }
            playFailed().assertIsDisplayed()
            desc(ConversationR.string.voice_retry).clickAndExpect { awaitPlaying(first) }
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
            play().clickAndExpect { waitUntil { failures.size == 1 && playback.isInactive() } }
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
            playFirstAndAwaitPlayback()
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
        val pending = CompletableDeferred<VoicePlaybackSource>()
        withMessage(
            listOf(first),
            authorized = authorized::get,
            onSessionFailure = failures::add,
            wrapService = { delegate ->
                object : VoiceService {
                    override suspend fun resolve(fileId: String): VoicePlaybackSource {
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
            play().clickAndExpect { waitUntil { started.isCompleted } }
            authorized.set(false)
            pending.completeExceptionally(ApiFailure.Http(401, null, null, null))
            waitUntil { playback.isInactive() }
            assertTrue(failures.isEmpty())
            assertIdleWithoutPlayError()
        }
    }

    @Test
    fun media3ProgressAdvancesOnTicksWithoutPerFramePollingAndRecoversAfterBuffering() {
        players.defaultDurationMs = 10_000L
        withMessage(listOf(first), localSeconds = 10) {
            playFirstAndAwaitPlayback()
            clip("0:00").assertIsDisplayed()

            val player = checkNotNull(players.current)
            // Media3's tick interval advances elapsed time on the virtual clock without a player
            // event.
            compose.runOnIdle { player.advancePosition(1_100L) }
            compose.mainClock.advanceTimeBy(1_000L)
            clip("0:01").assertIsDisplayed()

            // An explicit seek fires Player.Listener.onEvents and reflects immediately, resetting
            // both Media3 tick schedules so a single animation frame does not poll the player.
            compose.runOnIdle { player.seekTo(2_100L) }
            clip("0:02").assertIsDisplayed()
            compose.runWithManualClock {
                val readsAtSeek = player.positionReadCount
                compose.runOnUiThread { player.advancePosition(3_100L) }
                advanceFrame()
                assertEquals(readsAtSeek, player.positionReadCount)
                clip("0:02").assertIsDisplayed()
            }

            compose.mainClock.advanceTimeBy(1_000L)
            clip("0:03").assertIsDisplayed()

            // A buffering dip that recovers must keep Media3 progress updates running.
            compose.runOnIdle { player.emitBuffering() }
            compose.mainClock.advanceTimeBy(100L)
            compose.runOnIdle {
                player.emitReady(10_000L)
                player.advancePosition(6_300L)
            }
            compose.mainClock.advanceTimeBy(1_000L)
            clip("0:06").assertIsDisplayed()

            // Pausing after tick-only playback retains the elapsed position without flashing Ready.
            desc(ConversationR.string.voice_pause).clickAndExpect { play().assertIsEnabled() }
            clip("0:06").assertIsDisplayed()
        }
    }

    @Test
    fun composerVoiceDraftClipKeepsCompactWaveformAndRetryBoundsStable() {
        var fileIds by mutableStateOf<List<String>>(emptyList())
        var failed by mutableStateOf(false)
        var narrow by mutableStateOf(false)
        var retries = 0
        ChatListApiFixture().use { api ->
            val playback = VoicePlayback(api.service.composer.voiceService, "test")
            compose.setContent {
                OkouTheme {
                    CompositionLocalProvider(
                        LocalDensity provides
                            Density(LocalDensity.current.density, if (narrow) 1.6f else 1f),
                        LocalVoicePlayback provides playback,
                        LocalComposerVoicePlayback provides playback,
                        LocalConversationVoicePlayback provides playback,
                    ) {
                        Box(Modifier.width(if (narrow) 320.dp else 360.dp).testTag("clips")) {
                            checkNotNull(LocalComposerVoicePlayback.current)
                                .DraftClip(
                                    fileIds = fileIds,
                                    localFile = null,
                                    durationSeconds = 1,
                                    modifier = Modifier.width(VoiceClipStyle.Compact.width),
                                    enabled = true,
                                    onRetry = if (failed) ({ retries++ }) else null,
                                )
                        }
                    }
                }
            }
            fun bounds() = tag("voice-clip").displayedBounds()
            val uploading = bounds()
            play().assertIsNotEnabled()
            failed = true
            desc(ConversationR.string.voice_retry)
                .assertIsEnabled()
                .assertHasClickAction()
                .performClick()
            assertEquals(1, retries)
            assertEquals(uploading, bounds())
            failed = false
            fileIds = listOf(first)
            play().assertIsEnabled()
            tag("voice-clip-bars", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(uploading, bounds())
            narrow = true
            val ready = bounds()
            failed = true
            desc(ConversationR.string.voice_retry).assertIsDisplayed().assertHasClickAction()
            assertEquals(ready, bounds())
        }
    }
}
