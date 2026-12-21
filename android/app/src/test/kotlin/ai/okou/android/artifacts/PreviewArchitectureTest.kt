package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.jsonResponse
import ai.okou.android.markContentReadStart
import ai.okou.android.runWithManualClock
import ai.okou.android.state.ArtifactPageState
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import com.github.panpf.zoomimage.compose.rememberZoomState
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class PreviewArchitectureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private fun <T> onIdle(block: () -> T): T = compose.runOnIdle(block)

    private fun setInteractiveContent(
        interactive: () -> Boolean = { true },
        lifecycle: TestLifecycleOwner? = null,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            OkouTheme(dark = false) {
                val providers = buildList {
                    add(LocalDestinationInteractive provides interactive())
                    if (lifecycle != null) add(LocalLifecycleOwner provides lifecycle)
                }
                CompositionLocalProvider(*providers.toTypedArray(), content = content)
            }
        }
    }

    private fun createCatalogModel(owners: ViewModelStore, key: String, api: ChatListApiFixture) =
        ArtifactCatalogModel(api.service.artifacts) {
                throw AssertionError("Unexpected session failure", it)
            }
            .also { owners.put(key, it) }

    @Test
    fun rememberReadableFileStateResolvesOffMainThreadAcrossLifecycles() {
        val existing = temporary.newFile("ready.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val missing = File(temporary.root, "missing.png")
        val fileState = mutableStateOf<File?>(null)
        val interactive = mutableStateOf(false)
        val lifecycle = TestLifecycleOwner(Lifecycle.State.STARTED)
        var observed: LocalFileState? = LocalFileState.Unavailable
        setInteractiveContent(interactive = { interactive.value }, lifecycle = lifecycle) {
            observed = rememberReadableFileState(fileState.value)
        }
        compose.waitForIdle()
        assertNull(observed)

        // Neighbor pages and STARTED windows still resolve local readability off-main-thread.
        onIdle { fileState.value = existing }
        compose.waitUntil(5_000) { onIdle { observed == LocalFileState.Ready(existing) } }

        onIdle {
            interactive.value = true
            lifecycle.currentState = Lifecycle.State.RESUMED
            fileState.value = missing
        }
        compose.waitUntil(5_000) { onIdle { observed == LocalFileState.Unavailable } }
    }

    @Test
    fun browserReturnFocusHandlesReturnResetKeyAndLaunchFailure() {
        val enabled = mutableStateOf(true)
        val hasBrowserUrl = mutableStateOf(true)
        val resetKey = mutableStateOf<String?>("slides-1")
        val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
        lateinit var focus: BrowserReturnFocus
        setInteractiveContent(lifecycle = lifecycle) {
            focus =
                rememberBrowserReturnFocus(
                    enabled.value,
                    hasBrowserUrl.value,
                    resetKey = resetKey.value,
                )
        }

        val url = "https://slides.okou.app/deck".toHttpUrl()
        fun step(update: () -> Unit) {
            onIdle(update)
            compose.waitForIdle()
        }
        fun launch(onFailure: (() -> Unit)? = null) = onIdle {
            focus.launch(compose.activity, url, onLaunchFailure = onFailure)
        }

        launch()
        assertEquals(
            Intent.ACTION_VIEW,
            checkNotNull(shadowOf(compose.activity).nextStartedActivity).action,
        )
        assertTrue(focus.restorePending)
        assertFalse(focus.returned)

        // Transient null resetKey (e.g. while preview reloads) preserves pending browser return.
        step {
            lifecycle.currentState = Lifecycle.State.STARTED
            hasBrowserUrl.value = false
            resetKey.value = null
        }
        assertTrue(focus.restorePending)

        step { lifecycle.currentState = Lifecycle.State.RESUMED }
        assertTrue(focus.returned)
        assertFalse(focus.shouldRestore(hasAction = false))
        assertTrue(focus.shouldRestore(hasAction = true))

        // Consuming clears both flags.
        step {
            resetKey.value = "slides-1"
            hasBrowserUrl.value = true
            focus.consume()
        }
        assertFalse(focus.returned)
        assertFalse(focus.restorePending)

        // Switching to a different resetKey clears stale pending return.
        launch()
        assertTrue(focus.restorePending)
        step { resetKey.value = "slides-2" }
        assertFalse(focus.restorePending)
        assertFalse(focus.returned)

        // Disabling clears pending return.
        launch()
        assertTrue(focus.restorePending)
        step { enabled.value = false }
        assertFalse(focus.restorePending)

        // Launch failure clears restorePending and reports failure.
        step { enabled.value = true }
        var failures = 0
        val appShadow = shadowOf(compose.activity.application)
        appShadow.checkActivities(true)
        try {
            launch { failures++ }
            compose.waitForIdle()
            assertEquals(1, failures)
            assertFalse(focus.restorePending)
        } finally {
            appShadow.checkActivities(false)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun standaloneAudioPreviewPreservesOpenedAndPositionAcrossReloadRestore() {
        val app = compose.activity.application as TestOkouApplication
        val previousFactory = app.mediaPlayerFactory
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val owners = ViewModelStore()
        val audioGate = CountDownLatch(1)
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api, includeVideo = true)
                fixture.install()
                val videoId = fixture.video.id
                val audioUrl = api.server.url("/artifact-bytes/standalone.mp3").toString()
                val gateDetail = AtomicBoolean(false)
                val respond = api.commandResponse
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/$videoId") {
                        if (gateDetail.get()) audioGate.await(10, TimeUnit.SECONDS)
                        val body = JSONObject(checkNotNull(respond(request)?.getBody()).readUtf8())
                        body
                            .getJSONObject("file")
                            .put("url", audioUrl)
                            .put("filename", "walkthrough.mp3")
                            .put("contentType", "audio/mpeg")
                        jsonResponse(body.toString())
                    } else respond(request)
                }
                val firstModel = createCatalogModel(owners, "first", api)
                val restoredModel = createCatalogModel(owners, "restored", api)
                firstModel.setActive(true, showCatalog = false)
                firstModel.select(videoId)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                val page = ArtifactPageState()
                var mounts = 0
                val restoration = StateRestorationTester(compose)
                restoration.setContent {
                    val model = remember { if (mounts++ == 0) firstModel else restoredModel }
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalDestinationInteractive provides true,
                            LocalLifecycleOwner provides lifecycle,
                        ) {
                            ArtifactSelectionPreview(
                                model = model,
                                page = page,
                                selectedId = videoId,
                                wide = false,
                                saveLauncher = rememberArtifactSaveLauncher(model, page),
                                onBack = {},
                                backLabel = UiR.string.okou_back,
                                openingMode = ArtifactPreviewMode.Standard,
                            )
                        }
                    }
                }
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 10_000)
                compose.onNodeWithContentDescription("Play").performClick()
                compose.waitUntil(10_000) { onIdle { players.current != null } }
                val initial = checkNotNull(onIdle { players.current })
                onIdle {
                    initial.pause()
                    initial.seekTo(4_500L)
                }
                compose.waitForIdle()
                assertEquals(4_500L, onIdle { initial.currentPosition })
                onIdle { lifecycle.currentState = Lifecycle.State.STARTED }
                compose.waitForIdle()

                gateDetail.set(true)
                restoredModel.setActive(true, showCatalog = false)
                restoredModel.select(videoId)
                restoration.emulateSavedInstanceStateRestore()
                onIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
                compose.waitUntil(10_000) {
                    onIdle {
                        restoredModel.observePreview(videoId).value?.let {
                            it.content == null && it.readStartedAt != null
                        } == true
                    }
                }
                compose.onNodeWithTag("artifact_audio_player").assertDoesNotExist()
                assertTrue(initial.released)

                audioGate.countDown()
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 10_000)
                compose.waitUntil(10_000) { onIdle { players.current != null } }
                assertEquals(4_500L, onIdle { players.current?.currentPosition })
            }
        } finally {
            app.mediaPlayerFactory = previousFactory
            audioGate.countDown()
            owners.clear()
        }
    }

    @Test
    fun hybridArtifactImageFallsBackToReadStartSkeletonWhenLocalFileIsUnavailable() {
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val model = createCatalogModel(owners, "artifactCatalog", api)
                val clock = TestTimeSource()
                val elapsedStart = markContentReadStart(clock)
                clock += ContentReadFeedbackDelayMillis.milliseconds
                val freshStart = markContentReadStart(clock)
                val missing = File(temporary.root, "missing-photo.png")
                val preview =
                    mutableStateOf(ArtifactPreviewState("photo-1", null, readStartedAt = null))
                setInteractiveContent {
                    Surface(Modifier.size(320.dp, 300.dp)) {
                        ImageViewerPage(
                            ViewerMediaSource.Artifact(preview.value, model, missing),
                            "Photo",
                            rememberZoomState(),
                            null,
                            Modifier,
                            0f,
                        )
                    }
                }
                val skeleton = compose.onNodeWithTag("artifact_image_loading_skeleton")
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodesWithTag("artifact_image_loading_skeleton")
                        .fetchSemanticsNodes()
                        .isEmpty()
                }
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                skeleton.assertDoesNotExist()

                compose.runWithManualClock {
                    fun updateReadStart(readStartedAt: TimeMark) {
                        onIdle {
                            Snapshot.withMutableSnapshot {
                                preview.value =
                                    ArtifactPreviewState(
                                        "photo-1",
                                        null,
                                        readStartedAt = readStartedAt,
                                    )
                            }
                        }
                        compose.mainClock.advanceTimeByFrame()
                    }
                    updateReadStart(elapsedStart)
                    skeleton.assertIsDisplayed()

                    updateReadStart(freshStart)
                    skeleton.assertDoesNotExist()
                    compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                    skeleton.assertIsDisplayed()
                }
            }
        } finally {
            owners.clear()
        }
    }
}
