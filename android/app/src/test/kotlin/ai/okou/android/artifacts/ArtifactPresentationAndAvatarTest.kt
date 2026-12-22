package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceTwoPaneLayout
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.own
import ai.okou.android.releaseLatches
import ai.okou.android.runWithManualClock
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.withKeyboardInput
import ai.okou.android.withViewModelStore
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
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
import androidx.pdf.PdfPasswordException
import androidx.pdf.view.PdfView
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ArtifactPresentationAndAvatarTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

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
    fun revokedCatalogPptxKeepsFileBackedNonHostedStateAfterInfoClears() {
        ChatListApiFixture().use { api ->
            val pptxId = "10000000-1000-4000-8000-000000000066"
            val pptxType =
                "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            val fileUrl = api.server.url("/artifact-bytes/board-slides.pptx").toString()
            var revokeDetail = false
            api.stubCatalogDetail(pptxId) {
                if (revokeDetail) httpStatusResponse(403)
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

            compose.withViewModelStore { viewModels ->
                val model =
                    createCatalogModel(viewModels, api) {
                        select(
                            pptxId,
                            ArtifactItem(pptxId, "Board slides.pptx", ArtifactKind.File, null),
                        )
                    }
                val page = ArtifactPageState(selectedId = pptxId)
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
                            backLabel = UiR.string.okou_back,
                            actions = rememberArtifactPreviewActions(),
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
            }
        }
    }

    @Test
    fun sequencePresentationBrowserReturnSuppressesPagingEntryFocusAfterRestore() =
        withSlidesFixture(nonTouchMode = true, includeImage = true) { env ->
            val restoration = StateRestorationTester(compose)
            restoration.setContent { SlidesSequenceHost(env, backLabel = UiR.string.okou_back) }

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
        compose.runWithManualClock {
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
        }
    }

    @Test
    fun failClosedPresentationInSequenceKeepsFullViewportPresentationViewer() {
        ChatListApiFixture().use { api ->
            val slidesId = "10000000-1000-4000-8000-000000000077"
            val slides = ArtifactItem(slidesId, "Quarterly deck", ArtifactKind.Presentation, null)
            val visit = ArtifactPreviewVisit("thread-1", listOf(slides.previewEntry()), start = 0)
            compose.withViewModelStore { viewModels ->
                val model =
                    createCatalogModel(viewModels, api, MutableStateFlow(setOf("thread-1"))) {
                        showArtifactVisit(visit)
                    }
                val page = ArtifactPageState(selectedId = slidesId)
                compose.setContent {
                    SlidesSequenceHost(model, visit, page, backLabel = UiR.string.okou_back)
                }

                waitForNode(hasText("Source unavailable"))
                assertNull(model.observePreview(slidesId).value?.item)
                compose.onNodeWithTag("artifact_preview_title").assertDoesNotExist()
                assertPresentationFillsViewport()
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
            releaseLatches(releaseRefresh) {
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
            }
        }

    @Test
    fun standalonePresentationFillsViewportRestoresBrowserFocusAndHandlesAccessLoss() =
        withSlidesFixture(nonTouchMode = true) { env ->
            compose.setContent { SlidesSequenceHost(env, standalone = true) }

            val moreActions = waitForMoreActions()
            compose.waitUntil(5_000) { activeWebView() != null }
            val loaded = checkNotNull(env.model.observePreview(env.slides.id).value)
            assertTrue(loaded.isHosted)
            assertFalse(loaded.isFullScreenMedia)
            val webView = checkNotNull(activeWebView())
            assertTrue(webView is PresentationWebView)
            val layoutParams = checkNotNull(webView.layoutParams)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.width)
            assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layoutParams.height)
            assertPresentationFillsViewport()

            val intent = clickOpenInBrowser(moreActions)
            assertEquals(loaded.info?.browserUrl?.toString(), intent.dataString)
            assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))

            env.lifecycle.setLifecycle(Lifecycle.State.STARTED)
            env.lifecycle.setLifecycle(Lifecycle.State.RESUMED)
            moreActions.assertIsFocused()
            assertNull(shadowOf(compose.activity).nextStartedActivity)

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

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun sequenceWideCollapsePreservesReadingScrollAndHidesListPaneWhileExpanded() {
        withTwoPaneSequence(
            configure = { api, fixture ->
                val longBody =
                    (1..40).joinToString("\n\n") { index ->
                        "Paragraph ${index.toString().padStart(2, '0')}: " +
                            "Detailed release readiness notes covering validation and rollout."
                    }
                api.interceptCommandPath("/artifact-bytes/summary") {
                    MockResponse().setBody(longBody)
                }
                listOf(
                    ArtifactItem(
                        fixture.summary.id,
                        fixture.summary.title,
                        ArtifactKind.File,
                        null,
                    ),
                    ArtifactItem(
                        fixture.checklist.id,
                        fixture.checklist.title,
                        ArtifactKind.File,
                        null,
                    ),
                )
            },
        ) { _ ->
            compose.waitUntilExactlyOneExists(hasText("Paragraph 01", substring = true), 5_000)
            val preview = compose.onNodeWithTag("artifact_preview")
            val paneWidth = preview.getUnclippedBoundsInRoot().width
            compose.onNodeWithText("Workspace list item").assertIsDisplayed()

            val verticalScroll =
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
            val scrollable =
                compose.onNode(verticalScroll and hasAnyAncestor(hasTestTag("artifact_preview")))
            fun scrollOffset(): Float =
                scrollable
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange]
                    .value()

            scrollable.performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(0f, 300f))
            }
            val beforeExpand = scrollOffset()
            assertTrue("Expected document to scroll before expand", beforeExpand > 0f)

            expandPreview(preview, paneWidth)
            compose.onNodeWithText("Workspace list item").assertDoesNotExist()
            assertEquals(beforeExpand, scrollOffset(), 1f)

            scrollable.performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(0f, 300f))
            }
            val expandedOffset = scrollOffset()
            assertTrue(
                "Expected document to scroll further while expanded",
                expandedOffset > beforeExpand,
            )

            collapsePreview(preview, paneWidth)
            compose.onNodeWithText("Workspace list item").assertIsDisplayed()
            assertEquals(expandedOffset, scrollOffset(), 1f)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun sequenceWideExpandAndCollapsePreservesUnlockedPdfDocumentAndView() {
        val pdfFile = temporary.newFile("locked.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val openCount = AtomicInteger(0)
        val opener = PdfDocumentOpener { _, _, password ->
            if (password == "open-sesame") {
                openCount.incrementAndGet()
                handle.document
            } else {
                throw PdfPasswordException("Password required")
            }
        }
        val pdfId = "10000000-1000-4000-8000-000000000077"
        withTwoPaneSequence(
            locals =
                arrayOf(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfPasswordUnlockSupported provides true,
                ),
            beforeContent = { attachRobolectricDisplay(compose.activity) },
            configure = { api, fixture ->
                val pdfUrl = api.server.url("/artifact-bytes/locked-report.pdf").toString()
                api.stubCatalogDetail(pdfId) {
                    jsonResponse(
                        """{"id":"$pdfId","kind":"file","title":"Locked report.pdf","thumbnail":null,"createdAt":"2026-12-14T08:00:00.000Z","updatedAt":"2026-12-14T08:30:00.000Z","sourceChatThreadId":"thread-1","file":{"id":"file-pdf-1","filename":"locked-report.pdf","contentType":"application/pdf","size":1024,"url":"$pdfUrl","previewImageUrl":null}}""",
                    )
                }
                api.interceptCommandPath("/artifact-bytes/locked-report.pdf") {
                    MockResponse()
                        .setHeader("Content-Type", "application/pdf")
                        .setBody("%PDF-1.7 locked")
                }
                listOf(
                    ArtifactItem(pdfId, "Locked report.pdf", ArtifactKind.Pdf, null),
                    ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null),
                )
            },
        ) { _ ->
            compose.waitUntilExactlyOneExists(hasText("Password required"), 5_000)
            compose.onNodeWithTag("artifact_pdf_password_input").performTextInput("open-sesame")
            compose.onNodeWithText("Unlock").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
            compose.onNodeWithText("Password required").assertDoesNotExist()

            val preview = compose.onNodeWithTag("artifact_preview")
            val paneWidth = preview.getUnclippedBoundsInRoot().width
            val initialPdfView =
                checkNotNull(compose.runOnIdle { findPdfView(compose.activity.window.decorView) })
            fun assertPdfIntact() {
                compose.onNodeWithText("Password required").assertDoesNotExist()
                assertEquals(1, openCount.get())
                assertEquals(0, handle.closeCount.get())
                assertSame(
                    initialPdfView,
                    compose.runOnIdle { findPdfView(compose.activity.window.decorView) },
                )
            }
            assertPdfIntact()
            expandPreview(preview, paneWidth)
            assertPdfIntact()
            collapsePreview(preview, paneWidth)
            assertPdfIntact()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun sequenceWideExpandPreservesVideoAndPresentationAndSystemBackCollapsesFirst() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
        var onBackCount = 0
        try {
            withTwoPaneSequence(
                includeVideo = true,
                locals = arrayOf(LocalLifecycleOwner provides lifecycle),
                onBack = { onBackCount++ },
                detailOverlay = { LiveDestinationBackHandler(onBack = { onBackCount++ }) },
                configure = { _, fixture ->
                    listOf(
                        ArtifactItem(
                            fixture.video.id,
                            fixture.video.title,
                            ArtifactKind.Video,
                            null,
                        ),
                        ArtifactItem(
                            fixture.slides.id,
                            fixture.slides.title,
                            ArtifactKind.Presentation,
                            null,
                        ),
                    )
                },
            ) { fixture ->
                compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 5_000)
                val preview = compose.onNodeWithTag("artifact_preview")
                val paneWidth = preview.getUnclippedBoundsInRoot().width
                compose.onNodeWithContentDescription("Play").performClick()
                val initialPlayer = checkNotNull(compose.runOnIdle { players.current })
                compose.runOnIdle {
                    initialPlayer.pause()
                    initialPlayer.seekTo(3_750L)
                }

                fun assertPlayerIntact() {
                    assertSame(initialPlayer, compose.runOnIdle { players.current })
                    assertEquals(3_750L, compose.runOnIdle { players.current?.currentPosition })
                    assertEquals(1, players.maxActiveCount)
                }

                expandPreview(preview, paneWidth)
                assertPlayerIntact()

                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithContentDescription("Expand preview").assertIsDisplayed()
                assertEquals(0, onBackCount)
                assertEquals(paneWidth, preview.getUnclippedBoundsInRoot().width)
                assertPlayerIntact()

                val actions =
                    compose
                        .onNode(
                            hasContentDescription(fixture.video.title) and
                                SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions),
                        )
                        .fetchSemanticsNode()
                        .config[SemanticsActions.CustomActions]
                compose.runOnIdle {
                    assertTrue(actions.single { it.label == "Next item" }.action())
                }
                compose.waitUntilExactlyOneExists(
                    hasContentDescription(fixture.slides.title),
                    5_000,
                )
                val initialWebView = awaitLoadedWebView(scrollY = 120)

                expandPreview(preview, paneWidth)
                compose.runOnIdle {
                    assertSame(initialWebView, activeWebView())
                    assertEquals(120, initialWebView.scrollY)
                    initialWebView.scrollTo(0, 240)
                }

                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithContentDescription("Expand preview").assertIsDisplayed()
                assertEquals(0, onBackCount)
                assertEquals(paneWidth, preview.getUnclippedBoundsInRoot().width)
                compose.runOnIdle {
                    assertSame(initialWebView, activeWebView())
                    assertEquals(240, initialWebView.scrollY)
                }

                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                assertEquals(1, onBackCount)
            }
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    private fun createCatalogModel(
        viewModels: ViewModelStore,
        api: ChatListApiFixture,
        unavailableThreads: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet()),
        configure: ArtifactCatalogModel.() -> Unit,
    ): ArtifactCatalogModel = compose.runOnUiThread {
        viewModels
            .own(
                "catalog",
                ArtifactCatalogModel(
                    api.service.artifacts,
                    unavailableThreads = unavailableThreads,
                ) {
                    throw AssertionError(it)
                },
            )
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
        val runFixture = {
            compose.withViewModelStore { viewModels ->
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
                            if (includeImage) showArtifactVisit(visit)
                            else select(slides.id, slides)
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
            }
        }
        if (nonTouchMode) compose.withKeyboardInput(block = runFixture) else runFixture()
    }

    @Composable
    private fun SlidesSequenceHost(
        env: SlidesEnv,
        visit: ArtifactPreviewVisit = env.visit,
        wide: Boolean = false,
        backLabel: Int = ArtifactsR.string.artifact_return_list,
        standalone: Boolean = false,
    ) = SlidesSequenceHost(env.model, visit, env.page, env.lifecycle, wide, backLabel, standalone)

    @Composable
    private fun SlidesSequenceHost(
        model: ArtifactCatalogModel,
        visit: ArtifactPreviewVisit,
        page: ArtifactPageState,
        lifecycle: TestLifecycleOwner? = null,
        wide: Boolean = false,
        backLabel: Int = ArtifactsR.string.artifact_return_list,
        standalone: Boolean = false,
    ) {
        val content: @Composable () -> Unit = {
            OkouTheme(false) {
                val saveLauncher =
                    rememberLauncherForActivityResult(
                        ActivityResultContracts.StartActivityForResult(),
                    ) {}
                ArtifactDocumentHost(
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
                    actions = rememberArtifactPreviewActions(),
                )
            }
        }
        if (lifecycle != null) {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle, content = content)
        } else {
            content()
        }
    }

    private fun ChatListApiFixture.stubCatalogDetail(id: String, response: () -> MockResponse) =
        interceptCommandPath("/api/artifacts/catalog/$id") { response() }

    private fun denySlidesDetail(
        api: ChatListApiFixture,
        slidesId: String,
        beforeResponse: (() -> Unit)? = null,
    ) =
        api.stubCatalogDetail(slidesId) {
            beforeResponse?.invoke()
            httpStatusResponse(403)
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
        // More actions can appear for sharing before the preview grant supplies the browser URL.
        val action = hasText("Open in browser") and hasAnyAncestor(hasTestTag("workspace_popup"))
        waitForNode(action)
        compose.onNode(action).assertIsEnabled().performClick()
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

    private fun withTwoPaneSequence(
        includeVideo: Boolean = false,
        locals: Array<ProvidedValue<*>> = emptyArray(),
        onBack: () -> Unit = {},
        detailOverlay: @Composable () -> Unit = {},
        beforeContent: () -> Unit = {},
        configure: (ChatListApiFixture, ArtifactApiFixture) -> List<ArtifactItem>,
        block: (ArtifactApiFixture) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            compose.withViewModelStore { viewModels ->
                val fixture =
                    ArtifactApiFixture(api, includeVideo = includeVideo).apply { install() }
                val items = configure(api, fixture)
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = items.map(ArtifactItem::previewEntry),
                        start = 0,
                    )
                val model = createCatalogModel(viewModels, api) { showArtifactVisit(visit) }
                val page = ArtifactPageState(selectedId = items.first().id)
                beforeContent()
                compose.setContent {
                    CompositionLocalProvider(*locals) {
                        OkouTheme(false) {
                            val saveLauncher =
                                rememberLauncherForActivityResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                ) {}
                            WorkspaceTwoPaneLayout(
                                listWidth = 360,
                                showList = true,
                                showDetail = true,
                                animateNavigation = false,
                                list = { modifier ->
                                    Box(modifier) { Text("Workspace list item") }
                                },
                                detail = { modifier ->
                                    Box(modifier) {
                                        detailOverlay()
                                        ArtifactDocumentHost(
                                            model = model,
                                            visit = visit,
                                            wide = true,
                                            onBack = onBack,
                                            backLabel = ArtifactsR.string.artifact_return_list,
                                            page = page,
                                            saveLauncher = saveLauncher,
                                            actions = rememberArtifactPreviewActions(),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                block(fixture)
            }
        }
    }

    private fun expandPreview(preview: SemanticsNodeInteraction, paneWidth: Dp) {
        compose.onNodeWithContentDescription("Expand preview").performClick()
        compose.onNodeWithContentDescription("Collapse preview").assertIsDisplayed()
        assertTrue(preview.getUnclippedBoundsInRoot().width > paneWidth)
    }

    private fun collapsePreview(preview: SemanticsNodeInteraction, paneWidth: Dp) {
        compose.onNodeWithContentDescription("Collapse preview").performClick()
        compose.onNodeWithContentDescription("Expand preview").assertIsDisplayed()
        assertEquals(paneWidth, preview.getUnclippedBoundsInRoot().width)
    }

    private fun assertWebScrollAcrossExpandCollapse(
        initialView: WebView,
        paneWidth: Dp,
        preview: SemanticsNodeInteraction,
    ) {
        expandPreview(preview, paneWidth)
        compose.runOnIdle {
            val expandedView = checkNotNull(activeWebView())
            assertSame(initialView, expandedView)
            assertEquals(120, expandedView.scrollY)
            expandedView.scrollTo(0, 240)
            assertEquals(240, expandedView.scrollY)
        }

        collapsePreview(preview, paneWidth)
        compose.runOnIdle {
            val collapsedView = checkNotNull(activeWebView())
            assertSame(initialView, collapsedView)
            assertEquals(240, collapsedView.scrollY)
        }
    }

    private fun findPdfView(view: View): PdfView? {
        if (view is PdfView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findPdfView(view.getChildAt(index))?.let {
                    return it
                }
            }
        }
        return null
    }

    private fun activeWebView(): WebView? = compose.runOnIdle {
        WindowInspector.getGlobalWindowViews()
            .asSequence()
            .flatMap { it.allViews }
            .filterIsInstance<WebView>()
            .singleOrNull()
    }
}
