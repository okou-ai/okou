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
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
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

    private fun string(resId: Int): String = compose.activity.getString(resId)

    private fun withMediaPlayers(
        players: FakeMediaPlayerRegistry = FakeMediaPlayerRegistry(),
        manualClock: Boolean = false,
        block: (FakeMediaPlayerRegistry) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        app.mediaPlayerFactory = players.factory()
        if (manualClock) compose.mainClock.autoAdvance = false
        try {
            block(players)
        } finally {
            if (manualClock) compose.mainClock.autoAdvance = true
            app.mediaPlayerFactory = null
        }
    }

    private fun setInteractiveContent(
        withLifecycle: Boolean = false,
        fontScale: Float? = null,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            val lifecycle =
                if (withLifecycle) remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
                else null
            val density =
                if (fontScale != null) {
                    Density(LocalDensity.current.density, fontScale = fontScale)
                } else {
                    null
                }
            val providers = buildList {
                add(LocalDestinationInteractive provides true)
                if (lifecycle != null) add(LocalLifecycleOwner provides lifecycle)
                if (density != null) add(LocalDensity provides density)
            }
            CompositionLocalProvider(*providers.toTypedArray()) {
                OkouTheme(dark = false, content = content)
            }
        }
    }

    private fun activityCatalogModel(api: ChatListApiFixture): ArtifactCatalogModel =
        compose.runOnUiThread {
            ViewModelProvider(
                compose.activity,
                viewModelFactory {
                    initializer {
                        ArtifactCatalogModel(api.service.artifacts, sessionFailure = {})
                    }
                },
            )[ArtifactCatalogModel::class.java]
        }

    private fun assertPoliteLiveRegion(tag: String, contentDescription: String? = null) {
        compose
            .onNodeWithTag(tag)
            .assertIsDisplayed()
            .apply {
                if (contentDescription != null) assert(hasContentDescription(contentDescription))
            }
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )
    }

    private fun advanceAndIdle(millis: Long) {
        compose.mainClock.advanceTimeBy(millis)
        compose.waitForIdle()
    }

    @Test
    fun audioBufferingKeepsControlsMountedPreservesFocusAndShowsBufferingRingAfter250ms() =
        withMediaPlayers(FakeMediaPlayerRegistry(autoReady = false), manualClock = true) { players
            ->
            val item = ArtifactItem("aud-1", "Briefing", ArtifactKind.File, null)
            val audioMedia =
                ArtifactContent.Media(
                    url = "https://cdn.example.test/briefing.mp3".toHttpUrl(),
                    video = false,
                )
            setInteractiveContent(withLifecycle = true) {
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
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
            advanceAndIdle(100L)
            val pauseButton =
                compose.onNodeWithContentDescription(string(MediaR.string.artifact_pause))
            pauseButton.assertIsDisplayed()
            pauseButton.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            pauseButton.assertIsFocused()
            val boundsBefore =
                compose.onNodeWithTag("artifact_audio_player").getUnclippedBoundsInRoot()
            compose.onNodeWithTag("artifact_audio_buffering").assertDoesNotExist()

            advanceAndIdle(250L)
            assertPoliteLiveRegion(
                "artifact_audio_buffering",
                string(MediaR.string.artifact_preview_loading),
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
            compose
                .onNodeWithContentDescription(string(MediaR.string.artifact_play_media))
                .assertIsDisplayed()
            assertEquals(
                boundsBefore,
                compose.onNodeWithTag("artifact_audio_player").getUnclippedBoundsInRoot(),
            )

            pauseButton.performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertFalse(checkNotNull(players.current).playWhenReady)
        }

    @Test
    fun videoEdgeOverlayRendersAboveControlsBarWithoutOverlapAt200PercentFontScale() =
        withMediaPlayers(FakeMediaPlayerRegistry(defaultDurationMs = 3_723_000L)) { _ ->
            val item = ArtifactItem("vid-edge", "Long clip", ArtifactKind.Video, null)
            val media =
                ArtifactContent.Media(
                    url = "https://cdn.example.test/clip.mp4".toHttpUrl(),
                    video = true,
                )
            setInteractiveContent(withLifecycle = true, fontScale = 2.0f) {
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
            compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
            compose.waitUntilExactlyOneExists(
                hasContentDescription(string(MediaR.string.artifact_pause)),
                5_000,
            )

            val edgeBounds = compose.onNodeWithTag("video_edge_probe").getUnclippedBoundsInRoot()
            val controlsBounds =
                compose.onNodeWithTag("artifact_video_controls").getUnclippedBoundsInRoot()
            assertTrue(
                "Expected edge overlay above controls ($edgeBounds vs $controlsBounds)",
                edgeBounds.bottom <= controlsBounds.top + 1.dp,
            )
        }

    @Test
    fun chatArtifactLinkPreviewPopulatesCenteredScopeTitleAcrossEntryTypes() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val model = activityCatalogModel(api)
            val linkState = mutableStateOf(fixture.summary.id)
            val threadState = mutableStateOf<String?>(null)
            setInteractiveContent {
                ChatArtifactLinkPreview(
                    model = model,
                    link = linkState.value,
                    wide = false,
                    onClose = {},
                    threadId = threadState.value,
                )
            }
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertIsDisplayed()
                .assertTextEquals(string(R.string.artifact_title))

            compose.runOnIdle { threadState.value = CHAT_PERSONAL }
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertTextEquals(string(R.string.artifact_scope_reply_content))

            compose.runOnIdle {
                linkState.value =
                    ChatAttachmentReference("att-1", "report.txt", "text/plain")
                        .attachmentPreviewId()
            }
            compose
                .onNodeWithTag("artifact_preview_scope_title")
                .assertTextEquals(string(R.string.chat_attachments))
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
            val model = activityCatalogModel(api)
            setInteractiveContent {
                ChatArtifactLinkPreview(
                    model = model,
                    link = fixture.summary.id,
                    wide = false,
                    onClose = {},
                    threadId = CHAT_PERSONAL,
                )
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
                .assertTextEquals(string(R.string.artifact_title))
        }
    }

    @Test
    fun chatAttachmentFilePreviewReportsOpenWithFailureInSnackbarWithoutBodyError() {
        val attachmentsDir = File(compose.activity.cacheDir, "chat-attachments").apply { mkdirs() }
        val archive = File(attachmentsDir, "bundle.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val appShadow = shadowOf(ApplicationProvider.getApplicationContext<TestOkouApplication>())
        appShadow.checkActivities(true)
        try {
            setInteractiveContent {
                ChatAttachmentFilePreview(
                    filename = "bundle.bin",
                    contentType = "application/octet-stream",
                    size = archive.length(),
                    file = LocalFileState.Ready(archive),
                    close = {},
                )
            }
            val openLabel = string(R.string.chat_attachment_open)
            compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
            compose.waitUntilExactlyOneExists(
                hasText(string(R.string.chat_attachment_open_failed)),
                5_000,
            )
            compose
                .onNodeWithText(string(R.string.chat_attachment_preview_unavailable))
                .assertDoesNotExist()
            compose.onNodeWithText(openLabel).assertIsEnabled()
            compose.onNodeWithText(string(R.string.chat_attachment_save)).assertIsEnabled()
        } finally {
            appShadow.checkActivities(false)
            archive.delete()
        }
    }

    @Test
    fun fullCodePageStaysSilentBefore250msThenShowsStaticSkeletonWithAccessibleLabel() {
        val loadingLabel = string(R.string.conversation_code_loading)
        compose.mainClock.autoAdvance = false
        try {
            setInteractiveContent {
                FullCodePage(
                    source = null,
                    wide = false,
                    expanded = false,
                    back = {},
                    expand = {},
                )
            }
            advanceAndIdle(200L)
            compose.onNodeWithTag("conversation_full_code_loading").assertDoesNotExist()
            compose.onNodeWithText(loadingLabel).assertDoesNotExist()

            advanceAndIdle(100L)
            assertPoliteLiveRegion("conversation_full_code_loading", loadingLabel)
            compose.onNodeWithText(loadingLabel).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun imageViewerToolbarShowsOverflowMenuWhenOnlyShareIsProvided() {
        var shared = false
        setInteractiveContent {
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
        compose
            .onNodeWithContentDescription(string(MediaR.string.artifact_image_actions))
            .assertIsDisplayed()
            .performClick()
        compose
            .onNodeWithText(string(MediaR.string.artifact_share_image))
            .assertIsDisplayed()
            .performClick()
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
                    InlineArtifactImages(api.service.artifacts, scope) { ArtifactProblem.Temporary }
                val actions =
                    ChatArtifactActions(
                        open = { _, _ -> },
                        restoreKey = null,
                        restored = {},
                        images = images,
                        threadId = CHAT_PERSONAL,
                    )
                setInteractiveContent {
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
                val shortLoading = string(R.string.inline_image_loading_short)
                val fullLoading = string(R.string.inline_image_loading)
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(hasText(shortLoading), useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .size == 1
                }
                compose.onNodeWithText(shortLoading, useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithText(fullLoading, useUnmergedTree = true).assertDoesNotExist()
                compose
                    .onNodeWithContentDescription("Diagram")
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            fullLoading,
                        ),
                    )
            } finally {
                gate.countDown()
                scope.cancel()
            }
        }
    }

    @Test
    fun videoViewerRecoversOnReplacementLocalFileAndUsesVideoUnavailableForUnavailableProblem() =
        withMediaPlayers { players ->
            val firstFile =
                File(temporary.root, "first.mp4").apply { writeBytes(byteArrayOf(1, 2)) }
            val secondFile =
                File(temporary.root, "second.mp4").apply { writeBytes(byteArrayOf(3, 4)) }
            val sourceState =
                mutableStateOf<ViewerMediaSource>(
                    ViewerMediaSource.Local(LocalFileState.Ready(firstFile)),
                )
            val playLabel = string(MediaR.string.artifact_play)
            val previewFailedLabel = string(MediaR.string.artifact_preview_unavailable)
            setInteractiveContent(withLifecycle = true) {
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
                        ArtifactPreviewState(item.id, item, problem = ArtifactProblem.Unavailable),
                        model = null,
                    )
            }
            compose.waitUntilExactlyOneExists(
                hasText(string(MediaR.string.inline_video_unavailable)),
                5_000,
            )
        }

    @Test
    fun videoBufferingShowsPoliteBufferingRingOnControlsDuringInitialAndMidPlaybackRebuffering() =
        withMediaPlayers(FakeMediaPlayerRegistry(autoReady = false), manualClock = true) { players
            ->
            val item = ArtifactItem("vid-buf", "Stream clip", ArtifactKind.Video, null)
            val media =
                ArtifactContent.Media(
                    url = "https://cdn.example.test/stream.mp4".toHttpUrl(),
                    video = true,
                )
            val pauseLabel = string(MediaR.string.artifact_pause)
            setInteractiveContent(withLifecycle = true) {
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
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            compose.onNodeWithContentDescription(string(MediaR.string.artifact_play)).performClick()
            advanceAndIdle(100L)
            compose.onNodeWithTag("artifact_video_controls").assertIsDisplayed()
            compose.onNodeWithContentDescription(pauseLabel).assertIsDisplayed()
            compose.onNodeWithTag("artifact_video_buffering").assertDoesNotExist()

            advanceAndIdle(250L)
            assertPoliteLiveRegion(
                "artifact_video_buffering",
                string(MediaR.string.artifact_preview_loading),
            )
            compose.onNodeWithContentDescription(pauseLabel).assertIsDisplayed()

            compose.runOnIdle { checkNotNull(players.current).emitReady() }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("artifact_video_buffering").assertDoesNotExist()

            // Mid-playback/seek rebuffering shows the same delayed polite indicator on controls.
            compose.runOnIdle { checkNotNull(players.current).emitBuffering() }
            advanceAndIdle(100L)
            compose.onNodeWithTag("artifact_video_buffering").assertDoesNotExist()

            advanceAndIdle(250L)
            assertPoliteLiveRegion("artifact_video_buffering")
            compose.onNodeWithContentDescription(pauseLabel).assertIsDisplayed()
        }

    @Test
    fun hybridArtifactAudioResetsFailureOnReplacementLocalFileAndShowsLoadingSkeletonDuringLocalCheck() =
        withMediaPlayers { players ->
            val firstFile =
                File(temporary.root, "first.m4a").apply { writeBytes(byteArrayOf(1, 2)) }
            val secondFile =
                File(temporary.root, "second.m4a").apply { writeBytes(byteArrayOf(3, 4)) }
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
            val playLabel = string(MediaR.string.artifact_play)
            val previewFailedLabel = string(MediaR.string.artifact_preview_unavailable)
            try {
                setInteractiveContent(withLifecycle = true) {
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
                assertPoliteLiveRegion("artifact_preview_loading")

                releaseCheck.countDown()
                compose.mainClock.autoAdvance = true
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 5_000)
            } finally {
                compose.mainClock.autoAdvance = true
                releaseCheck.countDown()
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
                when (request.requestUrl?.encodedPath.orEmpty()) {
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
            val model = activityCatalogModel(api)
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
            fun singleVisit(id: String, title: String, kind: ArtifactKind) =
                ArtifactPreviewVisit(
                    threadId = CHAT_PERSONAL,
                    entries =
                        listOf(
                            ArtifactPreviewEntry(
                                id,
                                title,
                                item = ArtifactItem(id, title, kind, null),
                            ),
                        ),
                    start = 0,
                )
            val visitState =
                mutableStateOf(singleVisit("missing-img", "Missing photo", ArtifactKind.Image))
            val openedSources = mutableListOf<ArtifactChatSourceRequest>()

            setInteractiveContent {
                ChatArtifactSequence(
                    model = model,
                    visit = visitState.value,
                    wide = false,
                    onBack = {},
                    threads = listOf(sourceThread),
                    onSource = { openedSources.add(it) },
                )
            }

            val imageActions = string(MediaR.string.artifact_image_actions)
            val moreActions = string(MediaR.string.artifact_more_actions)
            val viewSource = string(MediaR.string.artifact_view_source)
            val imageUnavailable = string(MediaR.string.artifact_image_unavailable)
            val sourceUnavailable = string(MediaR.string.artifact_preview_source_unavailable)
            val accessDenied = string(MediaR.string.artifact_access_denied)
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
            compose.runOnIdle {
                visitState.value = singleVisit("missing-pdf", "Missing PDF", ArtifactKind.Pdf)
            }
            waitForText(sourceUnavailable)
            compose.onNodeWithContentDescription(moreActions).assertIsDisplayed().performClick()
            compose.onNodeWithText(viewSource).assertIsDisplayed().performClick()
            assertEquals(2, openedSources.size)

            // Missing Document: keeps inline source conversation action.
            compose.runOnIdle {
                visitState.value = singleVisit("missing-doc", "Missing doc", ArtifactKind.File)
            }
            waitForText(sourceUnavailable)
            compose.onNodeWithTag("artifact_source_conversation").assertIsDisplayed().performClick()
            assertEquals(3, openedSources.size)

            // Authorized metadata + file-reference 403 keeps View source conversation consistently
            // across Image and Document (matching Presentation and ArtifactPreviewRootTest).
            compose.runOnIdle {
                visitState.value =
                    singleVisit("denied-ref-img", "Denied ref photo", ArtifactKind.Image)
            }
            waitForText(imageUnavailable)
            compose.onNodeWithContentDescription(imageActions).assertIsDisplayed().performClick()
            compose.onNodeWithText(viewSource).assertIsDisplayed().performClick()
            assertEquals(4, openedSources.size)

            compose.runOnIdle {
                visitState.value =
                    singleVisit("denied-ref-doc", "Denied ref doc", ArtifactKind.File)
            }
            waitForText(accessDenied)
            compose.onNodeWithTag("artifact_source_conversation").assertIsDisplayed().performClick()
            assertEquals(5, openedSources.size)

            // Catalog-level 403 clears metadata and hides View source conversation across modes.
            compose.runOnIdle {
                visitState.value = singleVisit("denied-img", "Denied photo", ArtifactKind.Image)
            }
            waitForText(imageUnavailable)
            compose.onNodeWithContentDescription(imageActions).assertDoesNotExist()
            compose.onNodeWithText(viewSource).assertDoesNotExist()

            compose.runOnIdle {
                visitState.value = singleVisit("denied-doc", "Denied doc", ArtifactKind.File)
            }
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
        setInteractiveContent {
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
