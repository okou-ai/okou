package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.state.ArtifactPageState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ArtifactCatalogSkeletonTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun lateMountWaitsOnlyForTheRemainingReadTime() {
        val clock = TestTimeSource()
        val state =
            ArtifactCatalogState(initialReadRound = ArtifactCatalogReadRound(clock.markNow()))
        clock += 160.milliseconds
        compose.setContent {
            OkouTheme(dark = false) {
                if (rememberArtifactCatalogSkeleton(state)) Text("Loading artifacts")
            }
        }
        val skeleton = compose.onNodeWithText("Loading artifacts")

        compose.mainClock.autoAdvance = false
        try {
            skeleton.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(48)
            skeleton.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(100)
            skeleton.assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun keyAddressedSelectionPreviewRetainsItsItemOnSwitchAndReflectsModelRevocation() {
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val unavailable = MutableStateFlow<Set<String>>(emptySet())
                val model =
                    ArtifactCatalogModel(
                        api.service.artifacts,
                        unavailableThreads = unavailable,
                    ) {
                        throw AssertionError("Unexpected session failure", it)
                    }
                owners.put("artifactCatalog", model)
                model.setActive(true, showCatalog = false)
                model.select(fixture.summary.id, sourceChatId = CHAT_PERSONAL)
                var interactive by mutableStateOf(true)
                val page = ArtifactPageState()
                compose.setContent {
                    OkouTheme(dark = false) {
                        val saveLauncher = rememberArtifactSaveLauncher(model, page)
                        CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                            ArtifactSelectionPreview(
                                model = model,
                                page = page,
                                selectedId = fixture.summary.id,
                                wide = false,
                                saveLauncher = saveLauncher,
                                onBack = {},
                                backLabel = R.string.back,
                            )
                        }
                    }
                }
                compose.waitUntilExactlyOneExists(
                    hasText("Positioning: help teams", substring = true),
                    10_000,
                )

                // Switch active model selection to another artifact while keeping this preview
                // mounted as an inactive route: it keeps displaying its own key-addressed preview.
                compose.runOnIdle {
                    interactive = false
                    model.select(fixture.checklist.id, sourceChatId = CHAT_IN_PROJECT)
                }
                compose.waitUntil(10_000) {
                    compose.runOnIdle {
                        model.observePreview(fixture.checklist.id).value?.content is
                            ArtifactContent.Text
                    }
                }
                compose
                    .onNodeWithText(
                        "Positioning: help teams",
                        substring = true,
                        useUnmergedTree = true,
                    )
                    .assertExists()
                compose
                    .onNodeWithText(
                        "Check the release notes",
                        substring = true,
                        useUnmergedTree = true,
                    )
                    .assertDoesNotExist()

                // Revoking CHAT_PERSONAL through unavailableThreads immediately evicts the
                // inactive summary preview while leaving checklist intact.
                compose.runOnIdle { unavailable.value = setOf(CHAT_PERSONAL) }
                compose.waitUntil(10_000) {
                    compose.runOnIdle { model.observePreview(fixture.summary.id).value == null }
                }
                compose
                    .onNodeWithText(
                        "Positioning: help teams",
                        substring = true,
                        useUnmergedTree = true,
                    )
                    .assertDoesNotExist()
                assertNull(model.observePreview(fixture.checklist.id).value?.problem)
                assertNotNull(model.observePreview(fixture.checklist.id).value?.content)

                // Workspace-wide catalog denial also revokes the remaining preview cleanly.
                compose.runOnIdle { model.evictDeniedCatalogs() }
                compose.waitUntil(10_000) {
                    compose.runOnIdle {
                        model.observePreview(fixture.checklist.id).value?.problem ==
                            ArtifactProblem.Denied &&
                            model.observePreview(fixture.summary.id).value?.problem ==
                                ArtifactProblem.Denied
                    }
                }
            }
        } finally {
            owners.clear()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun loadingChatResourceVideoKeepsVideoViewerWhileExiting() {
        val owners = ViewModelStore()
        val videoGate = CountDownLatch(1)
        try {
            ChatListApiFixture().use { api ->
                try {
                    val fixture = ArtifactApiFixture(api, includeVideo = true)
                    fixture.install()
                    val gateDetail = AtomicBoolean(false)
                    val respond = api.commandResponse
                    api.commandResponse = { request ->
                        if (
                            gateDetail.get() &&
                                request.requestUrl?.encodedPath ==
                                    "/api/artifacts/catalog/${fixture.video.id}"
                        ) {
                            videoGate.await(10, TimeUnit.SECONDS)
                        }
                        respond(request)
                    }
                    fun newModel(key: String) =
                        ArtifactCatalogModel(api.service.artifacts) {
                                throw AssertionError("Unexpected session failure", it)
                            }
                            .also { owners.put(key, it) }
                    val firstModel = newModel("first")
                    val restoredModel = newModel("restored")
                    var activeModel = firstModel
                    var mounts = 0
                    val restoration = StateRestorationTester(compose)
                    restoration.setContent {
                        val model = remember {
                            (if (mounts++ == 0) firstModel else restoredModel).also {
                                activeModel = it
                            }
                        }
                        OkouTheme(dark = false) {
                            ChatArtifactResources(
                                model = model,
                                threadId = CHAT_PERSONAL,
                                wide = false,
                                onClose = {},
                                history = ConversationUiState(phase = HistoryPhase.Ready),
                                resourceFocusKey = null,
                                availableRelatedChats = emptyMap(),
                                threads = emptyList(),
                                onSource = {},
                                onResourceFocusTaken = {},
                                onOpenLink = { _, _ -> },
                                onOpenWorkflow = null,
                            )
                        }
                    }
                    compose.waitUntilExactlyOneExists(hasText(fixture.video.title), 10_000)
                    compose.onNodeWithText(fixture.video.title).performClick()
                    compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)

                    gateDetail.set(true)
                    restoration.emulateSavedInstanceStateRestore()
                    compose.waitUntil(10_000) {
                        activeModel.observePreview(fixture.video.id).value?.let {
                            it.item == null && it.readStartedAt != null
                        } == true
                    }
                    compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                    compose.onNodeWithTag("artifact_video_loading_skeleton").assertIsDisplayed()
                    compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()

                    compose.mainClock.autoAdvance = false
                    try {
                        compose
                            .onNodeWithContentDescription("Back to chat resources")
                            .performClick()
                        compose.mainClock.advanceTimeBy(80)
                        compose
                            .onNodeWithTag(
                                "artifact_video_loading_skeleton",
                                useUnmergedTree = true,
                            )
                            .assertExists()
                        compose
                            .onNodeWithTag("artifact_preview_loading", useUnmergedTree = true)
                            .assertDoesNotExist()
                        compose.mainClock.advanceTimeBy(250)
                    } finally {
                        compose.mainClock.autoAdvance = true
                    }
                    compose.onNodeWithTag("chat_resources_list").assertIsDisplayed()
                } finally {
                    videoGate.countDown()
                }
            }
        } finally {
            videoGate.countDown()
            owners.clear()
        }
    }

    @Test
    fun loadingPdfViewerKeepsSkeletonAcrossExitWhenPreviewClears() {
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val model =
                    ArtifactCatalogModel(api.service.artifacts) {
                        throw AssertionError("Unexpected session failure", it)
                    }
                owners.put("catalog", model)
                val clock = TestTimeSource()
                var interactive by mutableStateOf(true)
                var preview by
                    mutableStateOf<ArtifactPreviewState?>(
                        ArtifactPreviewState("pdf-1", item = null, readStartedAt = clock.markNow()),
                    )
                compose.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                            PdfViewerPage(
                                source = ViewerMediaSource.Artifact(preview, model),
                                description = "Spec PDF",
                                modifier = Modifier.fillMaxSize(),
                                active = true,
                            )
                        }
                    }
                }
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                compose.onNodeWithTag("artifact_pdf_loading_skeleton").assertIsDisplayed()

                compose.runOnIdle {
                    interactive = false
                    preview = null
                }
                compose
                    .onNodeWithTag("artifact_pdf_loading_skeleton", useUnmergedTree = true)
                    .assertExists()

                compose.runOnIdle {
                    preview =
                        ArtifactPreviewState(
                            "pdf-1",
                            item = ArtifactItem("pdf-1", "Spec PDF", ArtifactKind.Pdf, null),
                        )
                }
                compose
                    .onNodeWithTag("artifact_pdf_loading_skeleton", useUnmergedTree = true)
                    .assertExists()

                compose.runOnIdle {
                    preview =
                        ArtifactPreviewState("pdf-1", item = null, problem = ArtifactProblem.Denied)
                }
                compose
                    .onNodeWithTag("artifact_pdf_loading_skeleton", useUnmergedTree = true)
                    .assertDoesNotExist()
            }
        } finally {
            owners.clear()
        }
    }

    @Test
    fun retainedPreviewReadStartHandlesExitSyntheticFallbackAndRevocation() {
        val clock = TestTimeSource()
        val initialMark = clock.markNow()
        val refreshMark = clock.markNow()
        var interactive by mutableStateOf(true)
        var waiting by mutableStateOf(false)
        var preview by
            mutableStateOf<ArtifactPreviewState?>(
                ArtifactPreviewState(
                    "doc-1",
                    item = null,
                    content = ArtifactContent.Text("Loaded"),
                    readStartedAt = initialMark,
                ),
            )
        var observed: TimeMark? = initialMark
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                observed = rememberRetainedPreviewReadStart(preview, waiting)
            }
        }
        compose.runOnIdle { assertNull(observed) }

        // Revoking an inactive loaded preview does not synthesize a loading read start.
        compose.runOnIdle {
            interactive = false
            waiting = true
            preview = null
        }
        compose.runOnIdle { assertNull(observed) }

        // A new read start while inactive updates immediately and survives a synthetic fallback.
        compose.runOnIdle {
            preview = ArtifactPreviewState("doc-1", item = null, readStartedAt = refreshMark)
        }
        compose.runOnIdle { assertSame(refreshMark, observed) }
        compose.runOnIdle { preview = ArtifactPreviewState("doc-1", item = null) }
        compose.runOnIdle { assertSame(refreshMark, observed) }

        // Leaving the waiting state clears the retained start immediately even while inactive.
        compose.runOnIdle {
            waiting = false
            preview = ArtifactPreviewState("doc-1", item = null, problem = ArtifactProblem.Denied)
        }
        compose.runOnIdle { assertNull(observed) }
    }
}
