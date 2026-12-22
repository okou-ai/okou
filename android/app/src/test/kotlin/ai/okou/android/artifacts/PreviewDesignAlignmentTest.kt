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
import ai.okou.android.core.markdown.R as MarkdownR
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.withKeyboardInput
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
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
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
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

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun tag(name: String) = compose.onNodeWithTag(name)

    private fun desc(label: String) = compose.onNodeWithContentDescription(label)

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun <T> onIdle(block: () -> T): T = compose.runOnIdle(block)

    private fun waitOne(matcher: SemanticsMatcher) {
        compose.waitUntilExactlyOneExists(matcher, 5_000)
    }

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

    private fun withArtifactCatalog(
        customize: (ChatListApiFixture) -> Unit = {},
        block: (ArtifactApiFixture, ArtifactCatalogModel) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api)
            fixture.install()
            customize(api)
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
            block(fixture, model)
        }
    }

    private fun setInteractiveContent(
        withLifecycle: Boolean = false,
        fontScale: Float? = null,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            OkouTheme(dark = false) {
                val lifecycle =
                    if (withLifecycle) remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
                    else null
                val density = fontScale?.let {
                    Density(LocalDensity.current.density, fontScale = it)
                }
                val providers = buildList {
                    add(LocalDestinationInteractive provides true)
                    if (lifecycle != null) add(LocalLifecycleOwner provides lifecycle)
                    if (density != null) add(LocalDensity provides density)
                }
                CompositionLocalProvider(*providers.toTypedArray(), content = content)
            }
        }
    }

    private fun mediaArtifactSource(
        id: String,
        title: String,
        url: String,
        video: Boolean,
    ): ViewerMediaSource.Artifact {
        val kind = if (video) ArtifactKind.Video else ArtifactKind.File
        val item = ArtifactItem(id, title, kind, null)
        val media = ArtifactContent.Media(url = url.toHttpUrl(), video = video)
        return ViewerMediaSource.Artifact(
            ArtifactPreviewState(item.id, item, content = media),
            null,
        )
    }

    private fun renderVideoPage(
        description: String,
        source: () -> ViewerMediaSource,
        size: DpSize = DpSize(360.dp, 640.dp),
        fontScale: Float? = null,
        chrome: ViewerPageChrome = ViewerPageChrome(),
    ) =
        setInteractiveContent(withLifecycle = true, fontScale = fontScale) {
            VideoViewerPage(
                source(),
                description,
                Modifier.size(size),
                active = true,
                paging = false,
                autoPlay = false,
                chrome = chrome,
                playerOpened = remember { mutableStateOf(false) },
                playbackPosition = remember { mutableLongStateOf(0L) },
            )
        }

    private fun triggerErrorAndRecover(players: FakeMediaPlayerRegistry, replace: () -> Unit) {
        val playLabel = string(MediaR.string.artifact_play)
        val previewFailedLabel = string(MediaR.string.artifact_preview_unavailable)
        desc(playLabel).performClick()
        compose.waitUntil(5_000) { onIdle { players.current != null } }
        onIdle { checkNotNull(players.current).emitGenericError() }
        waitOne(hasText(previewFailedLabel))

        onIdle(replace)
        waitOne(hasContentDescription(playLabel))
        text(previewFailedLabel).assertDoesNotExist()
    }

    private fun assertPoliteLiveRegion(tagName: String, contentDescription: String? = null) {
        val node = tag(tagName).assertIsDisplayed()
        if (contentDescription != null) node.assert(hasContentDescription(contentDescription))
        node.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
        )
    }

    private fun advanceFrameAndIdle() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    private fun advanceAndIdle(millis: Long) {
        compose.mainClock.advanceTimeBy(millis)
        compose.waitForIdle()
    }

    private fun waitForTextOnMain(text: String) {
        compose.waitUntil(5_000) {
            idleMain()
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1
        }
    }

    private fun tempFile(name: String, vararg bytes: Byte): File =
        File(temporary.root, name).apply { writeBytes(bytes) }

    @Test
    fun audioBufferingKeepsControlsMountedPreservesFocusAndShowsBufferingRingAfter250ms() =
        compose.withKeyboardInput {
            withMediaPlayers(FakeMediaPlayerRegistry(autoReady = false), manualClock = true) {
                players ->
                val source =
                    mediaArtifactSource(
                        "aud-1",
                        "Briefing",
                        "https://cdn.example.test/briefing.mp3",
                        video = false,
                    )
                setInteractiveContent(withLifecycle = true) {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        AudioArtifactPreview(
                            source,
                            active = true,
                            playerOpened = remember { mutableStateOf(false) },
                            playbackPosition = remember { mutableLongStateOf(0L) },
                            onPlaybackFailure = {},
                        )
                    }
                }
                advanceFrameAndIdle()

                desc(string(MediaR.string.artifact_play)).performClick()
                advanceAndIdle(100L)
                val pauseButton = desc(string(MediaR.string.artifact_pause))
                pauseButton.assertIsDisplayed()
                pauseButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                    assertTrue(it())
                }
                pauseButton.assertIsFocused()
                val boundsBefore = tag("artifact_audio_player").getUnclippedBoundsInRoot()
                tag("artifact_audio_buffering").assertDoesNotExist()

                advanceAndIdle(250L)
                assertPoliteLiveRegion(
                    "artifact_audio_buffering",
                    string(MediaR.string.artifact_preview_loading),
                )
                val bufferingNode = tag("artifact_audio_buffering").fetchSemanticsNode()
                val pauseNode = pauseButton.fetchSemanticsNode()
                val slotSiblings = checkNotNull(pauseNode.parent).children.map { it.id }
                assertTrue(
                    "Expected buffering indicator behind Play/Pause for TalkBack Explore-by-Touch",
                    slotSiblings.indexOf(bufferingNode.id) in
                        0 until slotSiblings.indexOf(pauseNode.id),
                )
                pauseButton.assertIsDisplayed().assertIsFocused()
                desc(string(MediaR.string.artifact_play_media)).assertIsDisplayed()
                assertEquals(boundsBefore, tag("artifact_audio_player").getUnclippedBoundsInRoot())

                pauseButton.performClick()
                advanceFrameAndIdle()
                assertFalse(checkNotNull(players.current).playWhenReady)
            }
        }

    @Test
    fun videoEdgeOverlayRendersAboveControlsBarWithoutOverlapAt200PercentFontScale() =
        withMediaPlayers(FakeMediaPlayerRegistry(defaultDurationMs = 3_723_000L)) { _ ->
            val source =
                mediaArtifactSource(
                    "vid-edge",
                    "Long clip",
                    "https://cdn.example.test/clip.mp4",
                    video = true,
                )
            renderVideoPage(
                "Long clip",
                { source },
                size = DpSize(320.dp, 640.dp),
                fontScale = 2.0f,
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
            desc(string(MediaR.string.artifact_play)).performClick()
            waitOne(hasContentDescription(string(MediaR.string.artifact_pause)))

            val edgeBounds = tag("video_edge_probe").getUnclippedBoundsInRoot()
            val controlsBounds = tag("artifact_video_controls").getUnclippedBoundsInRoot()
            assertTrue(
                "Expected edge overlay above controls ($edgeBounds vs $controlsBounds)",
                edgeBounds.bottom <= controlsBounds.top + 1.dp,
            )
        }

    @Test
    fun chatArtifactLinkPreviewPopulatesCenteredScopeTitleAcrossEntryTypes() =
        withArtifactCatalog { fixture, model ->
            val linkState = mutableStateOf(fixture.summary.id)
            val threadState = mutableStateOf<String?>(null)
            setInteractiveContent {
                ChatArtifactLinkPreview(
                    model,
                    linkState.value,
                    false,
                    {},
                    threadId = threadState.value,
                    actions = rememberArtifactPreviewActions(),
                )
            }
            val title = tag("artifact_preview_scope_title")
            title.assertIsDisplayed().assertTextEquals(string(ArtifactsR.string.artifact_title))

            compose.runOnIdle { threadState.value = CHAT_PERSONAL }
            title.assertTextEquals(string(R.string.artifact_scope_reply_content))

            compose.runOnIdle {
                linkState.value =
                    ChatAttachmentReference("att-1", "report.txt", "text/plain")
                        .attachmentPreviewId()
            }
            title.assertTextEquals(string(R.string.chat_attachments))
        }

    @Test
    fun documentLinkedArtifactOverlaySetsArtifactsScopeTitle() =
        withArtifactCatalog(
            customize = { api ->
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                        MockResponse().setBody("[Checklist](/artifacts/checklist1.md)")
                    } else previous(request)
                }
            },
        ) { fixture, model ->
            setInteractiveContent {
                ChatArtifactLinkPreview(
                    model,
                    fixture.summary.id,
                    false,
                    {},
                    threadId = CHAT_PERSONAL,
                    actions = rememberArtifactPreviewActions(),
                )
            }
            waitForTextOnMain("Checklist")
            compose.onNodeWithText("Checklist").performFirstLinkClick()
            waitForTextOnMain("Check the release notes")
            tag("artifact_preview_scope_title")
                .assertIsDisplayed()
                .assertTextEquals(string(ArtifactsR.string.artifact_title))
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
                    "bundle.bin",
                    "application/octet-stream",
                    archive.length(),
                    LocalFileState.Ready(archive),
                    close = {},
                )
            }
            val openLabel = string(MediaR.string.artifact_open_with)
            text(openLabel).assertIsEnabled().performClick()
            waitOne(hasText(string(MediaR.string.artifact_open_no_app)))
            text(string(R.string.chat_attachment_preview_unavailable)).assertDoesNotExist()
            text(openLabel).assertIsEnabled()
            text(string(UiR.string.instructions_save)).assertIsEnabled()
        } finally {
            appShadow.checkActivities(false)
            val _ = archive.delete()
        }
    }

    @Test
    fun fullCodePageStaysSilentBefore250msThenShowsStaticSkeletonWithAccessibleLabel() {
        val loadingLabel = string(MarkdownR.string.conversation_code_loading)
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
            tag("conversation_full_code_loading").assertDoesNotExist()
            text(loadingLabel).assertDoesNotExist()

            advanceAndIdle(100L)
            assertPoliteLiveRegion("conversation_full_code_loading", loadingLabel)
            text(loadingLabel).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun imageViewerToolbarShowsOverflowMenuWhenOnlyShareIsProvided() {
        var shared = false
        setInteractiveContent {
            ImageViewerToolbar(
                backLabel = UiR.string.okou_back,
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
        desc(string(MediaR.string.artifact_image_actions)).assertIsDisplayed().performClick()
        text(string(MediaR.string.artifact_share_image)).assertIsDisplayed().performClick()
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
                } else previous(request)
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val images =
                    InlineArtifactImages(api.service.artifacts, scope) { ArtifactProblem.Temporary }
                val actions = ChatArtifactActions({ _, _ -> }, null, {}, images, CHAT_PERSONAL)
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
                val fullLoading = string(MediaR.string.artifact_image_loading)
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(hasText(shortLoading), useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .size == 1
                }
                compose.onNodeWithText(shortLoading, useUnmergedTree = true).assertIsDisplayed()
                compose.onNodeWithText(fullLoading, useUnmergedTree = true).assertDoesNotExist()
                desc("Diagram")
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
            val firstFile = tempFile("first.mp4", 1, 2)
            val secondFile = tempFile("second.mp4", 3, 4)
            val sourceState =
                mutableStateOf<ViewerMediaSource>(
                    ViewerMediaSource.Local(LocalFileState.Ready(firstFile)),
                )
            renderVideoPage("Demo clip", { sourceState.value })
            triggerErrorAndRecover(players) {
                sourceState.value = ViewerMediaSource.Local(LocalFileState.Ready(secondFile))
            }

            val item = ArtifactItem("vid-unavail", "Expired video", ArtifactKind.Video, null)
            onIdle {
                sourceState.value =
                    ViewerMediaSource.Artifact(
                        ArtifactPreviewState(item.id, item, problem = ArtifactProblem.Unavailable),
                        null,
                    )
            }
            waitOne(hasText(string(MediaR.string.inline_video_unavailable)))
        }

    @Test
    fun videoBufferingShowsPoliteBufferingRingOnControlsDuringInitialAndMidPlaybackRebuffering() =
        withMediaPlayers(FakeMediaPlayerRegistry(autoReady = false), manualClock = true) { players
            ->
            val source =
                mediaArtifactSource(
                    "vid-buf",
                    "Stream clip",
                    "https://cdn.example.test/stream.mp4",
                    video = true,
                )
            val pauseLabel = string(MediaR.string.artifact_pause)
            renderVideoPage("Stream clip", { source })
            advanceFrameAndIdle()

            desc(string(MediaR.string.artifact_play)).performClick()
            advanceAndIdle(100L)
            tag("artifact_video_controls").assertIsDisplayed()
            desc(pauseLabel).assertIsDisplayed()
            tag("artifact_video_buffering").assertDoesNotExist()

            advanceAndIdle(250L)
            assertPoliteLiveRegion(
                "artifact_video_buffering",
                string(MediaR.string.artifact_preview_loading),
            )
            desc(pauseLabel).assertIsDisplayed()

            compose.runOnIdle { checkNotNull(players.current).emitReady() }
            advanceFrameAndIdle()
            tag("artifact_video_buffering").assertDoesNotExist()

            // Mid-playback/seek rebuffering shows the same delayed polite indicator on controls.
            compose.runOnIdle { checkNotNull(players.current).emitBuffering() }
            advanceAndIdle(100L)
            tag("artifact_video_buffering").assertDoesNotExist()

            advanceAndIdle(250L)
            assertPoliteLiveRegion("artifact_video_buffering")
            desc(pauseLabel).assertIsDisplayed()
        }

    @Test
    fun hybridArtifactAudioResetsFailureOnReplacementLocalFileAndShowsLoadingSkeletonDuringLocalCheck() =
        withMediaPlayers { players ->
            val firstFile = tempFile("first.m4a", 1, 2)
            val secondFile = tempFile("second.m4a", 3, 4)
            val checkStarted = CountDownLatch(1)
            val releaseCheck = CountDownLatch(1)
            val blockingFile =
                object : File(temporary.root, "slow.m4a") {
                    override fun isFile(): Boolean {
                        checkStarted.countDown()
                        releaseCheck.await(5, TimeUnit.SECONDS)
                        return true
                    }

                    override fun canRead() = true
                }
            val item = ArtifactItem("aud-hybrid", "Voice memo", ArtifactKind.Audio, null)
            val localState = mutableStateOf<File?>(firstFile)
            val showSlowCheck = mutableStateOf(false)
            try {
                setInteractiveContent(withLifecycle = true) {
                    if (!showSlowCheck.value) {
                        AudioMediaPreview(
                            ViewerMediaSource.Artifact(
                                ArtifactPreviewState(item.id, item),
                                null,
                                localState.value,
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
                triggerErrorAndRecover(players) { localState.value = secondFile }

                // Slow local audio readability check shows the delayed loading skeleton (>250ms).
                compose.mainClock.autoAdvance = false
                compose.runOnUiThread {
                    showSlowCheck.value = true
                    Snapshot.sendApplyNotifications()
                }
                fun advanceMain(millis: Long) {
                    compose.mainClock.advanceTimeBy(millis)
                    idleMain()
                }
                idleMain()
                advanceMain(32L)
                compose.waitUntil(5_000) {
                    idleMain()
                    checkStarted.count == 0L
                }
                advanceMain(100L)
                tag("artifact_preview_loading").assertDoesNotExist()

                advanceMain(250L)
                assertPoliteLiveRegion("artifact_preview_loading")

                releaseCheck.countDown()
                compose.mainClock.autoAdvance = true
                waitOne(hasTestTag("artifact_audio_player"))
            } finally {
                compose.mainClock.autoAdvance = true
                releaseCheck.countDown()
            }
        }

    private data class CatalogStub(
        val id: String,
        val title: String,
        val kind: String,
        val filename: String,
        val contentType: String,
        val reference: String,
    )

    @Test
    fun previewSequenceKeepsAuthorizedSourceActionOnMissingAndHidesOnDeniedAcrossModes() {
        val stubs =
            listOf(
                    CatalogStub(
                        "missing-img",
                        "Missing photo",
                        "image",
                        "missing.png",
                        "image/png",
                        "missing101.png",
                    ),
                    CatalogStub(
                        "missing-pdf",
                        "Missing PDF",
                        "file",
                        "missing.pdf",
                        "application/pdf",
                        "missing102.pdf",
                    ),
                    CatalogStub(
                        "missing-doc",
                        "Missing doc",
                        "file",
                        "missing.md",
                        "text/markdown",
                        "missing103.md",
                    ),
                    CatalogStub(
                        "denied-ref-img",
                        "Denied ref photo",
                        "image",
                        "denied.png",
                        "image/png",
                        "denied1001.png",
                    ),
                    CatalogStub(
                        "denied-ref-doc",
                        "Denied ref doc",
                        "file",
                        "denied.md",
                        "text/markdown",
                        "denied1002.md",
                    ),
                )
                .associateBy { "/api/artifacts/catalog/${it.id}" }
        val forbiddenPaths =
            setOf(
                "/api/artifacts/catalog/denied-img",
                "/api/artifacts/catalog/denied-doc",
                "/api/artifact-references/denied1001.png",
                "/api/artifact-references/denied1002.md",
            )
        val missingPaths =
            setOf(
                "/api/artifact-references/missing101.png",
                "/api/artifact-references/missing102.pdf",
                "/api/artifact-references/missing103.md",
            )
        withArtifactCatalog(
            customize = { api ->
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    val stub = stubs[path]
                    when {
                        stub != null -> {
                            val extra =
                                if (stub.kind == "image") ""","model":null,"provider":null"""
                                else ""
                            val body =
                                """{"id":"${stub.id}","title":"${stub.title}","kind":"${stub.kind}","createdAt":"2026-01-01T10:20:00.000Z","updatedAt":"2026-01-01T10:20:00.000Z","thumbnail":null,"sourceChatThreadId":"$CHAT_PERSONAL","file":{"id":"${stub.id}","filename":"${stub.filename}","contentType":"${stub.contentType}","size":40,"url":"/artifacts/${stub.reference}","previewImageUrl":null}$extra}"""
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/json")
                                .setBody(body)
                        }
                        path in forbiddenPaths -> MockResponse().setResponseCode(403)
                        path in missingPaths -> MockResponse().setResponseCode(404)
                        else -> previous(request)
                    }
                }
            },
        ) { _, model ->
            val date = "2026-01-01T00:00:00Z"
            val sourceThread =
                ConfirmedChat(
                    id = CHAT_PERSONAL,
                    title = "Personal chat",
                    sortAt = date,
                    createdAt = date,
                    updatedAt = date,
                    pinnedAt = null,
                    archived = false,
                    renamedAt = null,
                )
            fun singleVisit(id: String, title: String, kind: ArtifactKind) =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(
                        ArtifactPreviewEntry(id, title, item = ArtifactItem(id, title, kind, null)),
                    ),
                    0,
                )
            val visitState =
                mutableStateOf(singleVisit("missing-img", "Missing photo", ArtifactKind.Image))
            val openedSources = mutableListOf<ArtifactChatSourceRequest>()

            setInteractiveContent {
                ChatArtifactSequence(
                    model,
                    visitState.value,
                    false,
                    {},
                    actions =
                        rememberArtifactPreviewActions(
                            threads = listOf(sourceThread),
                            onSource = { openedSources += it },
                        ),
                )
            }

            val imageActions = string(MediaR.string.artifact_image_actions)
            val moreActions = string(UiR.string.chat_more_actions)
            val viewSource = string(MediaR.string.artifact_view_source)
            val imageUnavailable = string(MediaR.string.artifact_image_unavailable)
            val sourceUnavailable = string(MediaR.string.artifact_preview_source_unavailable)
            val accessDenied = string(MediaR.string.artifact_access_denied)

            fun showVisit(id: String, title: String, kind: ArtifactKind, errorText: String) {
                compose.runOnIdle { visitState.value = singleVisit(id, title, kind) }
                waitForTextOnMain(errorText)
            }
            fun clickMenuSource(menuDesc: String, expectedCount: Int) {
                desc(menuDesc).assertIsDisplayed().performClick()
                compose.onNodeWithText(viewSource).assertIsDisplayed().performClick()
                assertEquals(expectedCount, openedSources.size)
            }

            // Missing Image: keeps View source conversation in overflow menu.
            waitForTextOnMain(imageUnavailable)
            clickMenuSource(imageActions, expectedCount = 1)

            // Missing PDF: keeps View source conversation in overflow menu and shows Source
            // unavailable.
            showVisit("missing-pdf", "Missing PDF", ArtifactKind.Pdf, sourceUnavailable)
            clickMenuSource(moreActions, expectedCount = 2)

            // Missing Document: keeps inline source conversation action.
            showVisit("missing-doc", "Missing doc", ArtifactKind.File, sourceUnavailable)
            tag("artifact_source_conversation").assertIsDisplayed().performClick()
            assertEquals(3, openedSources.size)

            // Authorized metadata + file-reference 403 keeps View source conversation consistently
            // across Image and Document (matching Presentation and ArtifactPreviewRootTest).
            showVisit("denied-ref-img", "Denied ref photo", ArtifactKind.Image, imageUnavailable)
            clickMenuSource(imageActions, expectedCount = 4)

            showVisit("denied-ref-doc", "Denied ref doc", ArtifactKind.File, accessDenied)
            tag("artifact_source_conversation").assertIsDisplayed().performClick()
            assertEquals(5, openedSources.size)

            // Catalog-level 403 clears metadata and hides View source conversation across modes.
            showVisit("denied-img", "Denied photo", ArtifactKind.Image, imageUnavailable)
            desc(imageActions).assertDoesNotExist()
            compose.onNodeWithText(viewSource).assertDoesNotExist()

            showVisit("denied-doc", "Denied doc", ArtifactKind.File, accessDenied)
            tag("artifact_source_conversation").assertDoesNotExist()
        }
    }

    @Test
    fun fullCodePageScrollsWithoutPreScrollPaddingClip() {
        val code =
            ConversationCodeSource(
                "kotlin",
                (1..30).joinToString("\n") { "val line$it = \"${"x".repeat(48)}\"" },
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

        val pageBounds = tag("conversation_full_code").getUnclippedBoundsInRoot()
        val toolbarBounds = tag("conversation_code_toolbar").getUnclippedBoundsInRoot()
        val codeBounds = tag("conversation_code_source").getUnclippedBoundsInRoot()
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
