package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceTwoPaneLayout
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.jsonResponse
import ai.okou.android.state.ArtifactPageState
import android.content.Context
import android.content.Intent
import android.view.MotionEvent
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.width
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ArtifactPresentationAndAvatarTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val hasLiveRegion = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
    private val noLiveRegion = SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion)
    private val politeLiveRegion =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    private class SlidesEnv(
        val api: ChatListApiFixture,
        val slides: ArtifactItem,
        val visit: ArtifactPreviewVisit,
        val model: ArtifactCatalogModel,
        val lifecycle: TestLifecycleOwner,
        val page: ArtifactPageState,
    )

    @Test
    fun avatarArtifactDetailForwardsThumbnailUpdatedAtAndVideoFlags() = runBlocking {
        ChatListApiFixture().use { api ->
            val avatarId = "10000000-1000-4000-8000-000000000099"
            val posterUrl = api.server.url("/artifact-bytes/avatar-poster.png").toString()
            val videoUrl = api.server.url("/artifact-bytes/avatar.mp4").toString()
            val updatedAt = "2026-12-14T08:30:00.000Z"
            api.stubCatalogDetail(avatarId) {
                jsonResponse(
                    """{"id":"$avatarId","kind":"avatar","title":"Host avatar intro","thumbnail":{"url":"$posterUrl"},"createdAt":"2026-12-14T08:00:00.000Z","updatedAt":"$updatedAt","sourceChatThreadId":"thread-1","file":{"id":"file-avatar-1","filename":"avatar.mp4","contentType":"video/mp4","size":2048,"url":"$videoUrl","previewImageUrl":null},"model":"avatar-v1","durationSeconds":12.5}""",
                )
            }

            val info = api.service.artifacts.info(avatarId)
            assertEquals(ArtifactKind.Avatar, info.item.kind)
            assertTrue(info.item.kind.isVideoKind)
            assertEquals(MediaR.string.artifact_avatar, info.item.kind.label())
            assertEquals(MediaR.drawable.ic_videocam, info.item.kind.icon())
            assertEquals(posterUrl, info.item.thumbnail)
            assertEquals(posterUrl, info.thumbnailUrl)
            assertEquals(updatedAt, info.item.updatedAt)
            assertEquals("$avatarId@$updatedAt", info.item.catalogImageIdentity)

            val preview = ArtifactPreviewState(avatarId, info.item, info = info)
            assertTrue(preview.isVideo)
            assertTrue(preview.isFullScreenMedia)
            assertFalse(preview.isImage)
            assertFalse(preview.isHosted)

            val entry = ArtifactPreviewEntry(avatarId, info.item.title, item = info.item)
            assertTrue(entry.isVideo)
            assertFalse(entry.isImage)
            assertFalse(entry.isHostedPresentation)
        }
    }

    @Test
    fun avatarVideoPreviewRendersInVideoViewerInsteadOfBlank() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val avatar = ArtifactItem("avatar-1", "Host avatar intro", ArtifactKind.Avatar, null)
        val media = ArtifactContent.Media("https://cdn.example.test/avatar.mp4".toHttpUrl(), true)
        val preview = ArtifactPreviewState(avatar.id, avatar, content = media)
        assertTrue(preview.isVideo)

        try {
            compose.setContent {
                val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.RESUMED) }
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                    OkouTheme(false) {
                        VideoViewerPage(
                            source = ViewerMediaSource.Artifact(preview, model = null),
                            description = avatar.title,
                            modifier = Modifier.fillMaxSize(),
                            active = true,
                            paging = false,
                            autoPlay = false,
                        )
                    }
                }
            }

            compose.onNodeWithTag("artifact_preview_surface").assertIsDisplayed()
            compose
                .onNodeWithTag("artifact_video_play_overlay", useUnmergedTree = true)
                .assertIsDisplayed()
            compose.onNodeWithContentDescription("Play").assertIsDisplayed().performClick()
            waitForNode(hasContentDescription("Pause"))
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    @Test
    fun hostedPresentationFillsFullViewportAndRestoresBrowserFocusThroughMoreActions() =
        withSlidesFixture(nonTouchMode = true) { env ->
            compose.setContent { SlidesSequenceHost(env, standalone = true) }

            val moreActions = waitForMoreActions()
            val loaded = checkNotNull(env.model.observePreview(env.slides.id).value)
            assertTrue(loaded.isHosted)
            assertFalse(loaded.isFullScreenMedia)
            compose.waitUntil(5_000) { activeWebView() != null }
            assertTrue(activeWebView() is PresentationWebView)
            assertPresentationFillsViewport()

            val intent = clickOpenInBrowser(moreActions)
            assertEquals(loaded.info?.browserUrl?.toString(), intent.dataString)
            assertFalse(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))

            env.lifecycle.setLifecycle(Lifecycle.State.STARTED)
            env.lifecycle.setLifecycle(Lifecycle.State.RESUMED)
            moreActions.assertIsFocused()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }

    @Test
    fun fileBackedPptxPresentationIsNotTreatedAsHostedSite() {
        val pptxType = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val item = ArtifactItem("pptx-1", "Board slides.pptx", ArtifactKind.PresentationFile, null)
        assertEquals(MediaR.string.artifact_presentation, item.kind.label())
        assertEquals(UiR.drawable.okou_ic_slideshow, item.kind.icon())
        assertEquals(ArtifactPreviewMode.Standard, item.kind.previewMode())
        val fileInfo =
            ArtifactInfo(
                item,
                sourceChatId = null,
                resource =
                    ArtifactResource.File(
                        url = "https://cdn.example.test/board-slides.pptx",
                        name = "Board slides.pptx",
                        type = pptxType,
                        cover = null,
                        fileId = "file-pptx-1",
                    ),
            )
        val preview = ArtifactPreviewState(item.id, item, info = fileInfo)
        assertFalse(preview.isHosted)
        assertFalse(preview.isFullScreenMedia)

        val attachmentId =
            ChatAttachmentReference("file-pptx-1", "Board slides.pptx", pptxType)
                .attachmentPreviewId()
        listOf(
                attachmentId,
                "/artifacts/0123456789abcdef0123456789abcdef.pptx",
                "https://a.okou.io/abc1234567.pptx",
            )
            .forEach { source ->
                val fileItem =
                    ArtifactItem(source, "Board slides.pptx", ArtifactKind.PresentationFile, null)
                val entry = ArtifactPreviewEntry(source, fileItem.title, item = fileItem)
                assertFalse(source, entry.isHostedPresentation)
                assertFalse(source, entry.isImage)
                assertEquals(source, ArtifactPreviewMode.Standard, entry.previewMode)
                assertFalse(source, ArtifactPreviewState(source, fileItem).isHosted)
            }

        val hostedId = "10000000-1000-4000-8000-000000000088"
        val hostedItem = ArtifactItem(hostedId, "Quarterly deck", ArtifactKind.Presentation, null)
        val hostedEntry = ArtifactPreviewEntry(hostedId, hostedItem.title, item = hostedItem)
        assertEquals(MediaR.string.artifact_presentation, hostedItem.kind.label())
        assertEquals(UiR.drawable.okou_ic_slideshow, hostedItem.kind.icon())
        assertTrue(hostedEntry.isHostedPresentation)
        assertEquals(ArtifactPreviewMode.Presentation, hostedEntry.previewMode)
        assertTrue(ArtifactPreviewState(hostedId, hostedItem).isHosted)
    }

    @Test
    fun revokedCatalogPptxKeepsFileBackedNonHostedStateAfterInfoClears() {
        ChatListApiFixture().use { api ->
            val pptxId = "10000000-1000-4000-8000-000000000066"
            val pptxType =
                "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            val fileUrl = api.server.url("/artifact-bytes/board-slides.pptx").toString()
            var revokeDetail = false
            api.stubCatalogDetail(pptxId) {
                if (revokeDetail) MockResponse().setResponseCode(403)
                else
                    jsonResponse(
                        """{"id":"$pptxId","kind":"file","title":"Board slides.pptx","thumbnail":null,"createdAt":"2026-12-14T08:00:00.000Z","updatedAt":"2026-12-14T08:30:00.000Z","sourceChatThreadId":"thread-1","file":{"id":"file-pptx-1","filename":"board-slides.pptx","contentType":"$pptxType","size":4096,"url":"$fileUrl","previewImageUrl":null}}""",
                    )
            }

            val info = runBlocking { api.service.artifacts.info(pptxId) }
            assertEquals(ArtifactKind.PresentationFile, info.item.kind)
            assertEquals(MediaR.string.artifact_presentation, info.item.kind.label())
            assertEquals(UiR.drawable.okou_ic_slideshow, info.item.kind.icon())
            assertEquals(ArtifactPreviewMode.Standard, info.item.kind.previewMode())
            assertFalse(ArtifactPreviewState(pptxId, info.item, info = info).isHosted)
            assertFalse(
                ArtifactPreviewState(pptxId, info.item, problem = ArtifactProblem.Denied).isHosted,
            )
            assertFalse(
                ArtifactPreviewEntry(pptxId, info.item.title, item = info.item)
                    .isHostedPresentation,
            )

            val viewModels = ViewModelStore()
            val model =
                createCatalogModel(viewModels, api) {
                    select(
                        pptxId,
                        ArtifactItem(pptxId, "Board slides.pptx", ArtifactKind.File, null),
                    )
                }
            val page = ArtifactPageState(selectedId = pptxId)
            try {
                compose.setContent {
                    OkouTheme(false) {
                        val saveLauncher =
                            rememberLauncherForActivityResult(
                                ActivityResultContracts.StartActivityForResult(),
                            ) {}
                        ArtifactSelectionPreview(
                            model = model,
                            page = page,
                            selectedId = pptxId,
                            wide = false,
                            saveLauncher = saveLauncher,
                            onBack = {},
                            backLabel = UiR.string.back,
                        )
                    }
                }

                val loaded =
                    waitForPreview(model, pptxId) { it.content == ArtifactContent.Unsupported }
                assertEquals(ArtifactKind.PresentationFile, loaded.item?.kind)
                assertFalse(loaded.isHosted)
                assertEquals(ArtifactKind.PresentationFile, model.knownArtifactKind(pptxId))
                compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()

                revokeDetail = true
                compose.runOnIdle {
                    model.pause()
                    model.resume()
                }
                val revoked = waitForPreview(model, pptxId) { it.problem == ArtifactProblem.Denied }
                assertEquals(ArtifactKind.PresentationFile, revoked.item?.kind)
                assertNull(revoked.info)
                assertFalse(revoked.isHosted)
                assertEquals(ArtifactKind.PresentationFile, model.knownArtifactKind(pptxId))
                compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            } finally {
                compose.runOnUiThread { viewModels.clear() }
            }
        }
    }

    @Test
    fun sequencePresentationBrowserReturnSuppressesPagingEntryFocusAfterRestore() =
        withSlidesFixture(nonTouchMode = true, includeImage = true) { env ->
            val restoration = StateRestorationTester(compose)
            restoration.setContent { SlidesSequenceHost(env, backLabel = UiR.string.back) }

            val moreActions = waitForMoreActions()
            compose.onNodeWithContentDescription(env.slides.title).assertIsFocused()

            clickOpenInBrowser(moreActions)
            env.lifecycle.setLifecycle(Lifecycle.State.STARTED)
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithContentDescription(env.slides.title).assertIsNotFocused()

            env.lifecycle.setLifecycle(Lifecycle.State.RESUMED)
            moreActions.assertIsFocused()
        }

    @Test
    fun presentationStartupPlaceholderStaysBlankBeforeLoadingAndRespectsInteractivity() {
        val loading = mutableStateOf(false)
        val interactive = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                OkouTheme(false) {
                    ArtifactStartupPlaceholder(
                        ArtifactPreviewMode.Presentation,
                        loading.value,
                        Modifier.fillMaxSize(),
                    )
                }
            }
        }
        val loadingNode = compose.onNodeWithTag("artifact_preview_loading")
        loadingNode.assertDoesNotExist()
        compose.runOnIdle { loading.value = true }
        loadingNode.assertIsDisplayed().assert(hasLiveRegion)
        compose.runOnIdle { interactive.value = false }
        loadingNode.assertIsDisplayed().assert(noLiveRegion)
    }

    @Test
    fun presentationViewerNeighborDefersLoadingAnnouncementUntilDelay() {
        val active = mutableStateOf(false)
        val interactive = mutableStateOf(true)
        val preview =
            ArtifactPreviewState(
                id = "slides-neighbor",
                item = null,
                readStartedAt = TimeSource.Monotonic.markNow(),
            )
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                    OkouTheme(false) {
                        PresentationViewerPage(
                            preview = preview,
                            description = "Slides",
                            modifier = Modifier.fillMaxSize(),
                            active = active.value,
                            animationScale = 0f,
                        )
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            val skeleton = compose.onNodeWithTag("artifact_preview_loading")
            skeleton.assertIsDisplayed().assert(noLiveRegion)

            compose.runOnIdle { Snapshot.withMutableSnapshot { active.value = true } }
            compose.mainClock.advanceTimeByFrame()
            skeleton.assertIsDisplayed().assert(noLiveRegion)

            compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
            skeleton.assertIsDisplayed().assert(politeLiveRegion)

            compose.runOnIdle { Snapshot.withMutableSnapshot { interactive.value = false } }
            compose.mainClock.advanceTimeByFrame()
            skeleton.assertIsDisplayed().assert(noLiveRegion)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun failClosedPresentationInSequenceKeepsFullViewportPresentationViewer() {
        ChatListApiFixture().use { api ->
            val slidesId = "10000000-1000-4000-8000-000000000077"
            val slides = ArtifactItem(slidesId, "Quarterly deck", ArtifactKind.Presentation, null)
            val visit = ArtifactPreviewVisit("thread-1", listOf(slides.previewEntry()), start = 0)
            val viewModels = ViewModelStore()
            val model =
                createCatalogModel(viewModels, api, MutableStateFlow(setOf("thread-1"))) {
                    showArtifactVisit(visit)
                }
            val page = ArtifactPageState(selectedId = slidesId)
            try {
                compose.setContent {
                    SlidesSequenceHost(model, visit, page, backLabel = UiR.string.back)
                }

                waitForNode(hasText("Source unavailable"))
                assertNull(model.observePreview(slidesId).value?.item)
                compose.onNodeWithTag("artifact_preview_title").assertDoesNotExist()
                assertPresentationFillsViewport()
            } finally {
                compose.runOnUiThread { viewModels.clear() }
            }
        }
    }

    @Test
    fun standaloneAvatarVideoUsesAvatarFallbackAccessibilityLabelWhenTitleBlank() {
        val avatar = ArtifactItem("avatar-2", "", ArtifactKind.Avatar, null)
        val preview = ArtifactPreviewState(avatar.id, avatar)
        compose.setContent {
            OkouTheme(false) {
                VideoViewerPage(
                    source = ViewerMediaSource.Artifact(preview, model = null),
                    description = "",
                    modifier = Modifier.fillMaxSize(),
                    active = true,
                    paging = false,
                    autoPlay = false,
                    pagingFocus = ViewerPagingFocus(focusForPaging = true),
                )
            }
        }

        compose.onNodeWithContentDescription("Avatar").assertExists()
        compose.onNodeWithContentDescription("Video").assertDoesNotExist()
    }

    @Test
    fun sequencePresentationBrowserReturnShowsDeniedStateAfterRestoreAccessLoss() =
        withSlidesFixture(nonTouchMode = true, includeImage = true) { env ->
            val restoration = StateRestorationTester(compose)
            restoration.setContent { SlidesSequenceHost(env) }

            val moreActions = waitForMoreActions()
            clickOpenInBrowser(moreActions)

            denySlidesDetail(env.api, env.slides.id)
            compose.runOnIdle {
                env.lifecycle.currentState = Lifecycle.State.STARTED
                env.model.pause()
                env.model.resume()
            }
            waitForPreview(env.model, env.slides.id) { it.problem == ArtifactProblem.Denied }
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithContentDescription(env.slides.title).assertIsNotFocused()

            env.lifecycle.setLifecycle(Lifecycle.State.RESUMED)
            assertDeniedState(moreActions)
            compose.onNodeWithContentDescription("Back to artifacts").requestFocusAndAssert()
        }

    @Test
    fun sequencePresentationBrowserReturnKeepsMoreActionsFocusedUntilInFlightAccessLoss() =
        verifySequencePresentationInFlightAccessLoss(moveFocus = false)

    @Test
    fun sequencePresentationBrowserReturnKeepsManualFocusOnInFlightAccessLoss() =
        verifySequencePresentationInFlightAccessLoss(moveFocus = true)

    private fun verifySequencePresentationInFlightAccessLoss(moveFocus: Boolean) =
        withSlidesFixture(nonTouchMode = true, includeImage = true) { env ->
            val refreshStarted = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            try {
                compose.setContent { SlidesSequenceHost(env) }

                val moreActions = waitForMoreActions()
                clickOpenInBrowser(moreActions)

                denySlidesDetail(env.api, env.slides.id) {
                    refreshStarted.countDown()
                    check(releaseRefresh.await(10, TimeUnit.SECONDS))
                }
                env.lifecycle.setLifecycle(Lifecycle.State.STARTED)
                compose.runOnIdle {
                    env.lifecycle.currentState = Lifecycle.State.RESUMED
                    env.model.pause()
                    env.model.resume()
                }
                compose.waitUntil(5_000) { compose.runOnIdle { refreshStarted.count == 0L } }
                moreActions.assertIsFocused()

                val back = compose.onNodeWithContentDescription("Back to artifacts")
                if (moveFocus) back.requestFocusAndAssert()

                releaseRefresh.countDown()
                waitForPreview(env.model, env.slides.id) { it.problem == ArtifactProblem.Denied }
                assertDeniedState(moreActions)
                if (moveFocus) {
                    back.assertIsFocused()
                    compose.onNodeWithContentDescription(env.slides.title).assertIsNotFocused()
                } else {
                    back.requestFocusAndAssert()
                }
            } finally {
                releaseRefresh.countDown()
            }
        }

    @Test
    fun standalonePresentationBrowserReturnShowsDeniedStateAfterAccessLoss() =
        withSlidesFixture(nonTouchMode = true) { env ->
            compose.setContent { SlidesSequenceHost(env, standalone = true) }

            val moreActions = waitForMoreActions()
            clickOpenInBrowser(moreActions)

            env.lifecycle.setLifecycle(Lifecycle.State.STARTED)
            env.lifecycle.setLifecycle(Lifecycle.State.RESUMED)
            moreActions.assertIsFocused()

            denySlidesDetail(env.api, env.slides.id)
            compose.runOnIdle {
                env.model.pause()
                env.model.resume()
            }
            waitForPreview(env.model, env.slides.id) { it.problem == ArtifactProblem.Denied }
            assertDeniedState(moreActions)
            compose.onNodeWithContentDescription("Back to artifacts").requestFocusAndAssert()
        }

    @OptIn(ExperimentalComposeRuntimeApi::class)
    @Test
    fun hostedPresentationRestoresScrollWithoutRecomposingOnScroll() {
        val url = "https://slides.okou.app/deck".toHttpUrl()
        val preview =
            ArtifactPreviewState(
                "slides",
                item = null,
                content = ArtifactContent.HostedPresentation(url, remainingRetries = 2),
            )
        val counter = PreviewCompositionCounter()
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            // Observe the viewport's BoxWithConstraints subcomposition as well as its parent.
            val composition = currentComposer.composition
            DisposableEffect(composition) {
                val handle = checkNotNull(composition.setObserver(counter))
                onDispose { handle.dispose() }
            }
            OkouTheme(false) {
                PresentationViewerPage(
                    preview,
                    "Slides",
                    Modifier,
                    active = true,
                    animationScale = 0f,
                )
            }
        }
        val view = checkNotNull(activeWebView())
        val beforeLoad = compose.runOnIdle { counter.passes }
        compose.runOnIdle {
            view.webViewClient.onPageCommitVisible(view, url.toString())
            view.webViewClient.onPageFinished(view, url.toString())
        }
        val loaded = compose.runOnIdle { counter.passes }
        assertTrue(loaded > beforeLoad)

        for (offset in listOf(24, 48, 72)) {
            compose.runOnIdle { view.scrollTo(0, offset) }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle {
                assertEquals("offset=$offset", offset, view.scrollY)
                assertEquals("offset=$offset", loaded, counter.passes)
            }
        }

        restoration.emulateSavedInstanceStateRestore()
        val restored = checkNotNull(activeWebView())
        assertNotSame(view, restored)
        compose.runOnIdle {
            restored.webViewClient.onPageFinished(restored, url.toString())
            assertEquals(72, restored.scrollY)
        }
    }

    @OptIn(ExperimentalComposeRuntimeApi::class)
    private class PreviewCompositionCounter : CompositionObserver {
        var passes = 0
            private set

        override fun onBeginComposition(composition: ObservableComposition) {
            passes++
        }

        override fun onEndComposition(composition: ObservableComposition) = Unit

        override fun onScopeEnter(scope: RecomposeScope) = Unit

        override fun onScopeExit(scope: RecomposeScope) = Unit

        override fun onScopeInvalidated(scope: RecomposeScope, value: Any?) = Unit

        override fun onScopeDisposed(scope: RecomposeScope) = Unit

        override fun onReadInScope(scope: RecomposeScope, value: Any) = Unit
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun standaloneWidePresentationPreservesWebScrollAcrossExpandAndCollapse() =
        withSlidesFixture { env ->
            compose.setContent {
                WorkspaceTwoPaneLayout(
                    listWidth = 360,
                    showList = true,
                    showDetail = true,
                    animateNavigation = false,
                    list = { modifier -> Box(modifier) { Text("Artifacts list") } },
                    detail = { modifier ->
                        Box(modifier) { SlidesSequenceHost(env, wide = true, standalone = true) }
                    },
                )
            }
            val initialView = awaitLoadedWebView(scrollY = 120)
            val preview = compose.onNodeWithTag("artifact_preview")
            val paneWidth = preview.getUnclippedBoundsInRoot().width
            assertWebScrollAcrossExpandCollapse(initialView, paneWidth, preview)
        }

    @Test
    fun standalonePresentationRestoresWebScrollAcrossSavedInstanceStateRestore() =
        withSlidesFixture { env ->
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                val visit =
                    remember(env.slides.id) {
                        ArtifactPreviewVisit(null, listOf(env.slides.previewEntry()), start = 0)
                    }
                SlidesSequenceHost(env, visit = visit, standalone = true)
            }

            val initialView = awaitLoadedWebView(scrollY = 120)
            restoration.emulateSavedInstanceStateRestore()
            compose.waitUntil(5_000) { activeWebView()?.let { it !== initialView } == true }
            val restoredView = checkNotNull(activeWebView())
            assertNotSame(initialView, restoredView)
            val restoredUrl =
                checkNotNull(compose.runOnIdle { shadowOf(restoredView).lastLoadedUrl })
            compose.runOnIdle {
                restoredView.webViewClient.onPageCommitVisible(restoredView, restoredUrl)
                restoredView.webViewClient.onPageFinished(restoredView, restoredUrl)
                assertEquals(120, restoredView.scrollY)
            }
        }

    @Test
    fun sequenceWidePresentationPreservesWebScrollAcrossExpandAndCollapse() =
        withSlidesFixture(includeImage = true) { env ->
            compose.setContent { SlidesSequenceHost(env, wide = true) }
            assertWebScrollAcrossExpandCollapse(awaitLoadedWebView(scrollY = 120))
        }

    @Test
    fun presentationHorizontalTouchCoordinatorRespectsBoundariesVerticalScrollAndPinch() {
        val coordinator = PresentationHorizontalTouchCoordinator(touchSlopPx = 10f)
        fun down(label: String, left: Boolean, right: Boolean, expected: Boolean) =
            assertEquals("$label down", expected, coordinator.onActionDown(100f, 100f, left, right))
        fun move(
            label: String,
            x: Float,
            expected: Boolean,
            owner: PresentationTouchOwner? = null,
            y: Float = 100f,
            pointers: Int = 1,
        ) {
            assertEquals("$label move($x,$y)", expected, coordinator.onActionMove(x, y, pointers))
            if (owner != null) assertEquals("$label owner", owner, coordinator.owner)
        }
        fun end(label: String) = assertFalse("$label end", coordinator.onGestureEnd())

        // No horizontal overflow: horizontal drags hand off; vertical and pinch stay with WebView.
        down("no-overflow horizontal", false, false, false)
        move("no-overflow horizontal", 130f, false, PresentationTouchOwner.Pager)
        end("no-overflow horizontal")
        assertEquals(PresentationTouchOwner.Undecided, coordinator.owner)

        down("no-overflow vertical", false, false, false)
        move("no-overflow vertical", 104f, true, PresentationTouchOwner.WebView, y = 130f)
        end("no-overflow vertical")

        down("no-overflow pinch", false, false, false)
        assertTrue(coordinator.onPointerDown())
        assertEquals(PresentationTouchOwner.WebView, coordinator.owner)
        move("no-overflow pinch", 160f, true, pointers = 2)
        end("no-overflow pinch")

        // Left edge with right overflow: rightward drag (+dx) hands off; leftward drag (-dx) locks.
        down("left-edge rightward", false, true, true)
        move("left-edge slop", 105f, true, PresentationTouchOwner.Undecided)
        move("left-edge handoff", 125f, false, PresentationTouchOwner.Pager)
        end("left-edge rightward")

        down("left-edge leftward", false, true, true)
        move("left-edge lock", 70f, true, PresentationTouchOwner.WebView)
        // Reversing direction mid-gesture keeps WebView ownership until gesture end.
        move("left-edge reverse", 180f, true, PresentationTouchOwner.WebView)
        end("left-edge leftward")

        // Right edge with left overflow: leftward drag (-dx) hands off; rightward drag (+dx) locks.
        down("right-edge leftward", true, false, true)
        move("right-edge handoff", 70f, false, PresentationTouchOwner.Pager)
        end("right-edge leftward")

        down("right-edge rightward", true, false, true)
        move("right-edge lock", 130f, true, PresentationTouchOwner.WebView)
        end("right-edge rightward")

        // Middle of overflowing content: both directions stay owned by WebView.
        down("middle overflow", true, true, true)
        move("middle lock", 130f, true, PresentationTouchOwner.WebView)
        end("middle overflow")
    }

    @Test
    fun presentationWebViewCoordinatesHorizontalBoundariesInsideHorizontalPager() {
        var canScrollLeft = false
        var canScrollRight = false
        var dropRightMidDrag = false
        var observedMoves = 0
        var settledPage = 1
        var scrollInProgress = false

        class ControllablePresentationWebView(context: Context) : PresentationWebView(context) {
            private var moveCount = 0

            override fun canScrollHorizontally(direction: Int): Boolean =
                if (direction < 0) canScrollLeft else canScrollRight

            // Robolectric's ShadowWebView backs WebView with a no-op WebViewProvider deep proxy,
            // so onMeasure/setFrame/onTouchEvent do not update bounds or accept touches like real
            // Chromium WebView does. Model normal full-viewport WebView bounds and touch handling.
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                setMeasuredDimension(
                    MeasureSpec.getSize(widthMeasureSpec),
                    MeasureSpec.getSize(heightMeasureSpec),
                )
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                left = l
                top = t
                right = r
                bottom = b
            }

            override fun onTouchEvent(event: MotionEvent): Boolean = true

            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> moveCount = 0
                    MotionEvent.ACTION_MOVE -> {
                        moveCount++
                        observedMoves++
                        if (dropRightMidDrag && moveCount >= 2) canScrollRight = false
                    }
                }
                return super.dispatchTouchEvent(event)
            }
        }

        compose.setContent {
            OkouTheme(false) {
                val pagerState = rememberPagerState(initialPage = 1, pageCount = { 3 })
                settledPage = pagerState.settledPage
                scrollInProgress = pagerState.isScrollInProgress
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize().testTag("presentation_touch_pager"),
                ) { page ->
                    when (page) {
                        0 -> Box(Modifier.fillMaxSize()) { Text("Previous item") }
                        1 ->
                            AndroidView(
                                modifier = Modifier.fillMaxSize().testTag("presentation_webview"),
                                factory = { ControllablePresentationWebView(it) },
                            )
                        else -> Box(Modifier.fillMaxSize()) { Text("Next item") }
                    }
                }
            }
        }

        val pager = compose.onNodeWithTag("presentation_touch_pager")
        val webView = compose.onNodeWithTag("presentation_webview")
        fun awaitSettled(target: Int) {
            compose.waitUntil(5_000) { settledPage == target && !scrollInProgress }
            compose.waitForIdle()
        }
        fun swipeWebView(startFrac: Float, endFrac: Float) {
            webView.performTouchInput {
                swipe(Offset(width * startFrac, centerY), Offset(width * endFrac, centerY))
            }
        }
        fun swipeOutAndReturn(startFrac: Float, endFrac: Float, target: Int, returnRight: Boolean) {
            swipeWebView(startFrac, endFrac)
            awaitSettled(target)
            pager.performTouchInput { if (returnRight) swipeRight() else swipeLeft() }
            awaitSettled(1)
        }

        // Non-overflowing presentation hands off both horizontal directions to HorizontalPager.
        swipeOutAndReturn(0.8f, 0.2f, target = 2, returnRight = true)
        swipeOutAndReturn(0.2f, 0.8f, target = 0, returnRight = false)

        // Overflowing at left edge: inward swipeLeft stays with WebView even if reaching the edge
        // mid-drag; vertical swipe stays with WebView; fresh swipeRight hands off to Page 0.
        canScrollLeft = false
        canScrollRight = true
        dropRightMidDrag = true
        observedMoves = 0
        swipeWebView(0.8f, 0.2f)
        compose.waitForIdle()
        assertEquals(1, settledPage)
        assertTrue(observedMoves > 0)
        dropRightMidDrag = false

        canScrollLeft = false
        canScrollRight = true
        webView.performTouchInput { swipeUp() }
        compose.waitForIdle()
        assertEquals(1, settledPage)

        swipeOutAndReturn(0.2f, 0.8f, target = 0, returnRight = false)

        // Overflowing at right edge: inward swipeRight stays with WebView; fresh swipeLeft hands
        // off to Page 2.
        canScrollLeft = true
        canScrollRight = false
        observedMoves = 0
        swipeWebView(0.2f, 0.8f)
        compose.waitForIdle()
        assertEquals(1, settledPage)
        assertTrue(observedMoves > 0)

        swipeWebView(0.8f, 0.2f)
        awaitSettled(2)
    }

    private fun createCatalogModel(
        viewModels: ViewModelStore,
        api: ChatListApiFixture,
        unavailableThreads: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet()),
        configure: ArtifactCatalogModel.() -> Unit,
    ): ArtifactCatalogModel = compose.runOnUiThread {
        ArtifactCatalogModel(api.service.artifacts, unavailableThreads = unavailableThreads) {
                throw AssertionError(it)
            }
            .also { viewModels.put("catalog", it) }
            .apply {
                setActive(true, showCatalog = false)
                configure()
            }
    }

    private fun withSlidesFixture(
        nonTouchMode: Boolean = false,
        includeImage: Boolean = false,
        block: (SlidesEnv) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (nonTouchMode) instrumentation.setInTouchMode(false)
        val viewModels = ViewModelStore()
        try {
            if (nonTouchMode) compose.activityRule.scenario.recreate()
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides =
                    ArtifactItem(
                        fixture.slides.id,
                        fixture.slides.title,
                        ArtifactKind.Presentation,
                        null,
                    )
                val entries =
                    if (includeImage) {
                        val image =
                            ArtifactItem(
                                fixture.image.id,
                                fixture.image.title,
                                ArtifactKind.Image,
                                null,
                            )
                        listOf(slides.previewEntry(), image.previewEntry())
                    } else listOf(slides.previewEntry())
                val visit = ArtifactPreviewVisit(threadId = null, entries = entries, start = 0)
                val model =
                    createCatalogModel(viewModels, api) {
                        if (includeImage) showArtifactVisit(visit) else select(slides.id, slides)
                    }
                block(
                    SlidesEnv(
                        api,
                        slides,
                        visit,
                        model,
                        TestLifecycleOwner(Lifecycle.State.RESUMED),
                        ArtifactPageState(selectedId = slides.id),
                    ),
                )
            }
        } finally {
            compose.runOnUiThread { viewModels.clear() }
            if (nonTouchMode) instrumentation.resetInTouchMode()
        }
    }

    @Composable
    private fun SlidesSequenceHost(
        env: SlidesEnv,
        visit: ArtifactPreviewVisit = env.visit,
        wide: Boolean = false,
        backLabel: Int = R.string.artifact_return_list,
        standalone: Boolean = false,
    ) = SlidesSequenceHost(env.model, visit, env.page, env.lifecycle, wide, backLabel, standalone)

    @Composable
    private fun SlidesSequenceHost(
        model: ArtifactCatalogModel,
        visit: ArtifactPreviewVisit,
        page: ArtifactPageState,
        lifecycle: TestLifecycleOwner? = null,
        wide: Boolean = false,
        backLabel: Int = R.string.artifact_return_list,
        standalone: Boolean = false,
    ) {
        val content: @Composable () -> Unit = {
            OkouTheme(false) {
                val saveLauncher =
                    rememberLauncherForActivityResult(
                        ActivityResultContracts.StartActivityForResult(),
                    ) {}
                ArtifactPreviewSequence(
                    model = model,
                    visit = visit,
                    wide = wide,
                    onBack = {},
                    backLabel = backLabel,
                    page = page,
                    saveLauncher = saveLauncher,
                    scopeTitle = if (standalone) "Presentations" else null,
                    standalone =
                        if (standalone) StandalonePreviewOptions(ArtifactPreviewMode.Presentation)
                        else null,
                )
            }
        }
        if (lifecycle != null) {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle, content = content)
        } else {
            content()
        }
    }

    private fun ChatListApiFixture.stubCatalogDetail(id: String, response: () -> MockResponse) {
        val previous = commandResponse
        commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/$id") response()
            else previous(request)
        }
    }

    private fun denySlidesDetail(
        api: ChatListApiFixture,
        slidesId: String,
        beforeResponse: (() -> Unit)? = null,
    ) =
        api.stubCatalogDetail(slidesId) {
            beforeResponse?.invoke()
            MockResponse().setResponseCode(403)
        }

    private fun waitForNode(matcher: SemanticsMatcher) =
        compose.waitUntil(5_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    private fun waitForPreview(
        model: ArtifactCatalogModel,
        id: String,
        predicate: (ArtifactPreviewState) -> Boolean,
    ): ArtifactPreviewState {
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.observePreview(id).value?.let(predicate) == true }
        }
        return checkNotNull(model.observePreview(id).value)
    }

    private fun assertDeniedState(moreActions: SemanticsNodeInteraction) {
        moreActions.assertDoesNotExist()
        compose.onNodeWithText("You don’t have access to this artifact").assertIsDisplayed()
    }

    private fun SemanticsNodeInteraction.requestFocusAndAssert() {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        assertIsFocused()
    }

    private fun TestLifecycleOwner.setLifecycle(state: Lifecycle.State) = compose.runOnIdle {
        currentState = state
    }

    private fun assertPresentationFillsViewport() {
        val previewBounds = compose.onNodeWithTag("artifact_preview").getUnclippedBoundsInRoot()
        val toolbarBounds =
            compose.onNodeWithTag("artifact_image_toolbar").getUnclippedBoundsInRoot()
        val surfaceBounds =
            compose.onNodeWithTag("artifact_preview_surface").getUnclippedBoundsInRoot()
        assertEquals(previewBounds.left, surfaceBounds.left)
        assertEquals(previewBounds.right, surfaceBounds.right)
        assertEquals(toolbarBounds.bottom, surfaceBounds.top)
        assertEquals(previewBounds.bottom, surfaceBounds.bottom)
    }

    private fun waitForMoreActions(): SemanticsNodeInteraction {
        val matcher =
            hasContentDescription("More actions") and
                hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
        waitForNode(matcher)
        return compose.onNode(matcher)
    }

    private fun clickOpenInBrowser(moreActions: SemanticsNodeInteraction): Intent {
        moreActions.performClick()
        compose.onNodeWithText("Open in browser").assertIsEnabled().performClick()
        return checkNotNull(shadowOf(compose.activity).nextStartedActivity).also {
            assertEquals(Intent.ACTION_VIEW, it.action)
        }
    }

    private fun awaitLoadedWebView(scrollY: Int): WebView {
        compose.waitUntil(5_000) { activeWebView() != null }
        val view = checkNotNull(activeWebView())
        val url = checkNotNull(compose.runOnIdle { shadowOf(view).lastLoadedUrl })
        compose.runOnIdle {
            view.webViewClient.onPageCommitVisible(view, url)
            view.webViewClient.onPageFinished(view, url)
            view.scrollTo(0, scrollY)
            assertEquals(scrollY, view.scrollY)
        }
        return view
    }

    private fun assertWebScrollAcrossExpandCollapse(
        initialView: WebView,
        paneWidth: Dp? = null,
        preview: SemanticsNodeInteraction? = null,
    ) {
        compose.onNodeWithContentDescription("Expand preview").performClick()
        compose.onNodeWithContentDescription("Collapse preview").assertIsDisplayed()
        if (paneWidth != null && preview != null) {
            assertTrue(preview.getUnclippedBoundsInRoot().width > paneWidth)
        }
        compose.runOnIdle {
            val expandedView = checkNotNull(activeWebView())
            assertSame(initialView, expandedView)
            assertEquals(120, expandedView.scrollY)
            expandedView.scrollTo(0, 240)
            assertEquals(240, expandedView.scrollY)
        }

        compose.onNodeWithContentDescription("Collapse preview").performClick()
        compose.onNodeWithContentDescription("Expand preview").assertIsDisplayed()
        if (paneWidth != null && preview != null) {
            assertEquals(paneWidth, preview.getUnclippedBoundsInRoot().width)
        }
        compose.runOnIdle {
            val collapsedView = checkNotNull(activeWebView())
            assertSame(initialView, collapsedView)
            assertEquals(240, collapsedView.scrollY)
        }
    }

    private fun activeWebView(): WebView? = compose.runOnIdle {
        WindowInspector.getGlobalWindowViews()
            .asSequence()
            .flatMap { it.allViews }
            .filterIsInstance<WebView>()
            .singleOrNull()
    }
}
