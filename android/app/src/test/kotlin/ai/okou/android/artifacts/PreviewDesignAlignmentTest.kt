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
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeSource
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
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
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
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

    @Test
    fun videoBufferingShowsPoliteBufferingRingOnControlsDuringInitialAndMidPlaybackRebuffering() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry(autoReady = false)
        app.mediaPlayerFactory = players.factory()
        val item = ArtifactItem("vid-buf", "Stream clip", ArtifactKind.Video, null)
        val media =
            ArtifactContent.Media(
                url = "https://cdn.example.test/stream.mp4".toHttpUrl(),
                video = true,
            )
        val playLabel = compose.activity.getString(R.string.artifact_play)
        val pauseLabel = compose.activity.getString(R.string.artifact_pause)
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
                        VideoViewerPage(
                            source =
                                ViewerMediaSource.Artifact(
                                    ArtifactPreviewState(item.id, item, content = media),
                                    model = null,
                                ),
                            description = item.title,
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
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            compose.onNodeWithContentDescription(playLabel).performClick()
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            compose.onNodeWithTag("artifact_video_controls").assertIsDisplayed()
            compose.onNodeWithContentDescription(pauseLabel).assertIsDisplayed()
            compose.onNodeWithTag("artifact_video_buffering").assertDoesNotExist()

            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
            compose
                .onNodeWithTag("artifact_video_buffering")
                .assertIsDisplayed()
                .assert(hasContentDescription(loadingLabel))
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.onNodeWithContentDescription(pauseLabel).assertIsDisplayed()

            compose.runOnIdle { checkNotNull(players.current).emitReady() }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("artifact_video_buffering").assertDoesNotExist()

            // Mid-playback/seek rebuffering shows the same delayed polite indicator on controls.
            compose.runOnIdle { checkNotNull(players.current).emitBuffering() }
            compose.mainClock.advanceTimeBy(100L)
            compose.waitForIdle()
            compose.onNodeWithTag("artifact_video_buffering").assertDoesNotExist()

            compose.mainClock.advanceTimeBy(250L)
            compose.waitForIdle()
            compose
                .onNodeWithTag("artifact_video_buffering")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.onNodeWithContentDescription(pauseLabel).assertIsDisplayed()
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    @Test
    fun hybridArtifactAudioResetsFailureOnReplacementLocalFileAndShowsLoadingSkeletonDuringLocalCheck() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val firstFile = File(temporary.root, "first.m4a").apply { writeBytes(byteArrayOf(1, 2)) }
        val secondFile = File(temporary.root, "second.m4a").apply { writeBytes(byteArrayOf(3, 4)) }
        val checkStarted = CountDownLatch(1)
        val releaseCheck = CountDownLatch(1)
        val blockingFile =
            object : File(temporary.root, "slow.m4a") {
                override fun isFile(): Boolean {
                    checkStarted.countDown()
                    releaseCheck.await(5, TimeUnit.SECONDS)
                    return true
                }

                override fun canRead(): Boolean = true
            }
        val item = ArtifactItem("aud-hybrid", "Voice memo", ArtifactKind.Audio, null)
        val localState = mutableStateOf<File?>(firstFile)
        val showSlowCheck = mutableStateOf(false)
        val playLabel = compose.activity.getString(R.string.artifact_play)
        val previewFailedLabel = compose.activity.getString(R.string.artifact_preview_unavailable)
        try {
            compose.setContent {
                val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalLifecycleOwner provides lifecycle,
                ) {
                    OkouTheme(dark = false) {
                        if (!showSlowCheck.value) {
                            AudioMediaPreview(
                                source =
                                    ViewerMediaSource.Artifact(
                                        ArtifactPreviewState(item.id, item),
                                        model = null,
                                        localFile = localState.value,
                                    ),
                                active = true,
                                paging = false,
                                problem = null,
                                mediaState = null,
                                modifier = Modifier.width(360.dp),
                            )
                        } else {
                            ArtifactPreview(
                                source =
                                    ViewerMediaSource.Artifact(
                                        ArtifactPreviewState(item.id, item),
                                        model = null,
                                        localFile = blockingFile,
                                    ),
                                position = rememberScrollState(),
                                wide = false,
                                sourceChat = null,
                                restoreSourceFocus = false,
                                onSourceFocusRestored = {},
                                onSource = {},
                                chrome = ViewerPageChrome(),
                                onBrowserLaunchFailure = null,
                                modifier = Modifier.size(360.dp, 480.dp),
                            )
                        }
                    }
                }
            }

            compose.onNodeWithContentDescription(playLabel).performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { players.current != null } }
            compose.runOnIdle { checkNotNull(players.current).emitGenericError() }
            compose.waitUntilExactlyOneExists(hasText(previewFailedLabel), 5_000)

            compose.runOnIdle { localState.value = secondFile }
            compose.waitUntilExactlyOneExists(hasContentDescription(playLabel), 5_000)
            compose.onNodeWithText(previewFailedLabel).assertDoesNotExist()

            // Slow local audio readability check shows the delayed loading skeleton (>250ms).
            compose.mainClock.autoAdvance = false
            compose.runOnUiThread {
                showSlowCheck.value = true
                Snapshot.sendApplyNotifications()
            }
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeBy(32L)
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                checkStarted.count == 0L
            }
            compose.mainClock.advanceTimeBy(100L)
            shadowOf(Looper.getMainLooper()).idle()
            compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()

            compose.mainClock.advanceTimeBy(250L)
            shadowOf(Looper.getMainLooper()).idle()
            compose
                .onNodeWithTag("artifact_preview_loading")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )

            releaseCheck.countDown()
            compose.mainClock.autoAdvance = true
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 5_000)
        } finally {
            compose.mainClock.autoAdvance = true
            releaseCheck.countDown()
            app.mediaPlayerFactory = null
        }
    }

    @Test
    fun previewSequenceKeepsAuthorizedSourceActionOnMissingAndHidesOnDeniedAcrossModes() {
        ChatListApiFixture().use { api ->
            ArtifactApiFixture(api).apply { install() }
            fun catalogDetailResponse(
                id: String,
                title: String,
                kind: String,
                filename: String,
                contentType: String,
                reference: String,
            ): MockResponse {
                val imageFields = if (kind == "image") ""","model":null,"provider":null""" else ""
                val body =
                    """{"id":"$id","title":"$title","kind":"$kind","createdAt":"2026-01-01T10:20:00.000Z","updatedAt":"2026-01-01T10:20:00.000Z","thumbnail":null,"sourceChatThreadId":"$CHAT_PERSONAL","file":{"id":"$id","filename":"$filename","contentType":"$contentType","size":40,"url":"/artifacts/$reference","previewImageUrl":null}$imageFields}"""
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(body)
            }
            val previous = api.commandResponse
            api.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath.orEmpty()
                when (path) {
                    "/api/artifacts/catalog/missing-img" ->
                        catalogDetailResponse(
                            "missing-img",
                            "Missing photo",
                            "image",
                            "missing.png",
                            "image/png",
                            "missing101.png",
                        )
                    "/api/artifacts/catalog/missing-pdf" ->
                        catalogDetailResponse(
                            "missing-pdf",
                            "Missing PDF",
                            "file",
                            "missing.pdf",
                            "application/pdf",
                            "missing102.pdf",
                        )
                    "/api/artifacts/catalog/missing-doc" ->
                        catalogDetailResponse(
                            "missing-doc",
                            "Missing doc",
                            "file",
                            "missing.md",
                            "text/markdown",
                            "missing103.md",
                        )
                    "/api/artifacts/catalog/denied-ref-img" ->
                        catalogDetailResponse(
                            "denied-ref-img",
                            "Denied ref photo",
                            "image",
                            "denied.png",
                            "image/png",
                            "denied1001.png",
                        )
                    "/api/artifacts/catalog/denied-ref-doc" ->
                        catalogDetailResponse(
                            "denied-ref-doc",
                            "Denied ref doc",
                            "file",
                            "denied.md",
                            "text/markdown",
                            "denied1002.md",
                        )
                    "/api/artifacts/catalog/denied-img",
                    "/api/artifacts/catalog/denied-doc" -> MockResponse().setResponseCode(403)
                    "/api/artifact-references/missing101.png",
                    "/api/artifact-references/missing102.pdf",
                    "/api/artifact-references/missing103.md" -> MockResponse().setResponseCode(404)
                    "/api/artifact-references/denied1001.png",
                    "/api/artifact-references/denied1002.md" -> MockResponse().setResponseCode(403)
                    else -> previous(request)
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
            val sourceThread =
                ConfirmedChat(
                    id = CHAT_PERSONAL,
                    title = "Personal chat",
                    sortAt = "2026-01-01T00:00:00Z",
                    createdAt = "2026-01-01T00:00:00Z",
                    updatedAt = "2026-01-01T00:00:00Z",
                    pinnedAt = null,
                    archived = false,
                    renamedAt = null,
                )
            val missingImage =
                ArtifactPreviewVisit(
                    threadId = CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry(
                                source = "missing-img",
                                description = "Missing photo",
                                item =
                                    ArtifactItem(
                                        "missing-img",
                                        "Missing photo",
                                        ArtifactKind.Image,
                                        null,
                                    ),
                            ),
                        ),
                    start = 0,
                )
            val missingPdf =
                ArtifactPreviewVisit(
                    threadId = CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry(
                                source = "missing-pdf",
                                description = "Missing PDF",
                                item =
                                    ArtifactItem(
                                        "missing-pdf",
                                        "Missing PDF",
                                        ArtifactKind.Pdf,
                                        null,
                                    ),
                            ),
                        ),
                    start = 0,
                )
            val missingDoc =
                ArtifactPreviewVisit(
                    threadId = CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry(
                                source = "missing-doc",
                                description = "Missing doc",
                                item =
                                    ArtifactItem(
                                        "missing-doc",
                                        "Missing doc",
                                        ArtifactKind.File,
                                        null,
                                    ),
                            ),
                        ),
                    start = 0,
                )
            val deniedRefImage =
                ArtifactPreviewVisit(
                    threadId = CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry(
                                source = "denied-ref-img",
                                description = "Denied ref photo",
                                item =
                                    ArtifactItem(
                                        "denied-ref-img",
                                        "Denied ref photo",
                                        ArtifactKind.Image,
                                        null,
                                    ),
                            ),
                        ),
                    start = 0,
                )
            val deniedRefDoc =
                ArtifactPreviewVisit(
                    threadId = CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry(
                                source = "denied-ref-doc",
                                description = "Denied ref doc",
                                item =
                                    ArtifactItem(
                                        "denied-ref-doc",
                                        "Denied ref doc",
                                        ArtifactKind.File,
                                        null,
                                    ),
                            ),
                        ),
                    start = 0,
                )
            val deniedImage =
                ArtifactPreviewVisit(
                    threadId = CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry(
                                source = "denied-img",
                                description = "Denied photo",
                                item =
                                    ArtifactItem(
                                        "denied-img",
                                        "Denied photo",
                                        ArtifactKind.Image,
                                        null,
                                    ),
                            ),
                        ),
                    start = 0,
                )
            val deniedDoc =
                ArtifactPreviewVisit(
                    threadId = CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry(
                                source = "denied-doc",
                                description = "Denied doc",
                                item =
                                    ArtifactItem(
                                        "denied-doc",
                                        "Denied doc",
                                        ArtifactKind.File,
                                        null,
                                    ),
                            ),
                        ),
                    start = 0,
                )
            val visitState = mutableStateOf(missingImage)
            val openedSources = mutableListOf<ArtifactChatSourceRequest>()

            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    OkouTheme(dark = false) {
                        ChatArtifactSequence(
                            model = model,
                            visit = visitState.value,
                            wide = false,
                            onBack = {},
                            threads = listOf(sourceThread),
                            onSource = { openedSources.add(it) },
                        )
                    }
                }
            }

            val imageActions = compose.activity.getString(R.string.artifact_image_actions)
            val moreActions = compose.activity.getString(R.string.artifact_more_actions)
            val viewSource = compose.activity.getString(R.string.artifact_view_source)
            val imageUnavailable = compose.activity.getString(R.string.artifact_image_unavailable)
            val sourceUnavailable =
                compose.activity.getString(R.string.artifact_preview_source_unavailable)
            val accessDenied = compose.activity.getString(R.string.artifact_access_denied)
            fun waitForText(text: String) {
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1
                }
            }

            // Missing Image: keeps View source conversation in overflow menu.
            waitForText(imageUnavailable)
            compose.onNodeWithContentDescription(imageActions).assertIsDisplayed().performClick()
            compose.onNodeWithText(viewSource).assertIsDisplayed().performClick()
            assertEquals(1, openedSources.size)

            // Missing PDF: keeps View source conversation in overflow menu and shows Source
            // unavailable.
            compose.runOnIdle { visitState.value = missingPdf }
            waitForText(sourceUnavailable)
            compose.onNodeWithContentDescription(moreActions).assertIsDisplayed().performClick()
            compose.onNodeWithText(viewSource).assertIsDisplayed().performClick()
            assertEquals(2, openedSources.size)

            // Missing Document: keeps inline source conversation action.
            compose.runOnIdle { visitState.value = missingDoc }
            waitForText(sourceUnavailable)
            compose.onNodeWithTag("artifact_source_conversation").assertIsDisplayed().performClick()
            assertEquals(3, openedSources.size)

            // Authorized metadata + file-reference 403 keeps View source conversation consistently
            // across Image and Document (matching Presentation and ArtifactPreviewRootTest).
            compose.runOnIdle { visitState.value = deniedRefImage }
            waitForText(imageUnavailable)
            compose.onNodeWithContentDescription(imageActions).assertIsDisplayed().performClick()
            compose.onNodeWithText(viewSource).assertIsDisplayed().performClick()
            assertEquals(4, openedSources.size)

            compose.runOnIdle { visitState.value = deniedRefDoc }
            waitForText(accessDenied)
            compose.onNodeWithTag("artifact_source_conversation").assertIsDisplayed().performClick()
            assertEquals(5, openedSources.size)

            // Catalog-level 403 clears metadata and hides View source conversation across modes.
            compose.runOnIdle { visitState.value = deniedImage }
            waitForText(imageUnavailable)
            compose.onNodeWithContentDescription(imageActions).assertDoesNotExist()
            compose.onNodeWithText(viewSource).assertDoesNotExist()

            compose.runOnIdle { visitState.value = deniedDoc }
            waitForText(accessDenied)
            compose.onNodeWithTag("artifact_source_conversation").assertDoesNotExist()
        }
    }

    @Test
    fun fullCodePageScrollsWithoutPreScrollPaddingClip() {
        val code =
            ConversationCodeSource(
                language = "kotlin",
                text = (1..30).joinToString("\n") { "val line$it = \"${"x".repeat(48)}\"" },
                closed = true,
            )
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides true) {
                OkouTheme(dark = false) {
                    Box(Modifier.size(320.dp, 400.dp)) {
                        FullCodePage(
                            source = code,
                            wide = false,
                            expanded = false,
                            back = {},
                            expand = {},
                        )
                    }
                }
            }
        }

        val pageBounds = compose.onNodeWithTag("conversation_full_code").getUnclippedBoundsInRoot()
        val toolbarBounds =
            compose.onNodeWithTag("conversation_code_toolbar").getUnclippedBoundsInRoot()
        val codeBounds =
            compose.onNodeWithTag("conversation_code_source").getUnclippedBoundsInRoot()
        val scrollContainers = compose.onAllNodes(hasScrollAction()).fetchSemanticsNodes()
        assertTrue("Expected scrollable container for FullCodePage", scrollContainers.isNotEmpty())
        val outerScrollBounds = compose.onAllNodes(hasScrollAction())[0].getUnclippedBoundsInRoot()

        assertEquals(pageBounds.left, outerScrollBounds.left)
        assertEquals(pageBounds.right, outerScrollBounds.right)
        assertEquals(toolbarBounds.bottom, outerScrollBounds.top)
        assertEquals(pageBounds.bottom, outerScrollBounds.bottom)
        assertTrue(
            "Expected code text inset inside scroll container ($codeBounds vs $outerScrollBounds)",
            codeBounds.left >= outerScrollBounds.left + 15.dp &&
                codeBounds.top >= outerScrollBounds.top + 15.dp,
        )
    }
}
