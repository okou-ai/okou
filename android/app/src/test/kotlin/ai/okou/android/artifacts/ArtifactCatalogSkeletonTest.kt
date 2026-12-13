package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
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
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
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

    @Test
    fun inactiveSelectionPreviewRetainsItsItemWhenSharedPreviewSwitchesAndReflectsRevocation() {
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val model =
                    ArtifactCatalogModel(api.service.artifacts) {
                        throw AssertionError("Unexpected session failure", it)
                    }
                owners.put("artifactCatalog", model)
                val firstItem = ArtifactItem("art-1", "First note", ArtifactKind.File, null)
                val secondItem = ArtifactItem("art-2", "Second note", ArtifactKind.File, null)
                var interactive by mutableStateOf(true)
                var catalogState by
                    mutableStateOf(
                        ArtifactCatalogState(
                            preview =
                                ArtifactPreviewState(
                                    id = firstItem.id,
                                    item = firstItem,
                                    content = ArtifactContent.Text(AnnotatedString("First body")),
                                ),
                        ),
                    )
                val page = ArtifactPageState()
                compose.setContent {
                    OkouTheme(dark = false) {
                        val saveLauncher = rememberArtifactSaveLauncher(model, page)
                        CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                            ArtifactSelectionPreview(
                                model = model,
                                state = catalogState,
                                page = page,
                                selectedId = firstItem.id,
                                wide = false,
                                saveLauncher = saveLauncher,
                                onBack = {},
                                backLabel = R.string.back,
                            )
                        }
                    }
                }
                compose.onNodeWithText("First body").assertIsDisplayed()

                compose.runOnIdle {
                    interactive = false
                    catalogState =
                        ArtifactCatalogState(
                            preview =
                                ArtifactPreviewState(
                                    id = secondItem.id,
                                    item = secondItem,
                                    content = ArtifactContent.Text(AnnotatedString("Second body")),
                                ),
                        )
                }
                compose.onNodeWithText("First body", useUnmergedTree = true).assertExists()
                compose.onNodeWithText("Second body", useUnmergedTree = true).assertDoesNotExist()

                compose.runOnIdle {
                    catalogState =
                        ArtifactCatalogState(
                            preview =
                                ArtifactPreviewState(
                                    id = firstItem.id,
                                    item = null,
                                    problem = ArtifactProblem.Denied,
                                ),
                        )
                }
                compose.onNodeWithText("First body", useUnmergedTree = true).assertDoesNotExist()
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
                        activeModel.state.value.preview?.let {
                            it.id == fixture.video.id && it.item == null && it.readStartedAt != null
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
}
