package ai.okou.android.chat

import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.OkouTheme
import ai.okou.android.artifacts.MediaTestApplication
import ai.okou.android.core.media.R
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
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
    private val second = "b"
    private val players
        get() = ApplicationProvider.getApplicationContext<VoiceTestApplication>().players

    private val resolved = mutableListOf<String>()

    private fun desc(@StringRes id: Int) =
        compose.onNodeWithContentDescription(compose.activity.getString(id))

    private fun play() = desc(R.string.voice_play)

    private fun clip(text: String) =
        compose.onNode(
            SemanticsMatcher("state contains '$text'") {
                it.config.getOrNull(SemanticsProperties.StateDescription)?.contains(text) == true
            },
        )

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

    private fun withMessage(
        ids: List<String>,
        localSeconds: Map<String, Int> = emptyMap(),
        recordedSeconds: Double? = null,
        test: (VoicePlayback) -> Unit,
    ) {
        val playback = playback(localSeconds = localSeconds, recordedSeconds = recordedSeconds)
        compose.setContent {
            CompositionLocalProvider(LocalVoicePlayback provides playback) {
                OkouTheme { VoiceMessagePlayer(ids) }
            }
        }
        play().assertIsEnabled()
        assertTrue(resolved.isEmpty())
        test(playback)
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

    private fun startCapture(playback: VoicePlayback): Job {
        var playersAtStart = -1
        val recording = compose.runOnIdle {
            compose.activity.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                playback.withCapture<Unit> {
                    // Sample at microphone start, before the test waits for the UI to settle.
                    playersAtStart = players.activeCount
                    awaitCancellation()
                }
            }
        }
        compose.runOnIdle { assertEquals(0, playersAtStart) }
        return recording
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
            val bounds = play().assertWidthIsEqualTo(245.dp).getUnclippedBoundsInRoot()
            playFirstAndAwaitPlayback()
            compose.mainClock.advanceTimeBy(300)
            val loading = desc(R.string.voice_loading)
            assertEquals(bounds, loading.assertExists().getUnclippedBoundsInRoot())
            compose.runOnIdle { checkNotNull(players.current).emitReady(5_000L) }
            loading.assertDoesNotExist()
            compose.runOnIdle { checkNotNull(players.current).emitEnded() }
            clip("0:05").assertIsDisplayed()
            assertEquals(bounds, play().getUnclippedBoundsInRoot())
        }
    }

    @Test
    fun transientAudioFocusLossKeepsElapsedTimeWithoutShowingLoading() =
        withMessage(listOf(first)) {
            playFirstAndAwaitPlayback()
            val player = checkNotNull(players.current)
            compose.runOnIdle { player.seekTo(2_300L) }
            clip("0:02").assertIsDisplayed()
            compose.runOnIdle {
                player.emitPlaybackSuppression(
                    Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS,
                )
                assertFalse(player.isPlaying)
            }
            compose.mainClock.advanceTimeBy(500L)
            desc(R.string.voice_loading).assertDoesNotExist()
            desc(R.string.voice_pause).assertIsEnabled()
            clip("0:02").assertIsDisplayed()

            compose.runOnIdle {
                player.emitPlaybackSuppression(Player.PLAYBACK_SUPPRESSION_REASON_NONE)
                assertSame(player, players.current)
                assertTrue(player.isPlaying)
                assertEquals(2_300L, player.currentPosition)
            }
            assertEquals(listOf(first), resolved)
        }

    @Test
    fun pauseDuringBufferingReleasesThePlayerAndOneTapResumesAtTheSavedPosition() =
        withMessage(listOf(first)) {
            playFirstAndAwaitPlayback()
            val player = checkNotNull(players.current)
            compose.runOnIdle { player.seekTo(2_300L) }
            clip("0:02").assertIsDisplayed()
            compose.runOnIdle { player.emitBuffering() }
            // Let the row observe buffering before advancing its loading delay.
            desc(R.string.voice_pause).assertIsEnabled()
            compose.mainClock.advanceTimeBy(300L)
            desc(R.string.voice_loading).assertIsDisplayed()

            // Disconnecting headphones clears playWhenReady even before the buffer refills.
            compose.runOnIdle { player.pause() }
            play().assertIsEnabled()
            clip("0:02").assertIsDisplayed()
            assertEquals(0, players.activeCount)
            assertEquals(listOf(first), resolved)

            playFirstAndAwaitPlayback()
            compose.runOnIdle {
                assertEquals(2_300L, checkNotNull(players.current).currentPosition)
            }
        }

    @Test
    fun sequentialPlaybackShowsTheRecentDurationOfEachClipBeforeItIsReady() {
        players.autoReady = false
        val recent = mapOf(first to 5, second to 8)
        withMessage(listOf(first, second), localSeconds = recent) {
            clip("0:05, Clip 1 of 2").assertIsDisplayed()
            playFirstAndAwaitPlayback()
            assertEquals(listOf(first), resolved)
            compose.runOnIdle {
                val player = checkNotNull(players.current)
                player.emitReady(5_000L)
                player.emitEnded()
            }
            awaitPlaying(second)
            clip("0:08, Clip 2 of 2").assertIsDisplayed()
            assertEquals(listOf(first, second), resolved)
        }
    }

    @Test
    fun immediateCompletionAdvancesOnceAndPauseRetainsTheSecondPosition() {
        players.defaultDurationMs = 150_000L
        players.onPrepare = {
            if (it.currentUriString?.endsWith("/$first") == true) {
                it.emitReady(5_000L)
                it.emitEnded()
            }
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
            // Without server timing the first player's duration must survive the full sequence.
            clip("0:05, Clip 1 of 2").assertIsDisplayed()
            play().assertIsEnabled()
            assertEquals(0, players.activeCount)
            assertEquals(1, players.maxActiveCount)
            assertEquals(listOf(first, second, second), resolved)
        }
    }

    @Test
    fun recordingStopsHistoryPlaybackAndOnlyAnExplicitRetryResolvesAgain() =
        withMessage(listOf(first)) { playback ->
            playFirstAndAwaitPlayback()
            val capture = startCapture(playback)
            play().assertIsNotEnabled()
            assertEquals(0, players.activeCount)
            compose.runOnIdle { capture.cancel() }
            play().assertIsEnabled()
            assertEquals(listOf(first), resolved)
            playFirstAndAwaitPlayback()
            compose.runOnIdle { checkNotNull(players.current).emitGenericError() }
            clip(compose.activity.getString(R.string.voice_play_failed)).assertIsDisplayed()
            desc(R.string.voice_retry).performClick()
            awaitPlaying(first)
            assertEquals(listOf(first, first, first), resolved)
            compose.runOnIdle { checkNotNull(players.current).emitEnded() }
            play().assertIsEnabled()
            assertEquals(0, players.activeCount)
        }

    @Test
    fun cancellingCaptureBeforePlayerDisposalNeverStartsRecording() =
        withMessage(listOf(first)) { playback ->
            playFirstAndAwaitPlayback()
            var started = false
            compose.runOnIdle {
                val capture =
                    compose.activity.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        playback.withCapture { started = true }
                    }
                assertTrue(playback.isRecording)
                capture.cancel()
            }
            play().assertIsEnabled()
            assertFalse(started)
            assertEquals(0, players.activeCount)
        }

    @Test
    fun media3ProgressAdvancesOnTicksWithoutPerFramePollingAndRecoversAfterBuffering() {
        players.defaultDurationMs = 10_000L
        withMessage(listOf(first), localSeconds = mapOf(first to 10)) {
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
            compose.mainClock.autoAdvance = false
            try {
                val readsAtSeek = player.positionReadCount
                compose.runOnUiThread { player.advancePosition(3_100L) }
                compose.mainClock.advanceTimeByFrame()
                assertEquals(readsAtSeek, player.positionReadCount)
                clip("0:02").assertIsDisplayed()
            } finally {
                compose.mainClock.autoAdvance = true
            }

            compose.mainClock.advanceTimeBy(1_000L)
            clip("0:03").assertIsDisplayed()

            // A buffering dip that recovers must keep Media3 progress updates running.
            compose.runOnIdle { player.emitBuffering() }
            compose.mainClock.advanceTimeBy(100L)
            desc(R.string.voice_loading).assertDoesNotExist()
            desc(R.string.voice_pause).assertIsEnabled()
            clip("0:03").assertIsDisplayed()
            compose.runOnIdle {
                player.emitReady(10_000L)
                player.advancePosition(6_300L)
            }
            compose.mainClock.advanceTimeBy(1_000L)
            clip("0:06").assertIsDisplayed()

            // Pausing after tick-only playback retains the elapsed position without flashing Ready.
            desc(R.string.voice_pause).performClick()
            play().assertIsEnabled()
            clip("0:06").assertIsDisplayed()
        }
    }

    @Test
    fun switchingBetweenDraftAndMessageReleasesThePreviousPlayerAndCaptureStopsBoth() {
        val local = temporary.newFile("draft.wav")
        val playback = playback()
        compose.setContent {
            CompositionLocalProvider(LocalVoicePlayback provides playback) {
                OkouTheme {
                    Column {
                        VoiceDraftPlayer(first, local, 5, enabled = true, onRetry = null)
                        VoiceMessagePlayer(listOf(second))
                    }
                }
            }
        }
        val clips = compose.onAllNodesWithTag("voice-clip").assertCountEquals(2)
        assertTrue(resolved.isEmpty())
        assertTrue(players.created.isEmpty())
        clips[0].assertWidthIsEqualTo(136.dp).performClick()
        awaitPlaying(local.name)
        assertTrue(resolved.isEmpty())
        clips[1].performClick()
        awaitPlaying(second)
        assertEquals(listOf(second), resolved)
        clips[0].performClick()
        awaitPlaying(local.name)
        val capture = startCapture(playback)
        clips[0].assertIsNotEnabled()
        clips[1].assertIsNotEnabled()
        assertEquals(0, players.activeCount)
        assertEquals(1, players.maxActiveCount)
        compose.runOnIdle { capture.cancel() }
        clips[0].assertIsEnabled()
        clips[1].assertIsEnabled()
        assertEquals(listOf(second), resolved)
        assertEquals(0, players.activeCount)
    }

    @Test
    fun backgroundBeforeTheFirstPlaybackFrameCancelsTheTap() =
        withMessage(listOf(first)) {
            val scenario = compose.activityRule.scenario
            compose.mainClock.autoAdvance = false
            try {
                play().performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
            } finally {
                compose.mainClock.autoAdvance = true
            }
            play().assertIsEnabled()
            assertTrue(resolved.isEmpty())
            assertTrue(players.created.isEmpty())
            playFirstAndAwaitPlayback()
            assertEquals(listOf(first), resolved)
        }

    @Test
    fun backgroundPauseRequiresExplicitResumeAndKeepsThePosition() =
        withMessage(listOf(first)) {
            playFirstAndAwaitPlayback()
            compose.runOnIdle { checkNotNull(players.current).seekTo(2_300L) }
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            play().assertIsEnabled()
            clip("0:02").assertIsDisplayed()
            assertEquals(0, players.activeCount)
            assertEquals(listOf(first), resolved)
            playFirstAndAwaitPlayback()
            compose.runOnIdle {
                assertEquals(2_300L, checkNotNull(players.current).currentPosition)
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
    fun pendingResolutionIsCancelledWhenTheOtherClipStarts() {
        val cancelled = CompletableDeferred<Unit>()
        val playback =
            VoicePlayback("test") { id ->
                resolved += id
                if (id == first) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                } else VoicePlaybackSource("https://example.test/$id".toHttpUrl(), null)
            }
        compose.setContent {
            CompositionLocalProvider(LocalVoicePlayback provides playback) {
                OkouTheme {
                    Column {
                        VoiceDraftPlayer(first, null, 3, enabled = true, onRetry = null)
                        VoiceMessagePlayer(listOf(second))
                    }
                }
            }
        }
        val clips = compose.onAllNodesWithTag("voice-clip")
        val loading = desc(R.string.voice_loading)
        compose.mainClock.autoAdvance = false
        try {
            clips[0].performClick()
            compose.mainClock.advanceTimeBy(100L)
            loading.assertDoesNotExist()
            desc(R.string.voice_pause).assertIsEnabled()
            clip("0:03").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(200L)
            loading.assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        assertEquals(listOf(first), resolved)
        assertTrue(players.created.isEmpty())
        clips[1].performClick()
        awaitPlaying(second)
        loading.assertDoesNotExist()
        assertTrue(cancelled.isCompleted)
        assertEquals(listOf(first, second), resolved)
        assertEquals(1, players.created.size)
    }

    @Test
    fun uploadFailureStopsLocalPlaybackAndRetryDoesNotRestartIt() {
        val local = temporary.newFile("draft.wav")
        val playback = playback()
        var uploadFailed by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalVoicePlayback provides playback) {
                OkouTheme {
                    VoiceDraftPlayer(
                        fileId = null,
                        localFile = local,
                        durationSeconds = 5,
                        enabled = true,
                        onRetry = if (uploadFailed) ({ uploadFailed = false }) else null,
                    )
                }
            }
        }
        play().performClick()
        awaitPlaying(local.name)
        compose.runOnIdle {
            checkNotNull(players.current).seekTo(2_300L)
            uploadFailed = true
        }
        val retry = desc(R.string.voice_retry).assertIsEnabled()
        assertEquals(0, players.activeCount)
        retry.performClick()
        play().assertIsEnabled()
        assertEquals(1, players.created.size)
        play().performClick()
        awaitPlaying(local.name)
        compose.runOnIdle { assertEquals(2_300L, checkNotNull(players.current).currentPosition) }
        assertTrue(resolved.isEmpty())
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
