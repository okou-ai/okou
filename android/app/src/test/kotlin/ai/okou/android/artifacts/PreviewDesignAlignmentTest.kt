package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ChatAttachmentFilePreview
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ConversationInlineImage
import ai.okou.android.chat.FullCodePage
import ai.okou.android.core.ui.R as UiR
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
class PreviewDesignAlignmentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun audioBufferingKeepsControlsMountedPreservesFocusAndShowsBufferingRingAfter250ms() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry(autoReady = false)
        app.mediaPlayerFactory = players.factory()
        val item = ArtifactItem("aud-1", "Briefing", ArtifactKind.File, null)
        val audioMedia =
            ArtifactContent.Media(
                url = "https://cdn.example.test/briefing.mp3".toHttpUrl(),
                video = false,
            )
        val playLabel = compose.activity.getString(R.string.artifact_play)
        val pauseLabel = compose.activity.getString(R.string.artifact_pause)
        val sliderLabel = compose.activity.getString(R.string.artifact_play_media)
        val loadingLabel = compose.activity.getString(R.string.artifact_preview_loading)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalLifecycleOwner provides lifecycle,
                ) {
                    OkouTheme(dark = false) {
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            AudioArtifactPreview(
                                source =
                                    ViewerMediaSource.Artifact(
                                        ArtifactPreviewState(item.id, item, content = audioMedia),
                                        model = null,
                                    ),
                                active = true,
                                playerOpened = remember { mutableStateOf(false) },
                                playbackPosition = remember { mutableLongStateOf(0L) },
                                onPlaybackFailure = {},
                            )
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            compose.onNodeWithContentDescription(playLabel).performClick()
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            val pauseButton = compose.onNodeWithContentDescription(pauseLabel)
            pauseButton.assertIsDisplayed()
            pauseButton.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            pauseButton.assertIsFocused()
            val boundsBefore =
                compose.onNodeWithTag("artifact_audio_player").getUnclippedBoundsInRoot()
            compose.onNodeWithTag("artifact_audio_buffering").assertDoesNotExist()

            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
            compose
                .onNodeWithTag("artifact_audio_buffering")
                .assertIsDisplayed()
                .assert(hasContentDescription(loadingLabel))
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            val bufferingNode =
                compose.onNodeWithTag("artifact_audio_buffering").fetchSemanticsNode()
            val pauseNode = pauseButton.fetchSemanticsNode()
            val slotSiblings = checkNotNull(pauseNode.parent).children.map { it.id }
            assertTrue(
                "Expected buffering indicator behind Play/Pause for TalkBack Explore-by-Touch",
                slotSiblings.indexOf(bufferingNode.id) in
                    0 until slotSiblings.indexOf(pauseNode.id),
            )
            pauseButton.assertIsDisplayed().assertIsFocused()
            compose.onNodeWithContentDescription(sliderLabel).assertIsDisplayed()
            val boundsDuring =
                compose.onNodeWithTag("artifact_audio_player").getUnclippedBoundsInRoot()
            assertEquals(boundsBefore, boundsDuring)

            pauseButton.performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertFalse(checkNotNull(players.current).playWhenReady)
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    @Test
    fun videoEdgeOverlayRendersAboveControlsBarWithoutOverlapAt200PercentFontScale() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry(defaultDurationMs = 3_723_000L)
        app.mediaPlayerFactory = players.factory()
        val item = ArtifactItem("vid-edge", "Long clip", ArtifactKind.Video, null)
        val media =
            ArtifactContent.Media(
                url = "https://cdn.example.test/clip.mp4".toHttpUrl(),
                video = true,
            )
        val playLabel = compose.activity.getString(R.string.artifact_play)
        val pauseLabel = compose.activity.getString(R.string.artifact_pause)
        try {
            compose.setContent {
                val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalLifecycleOwner provides lifecycle,
                    LocalDensity provides Density(baseDensity.density, fontScale = 2.0f),
                ) {
                    OkouTheme(dark = false) {
                        VideoViewerPage(
                            source =
                                ViewerMediaSource.Artifact(
                                    ArtifactPreviewState(item.id, item, content = media),
                                    model = null,
                                ),
                            description = item.title,
                            modifier = Modifier.size(320.dp, 640.dp),
                            active = true,
                            paging = false,
                            autoPlay = false,
                            playerOpened = remember { mutableStateOf(false) },
                            playbackPosition = remember { mutableLongStateOf(0L) },
                            chrome =
                                ViewerPageChrome(
                                    edgeOverlay = {
                                        Box(
                                            Modifier.align(Alignment.BottomEnd)
                                                .padding(16.dp)
                                                .size(32.dp)
                                                .testTag("video_edge_probe"),
                                        )
                                    },
                                ),
                        )
                    }
                }
            }
            compose.onNodeWithContentDescription(playLabel).performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription(pauseLabel), 5_000)

            val edgeBounds = compose.onNodeWithTag("video_edge_probe").getUnclippedBoundsInRoot()
            val controlsBounds =
                compose.onNodeWithTag("artifact_video_controls").getUnclippedBoundsInRoot()
            assertTrue(
                "Expected edge overlay above controls ($edgeBounds vs $controlsBounds)",
                edgeBounds.bottom <= controlsBounds.top + 1.dp,
            )
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    @Test
    fun chatArtifactLinkPreviewPopulatesCenteredScopeTitleAcrossEntryTypes() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            val linkState = mutableStateOf(fixture.summary.id)
            val threadState = mutableStateOf<String?>(null)
            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme(dark = false) {
                        ChatArtifactLinkPreview(
                            model = model,
                            link = linkState.value,
                            wide = false,
                            onClose = {},
                            threadId = threadState.value,
                        )
                    }
                }
            }
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertIsDisplayed()
                .assertTextEquals(compose.activity.getString(R.string.artifact_title))

            compose.runOnIdle { threadState.value = CHAT_PERSONAL }
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertTextEquals(compose.activity.getString(R.string.artifact_scope_reply_content))

            compose.runOnIdle {
                linkState.value =
                    ChatAttachmentReference("att-1", "report.txt", "text/plain")
                        .attachmentPreviewId()
            }
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertTextEquals(compose.activity.getString(R.string.chat_attachments))
        }
    }

    @Test
    fun documentLinkedArtifactOverlaySetsArtifactsScopeTitle() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                    MockResponse().setBody("[Checklist](/artifacts/checklist1.md)")
                } else {
                    previous(request)
                }
            }
            val model = compose.runOnUiThread {
                ViewModelProvider(
                    compose.activity,
                    viewModelFactory {
                        initializer {
                            ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                        }
                    },
                )[ArtifactCatalogModel::class.java]
            }
            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme(dark = false) {
                        ChatArtifactLinkPreview(
                            model = model,
                            link = fixture.summary.id,
                            wide = false,
                            onClose = {},
                            threadId = CHAT_PERSONAL,
                        )
                    }
                }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasText("Checklist")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Checklist").performFirstLinkClick()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose
                    .onAllNodes(hasText("Check the release notes"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertIsDisplayed()
                .assertTextEquals(compose.activity.getString(R.string.artifact_title))
        }
    }

    @Test
    fun chatAttachmentFilePreviewReportsOpenWithFailureInSnackbarWithoutBodyError() {
        val attachmentsDir = File(compose.activity.cacheDir, "chat-attachments").apply { mkdirs() }
        val archive = File(attachmentsDir, "bundle.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val appShadow = shadowOf(ApplicationProvider.getApplicationContext<TestOkouApplication>())
        appShadow.checkActivities(true)
        try {
            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme(dark = false) {
                        ChatAttachmentFilePreview(
                            filename = "bundle.bin",
                            contentType = "application/octet-stream",
                            size = archive.length(),
                            file = LocalFileState.Ready(archive),
                            close = {},
                        )
                    }
                }
            }
            val openLabel = compose.activity.getString(R.string.chat_attachment_open)
            val saveLabel = compose.activity.getString(R.string.chat_attachment_save)
            val openFailedLabel = compose.activity.getString(R.string.chat_attachment_open_failed)
            val unavailableLabel =
                compose.activity.getString(R.string.chat_attachment_preview_unavailable)

            compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
            compose.waitUntilExactlyOneExists(hasText(openFailedLabel), 5_000)
            compose.onNodeWithText(unavailableLabel).assertDoesNotExist()
            compose.onNodeWithText(openLabel).assertIsEnabled()
            compose.onNodeWithText(saveLabel).assertIsEnabled()
        } finally {
            appShadow.checkActivities(false)
            archive.delete()
        }
    }

    @Test
    fun fullCodePageStaysSilentBefore250msThenShowsStaticSkeletonWithAccessibleLabel() {
        val loadingLabel = compose.activity.getString(R.string.conversation_code_loading)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    FullCodePage(
                        source = null,
                        wide = false,
                        expanded = false,
                        back = {},
                        expand = {},
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(200L)
        compose.waitForIdle()
        compose.onNodeWithTag("conversation_full_code_loading").assertDoesNotExist()
        compose.onNodeWithText(loadingLabel).assertDoesNotExist()

        compose.mainClock.advanceTimeBy(100L)
        compose.waitForIdle()
        compose
            .onNodeWithTag("conversation_full_code_loading")
            .assertIsDisplayed()
            .assert(hasContentDescription(loadingLabel))
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.LiveRegion,
                    LiveRegionMode.Polite,
                ),
            )
        compose.onNodeWithText(loadingLabel).assertDoesNotExist()
    }

    @Test
    fun imageViewerToolbarShowsOverflowMenuWhenOnlyShareIsProvided() {
        var shared = false
        val actionsLabel = compose.activity.getString(R.string.artifact_image_actions)
        val shareLabel = compose.activity.getString(R.string.artifact_share_image)
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    ImageViewerToolbar(
                        backLabel = UiR.string.back,
                        onBack = {},
                        wide = false,
                        expanded = false,
                        onExpand = null,
                        saveEnabled = true,
                        onSave = null,
                        onShare = { shared = true },
                        onSource = null,
                        links = null,
                        scopeTitle = "Images",
                    )
                }
            }
        }
        compose.onNodeWithContentDescription(actionsLabel).assertIsDisplayed().performClick()
        compose.onNodeWithText(shareLabel).assertIsDisplayed().performClick()
        assertTrue(shared)
    }

    @Test
    fun narrowInlineImageFrameShowsShortLoadingCaptionAndFullStateDescription() {
        ChatListApiFixture().use { api ->
            val gate = CountDownLatch(1)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath?.contains("artifact") == true) {
                    gate.await(10, TimeUnit.SECONDS)
                    MockResponse().setResponseCode(503)
                } else {
                    previous(request)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val images =
                    InlineArtifactImages(api.service.artifacts, scope) {
                        ArtifactProblem.Temporary
                    }
                val actions =
                    ChatArtifactActions(
                        open = { _, _ -> },
                        restoreKey = null,
                        restored = {},
                        images = images,
                        threadId = CHAT_PERSONAL,
                    )
                compose.setContent {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        OkouTheme(dark = false) {
                            Box(Modifier.width(140.dp)) {
                                ConversationInlineImage(
                                    alt = "Diagram",
                                    source = "/artifacts/slowimg001.png",
                                    outerLink = null,
                                    focusKey = "img-narrow",
                                    artifacts = actions,
                                    links = null,
                                    find = null,
                                )
                            }
                        }
                    }
                }
                val shortLoading = compose.activity.getString(R.string.inline_image_loading_short)
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(hasText(shortLoading), useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .size == 1
                }
                compose.onNodeWithText(shortLoading, useUnmergedTree = true).assertIsDisplayed()
                compose
                    .onNodeWithText(
                        compose.activity.getString(R.string.inline_image_loading),
                        useUnmergedTree = true,
                    )
                    .assertDoesNotExist()
                compose
                    .onNodeWithContentDescription("Diagram")
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            compose.activity.getString(R.string.inline_image_loading),
                        ),
                    )
            } finally {
                gate.countDown()
                scope.cancel()
            }
        }
    }

    @Test
    fun videoViewerRecoversOnReplacementLocalFileAndUsesVideoUnavailableForUnavailableProblem() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val firstFile = File(temporary.root, "first.mp4").apply { writeBytes(byteArrayOf(1, 2)) }
        val secondFile = File(temporary.root, "second.mp4").apply { writeBytes(byteArrayOf(3, 4)) }
        val sourceState =
            mutableStateOf<ViewerMediaSource>(
                ViewerMediaSource.Local(LocalFileState.Ready(firstFile)),
            )
        val playLabel = compose.activity.getString(R.string.artifact_play)
        val previewFailedLabel = compose.activity.getString(R.string.artifact_preview_unavailable)
        val videoUnavailableLabel = compose.activity.getString(R.string.inline_video_unavailable)
        try {
            compose.setContent {
                val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalLifecycleOwner provides lifecycle,
                ) {
                    OkouTheme(dark = false) {
                        VideoViewerPage(
                            source = sourceState.value,
                            description = "Demo clip",
                            modifier = Modifier.size(360.dp, 640.dp),
                            active = true,
                            paging = false,
                            autoPlay = false,
                            playerOpened = remember { mutableStateOf(false) },
                            playbackPosition = remember { mutableLongStateOf(0L) },
                        )
                    }
                }
            }
            compose.onNodeWithContentDescription(playLabel).performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { players.current != null } }
            compose.runOnIdle { checkNotNull(players.current).emitGenericError() }
            compose.waitUntilExactlyOneExists(hasText(previewFailedLabel), 5_000)

            compose.runOnIdle {
                sourceState.value = ViewerMediaSource.Local(LocalFileState.Ready(secondFile))
            }
            compose.waitUntilExactlyOneExists(hasContentDescription(playLabel), 5_000)
            compose.onNodeWithText(previewFailedLabel).assertDoesNotExist()

            val item = ArtifactItem("vid-unavail", "Expired video", ArtifactKind.Video, null)
            compose.runOnIdle {
                sourceState.value =
                    ViewerMediaSource.Artifact(
                        ArtifactPreviewState(
                            item.id,
                            item,
                            problem = ArtifactProblem.Unavailable,
                        ),
                        model = null,
                    )
            }
            compose.waitUntilExactlyOneExists(hasText(videoUnavailableLabel), 5_000)
        } finally {
            app.mediaPlayerFactory = null
        }
    }
}
