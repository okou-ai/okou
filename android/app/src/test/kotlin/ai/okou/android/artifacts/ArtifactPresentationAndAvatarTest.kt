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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.setObserver
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.width
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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

    @Test
    fun avatarArtifactDetailForwardsThumbnailUpdatedAtAndVideoFlags() = runBlocking {
        ChatListApiFixture().use { api ->
            val avatarId = "10000000-1000-4000-8000-000000000099"
            val posterUrl = api.server.url("/artifact-bytes/avatar-poster.png").toString()
            val videoUrl = api.server.url("/artifact-bytes/avatar.mp4").toString()
            val updatedAt = "2026-12-14T08:30:00.000Z"
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/$avatarId") {
                    MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                            """
                            {
                              "id": "$avatarId",
                              "kind": "avatar",
                              "title": "Host avatar intro",
                              "thumbnail": {"url": "$posterUrl"},
                              "createdAt": "2026-12-14T08:00:00.000Z",
                              "updatedAt": "$updatedAt",
                              "sourceChatThreadId": "thread-1",
                              "file": {
                                "id": "file-avatar-1",
                                "filename": "avatar.mp4",
                                "contentType": "video/mp4",
                                "size": 2048,
                                "url": "$videoUrl",
                                "previewImageUrl": null
                              },
                              "model": "avatar-v1",
                              "durationSeconds": 12.5
                            }
                            """
                                .trimIndent(),
                        )
                } else previous(request)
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
        val media =
            ArtifactContent.Media(
                url = "https://cdn.example.test/avatar.mp4".toHttpUrl(),
                video = true,
            )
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
            compose.waitUntil(5_000) {
                compose
                    .onAllNodes(hasContentDescription("Pause"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    @Test
    fun hostedPresentationFillsFullViewportAndRestoresBrowserFocusThroughMoreActions() =
        withSlidesFixture(nonTouchMode = true) { _, _, slides, visit, model, lifecycle ->
            val page = ArtifactPageState(selectedId = visit.entries.first().source)
            compose.setContent {
                SlidesSequenceHost(model, visit, page, lifecycle, standalone = true)
            }

            val moreActions = waitForMoreActions()
            val loaded = checkNotNull(model.observePreview(slides.id).value)
            assertTrue(loaded.isHosted)
            assertFalse(loaded.isFullScreenMedia)
            compose.waitUntil(5_000) { activeWebView() != null }
            assertTrue(activeWebView() is PresentationWebView)

            val previewBounds = compose.onNodeWithTag("artifact_preview").getUnclippedBoundsInRoot()
            val toolbarBounds =
                compose.onNodeWithTag("artifact_image_toolbar").getUnclippedBoundsInRoot()
            val surfaceBounds =
                compose.onNodeWithTag("artifact_preview_surface").getUnclippedBoundsInRoot()
            assertEquals(previewBounds.left, surfaceBounds.left)
            assertEquals(previewBounds.right, surfaceBounds.right)
            assertEquals(toolbarBounds.bottom, surfaceBounds.top)
            assertEquals(previewBounds.bottom, surfaceBounds.bottom)

            val intent = clickOpenInBrowser(moreActions)
            assertEquals(loaded.info?.browserUrl?.toString(), intent.dataString)
            assertFalse(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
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
        val linkIds =
            listOf(
                attachmentId,
                "/artifacts/0123456789abcdef0123456789abcdef.pptx",
                "https://a.okou.io/abc1234567.pptx",
            )
        for (source in linkIds) {
            val fileItem =
                ArtifactItem(source, "Board slides.pptx", ArtifactKind.PresentationFile, null)
            val entry = ArtifactPreviewEntry(source, fileItem.title, item = fileItem)
            assertFalse(entry.isHostedPresentation)
            assertFalse(entry.isImage)
            assertEquals(ArtifactPreviewMode.Standard, entry.previewMode)
            assertFalse(ArtifactPreviewState(source, fileItem).isHosted)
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
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/$pptxId") {
                    if (revokeDetail) {
                        MockResponse().setResponseCode(403)
                    } else {
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """
                                {
                                  "id": "$pptxId",
                                  "kind": "file",
                                  "title": "Board slides.pptx",
                                  "thumbnail": null,
                                  "createdAt": "2026-12-14T08:00:00.000Z",
                                  "updatedAt": "2026-12-14T08:30:00.000Z",
                                  "sourceChatThreadId": "thread-1",
                                  "file": {
                                    "id": "file-pptx-1",
                                    "filename": "board-slides.pptx",
                                    "contentType": "$pptxType",
                                    "size": 4096,
                                    "url": "$fileUrl",
                                    "previewImageUrl": null
                                  }
                                }
                                """
                                    .trimIndent(),
                            )
                    }
                } else previous(request)
            }

            val info = runBlocking { api.service.artifacts.info(pptxId) }
            assertEquals(ArtifactKind.PresentationFile, info.item.kind)
            assertEquals(MediaR.string.artifact_presentation, info.item.kind.label())
            assertEquals(UiR.drawable.okou_ic_slideshow, info.item.kind.icon())
            assertEquals(ArtifactPreviewMode.Standard, info.item.kind.previewMode())
            assertFalse(ArtifactPreviewState(pptxId, info.item, info = info).isHosted)
            val denied = ArtifactPreviewState(pptxId, info.item, problem = ArtifactProblem.Denied)
            assertFalse(denied.isHosted)
            val entry = ArtifactPreviewEntry(pptxId, info.item.title, item = info.item)
            assertFalse(entry.isHostedPresentation)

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

                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.observePreview(pptxId).value?.content == ArtifactContent.Unsupported
                    }
                }
                val loaded = checkNotNull(model.observePreview(pptxId).value)
                assertEquals(ArtifactKind.PresentationFile, loaded.item?.kind)
                assertFalse(loaded.isHosted)
                assertEquals(ArtifactKind.PresentationFile, model.knownArtifactKind(pptxId))
                compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()

                revokeDetail = true
                compose.runOnIdle {
                    model.pause()
                    model.resume()
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.observePreview(pptxId).value?.problem == ArtifactProblem.Denied
                    }
                }
                val revoked = checkNotNull(model.observePreview(pptxId).value)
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
        withSlidesFixture(nonTouchMode = true, includeImage = true) {
            _,
            fixture,
            _,
            visit,
            model,
            lifecycle ->
            val page = ArtifactPageState(selectedId = fixture.slides.id)
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                SlidesSequenceHost(model, visit, page, lifecycle, backLabel = UiR.string.back)
            }

            val moreActions = waitForMoreActions()
            compose.onNodeWithContentDescription(fixture.slides.title).assertIsFocused()

            clickOpenInBrowser(moreActions)

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithContentDescription(fixture.slides.title).assertIsNotFocused()

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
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
                        mode = ArtifactPreviewMode.Presentation,
                        loading = loading.value,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()

        compose.runOnIdle { loading.value = true }
        compose
            .onNodeWithTag("artifact_preview_loading")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))

        compose.runOnIdle { interactive.value = false }
        compose
            .onNodeWithTag("artifact_preview_loading")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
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
            skeleton
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))

            compose.runOnIdle { Snapshot.withMutableSnapshot { active.value = true } }
            compose.mainClock.advanceTimeByFrame()
            skeleton
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))

            compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
            skeleton
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )

            compose.runOnIdle { Snapshot.withMutableSnapshot { interactive.value = false } }
            compose.mainClock.advanceTimeByFrame()
            skeleton
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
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

                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(hasText("Source unavailable"))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                assertNull(model.observePreview(slidesId).value?.item)
                compose.onNodeWithTag("artifact_preview_title").assertDoesNotExist()
                val previewBounds =
                    compose.onNodeWithTag("artifact_preview").getUnclippedBoundsInRoot()
                val toolbarBounds =
                    compose.onNodeWithTag("artifact_image_toolbar").getUnclippedBoundsInRoot()
                val surfaceBounds =
                    compose.onNodeWithTag("artifact_preview_surface").getUnclippedBoundsInRoot()
                assertEquals(previewBounds.left, surfaceBounds.left)
                assertEquals(previewBounds.right, surfaceBounds.right)
                assertEquals(toolbarBounds.bottom, surfaceBounds.top)
                assertEquals(previewBounds.bottom, surfaceBounds.bottom)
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
        withSlidesFixture(nonTouchMode = true, includeImage = true) {
            api,
            fixture,
            _,
            visit,
            model,
            lifecycle ->
            val page = ArtifactPageState(selectedId = fixture.slides.id)
            val restoration = StateRestorationTester(compose)
            restoration.setContent { SlidesSequenceHost(model, visit, page, lifecycle) }

            val moreActions = waitForMoreActions()
            clickOpenInBrowser(moreActions)

            denySlidesDetail(api, fixture.slides.id)
            compose.runOnIdle {
                lifecycle.currentState = Lifecycle.State.STARTED
                model.pause()
                model.resume()
            }
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    model.observePreview(fixture.slides.id).value?.problem == ArtifactProblem.Denied
                }
            }
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithContentDescription(fixture.slides.title).assertIsNotFocused()

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
            moreActions.assertDoesNotExist()
            compose.onNodeWithText("You don’t have access to this artifact").assertIsDisplayed()
            val back = compose.onNodeWithContentDescription("Back to artifacts")
            back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            back.assertIsFocused()
        }

    @Test
    fun sequencePresentationBrowserReturnKeepsMoreActionsFocusedUntilInFlightAccessLoss() =
        verifySequencePresentationInFlightAccessLoss(moveFocus = false)

    @Test
    fun sequencePresentationBrowserReturnKeepsManualFocusOnInFlightAccessLoss() =
        verifySequencePresentationInFlightAccessLoss(moveFocus = true)

    private fun verifySequencePresentationInFlightAccessLoss(moveFocus: Boolean) {
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        try {
            withSlidesFixture(nonTouchMode = true, includeImage = true) {
                api,
                fixture,
                _,
                visit,
                model,
                lifecycle ->
                val page = ArtifactPageState(selectedId = fixture.slides.id)
                compose.setContent { SlidesSequenceHost(model, visit, page, lifecycle) }

                val moreActions = waitForMoreActions()
                clickOpenInBrowser(moreActions)

                denySlidesDetail(api, fixture.slides.id) {
                    refreshStarted.countDown()
                    check(releaseRefresh.await(10, TimeUnit.SECONDS))
                }
                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
                compose.runOnIdle {
                    lifecycle.currentState = Lifecycle.State.RESUMED
                    model.pause()
                    model.resume()
                }
                compose.waitUntil(5_000) { compose.runOnIdle { refreshStarted.count == 0L } }
                moreActions.assertIsFocused()

                val back = compose.onNodeWithContentDescription("Back to artifacts")
                if (moveFocus) {
                    back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                    back.assertIsFocused()
                }

                releaseRefresh.countDown()
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.observePreview(fixture.slides.id).value?.problem ==
                            ArtifactProblem.Denied
                    }
                }
                moreActions.assertDoesNotExist()
                compose.onNodeWithText("You don’t have access to this artifact").assertIsDisplayed()
                if (moveFocus) {
                    back.assertIsFocused()
                    compose.onNodeWithContentDescription(fixture.slides.title).assertIsNotFocused()
                } else {
                    back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                    back.assertIsFocused()
                }
            }
        } finally {
            releaseRefresh.countDown()
        }
    }

    @Test
    fun standalonePresentationBrowserReturnShowsDeniedStateAfterAccessLoss() =
        withSlidesFixture(nonTouchMode = true) { api, fixture, _, visit, model, lifecycle ->
            val page = ArtifactPageState(selectedId = visit.entries.first().source)
            compose.setContent {
                SlidesSequenceHost(model, visit, page, lifecycle, standalone = true)
            }

            val moreActions = waitForMoreActions()
            clickOpenInBrowser(moreActions)

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
            moreActions.assertIsFocused()

            denySlidesDetail(api, fixture.slides.id)
            compose.runOnIdle {
                model.pause()
                model.resume()
            }
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    model.observePreview(fixture.slides.id).value?.problem == ArtifactProblem.Denied
                }
            }
            moreActions.assertDoesNotExist()
            compose.onNodeWithText("You don’t have access to this artifact").assertIsDisplayed()

            val back = compose.onNodeWithContentDescription("Back to artifacts")
            back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            back.assertIsFocused()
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
                assertEquals(offset, view.scrollY)
                assertEquals(loaded, counter.passes)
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
        withSlidesFixture { _, _, _, visit, model, lifecycle ->
            val page = ArtifactPageState(selectedId = visit.entries.first().source)
            compose.setContent {
                WorkspaceTwoPaneLayout(
                    listWidth = 360,
                    showList = true,
                    showDetail = true,
                    animateNavigation = false,
                    list = { modifier -> Box(modifier) { Text("Artifacts list") } },
                    detail = { modifier ->
                        Box(modifier) {
                            SlidesSequenceHost(
                                model,
                                visit,
                                page,
                                lifecycle,
                                wide = true,
                                standalone = true,
                            )
                        }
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
        withSlidesFixture { _, _, slides, _, model, lifecycle ->
            val page = ArtifactPageState(selectedId = slides.id)
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                val visit =
                    remember(slides.id) {
                        ArtifactPreviewVisit(
                            threadId = null,
                            entries = listOf(slides.previewEntry()),
                            start = 0,
                        )
                    }
                SlidesSequenceHost(model, visit, page, lifecycle, standalone = true)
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
        withSlidesFixture(includeImage = true) { _, _, _, visit, model, lifecycle ->
            val page = ArtifactPageState(selectedId = visit.entries.first().source)
            compose.setContent { SlidesSequenceHost(model, visit, page, lifecycle, wide = true) }
            val initialView = awaitLoadedWebView(scrollY = 120)
            assertWebScrollAcrossExpandCollapse(initialView)
        }

    private fun createCatalogModel(
        viewModels: ViewModelStore,
        api: ChatListApiFixture,
        unavailableThreads: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet()),
        configure: ArtifactCatalogModel.() -> Unit,
    ): ArtifactCatalogModel = compose.runOnUiThread {
        ViewModelProvider.create(
                viewModels,
                viewModelFactory {
                    initializer {
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailableThreads,
                        ) {
                            throw AssertionError(it)
                        }
                    }
                },
            )[ArtifactCatalogModel::class]
            .apply {
                setActive(true, showCatalog = false)
                configure()
            }
    }

    private fun withSlidesFixture(
        nonTouchMode: Boolean = false,
        includeImage: Boolean = false,
        block:
            (
                api: ChatListApiFixture,
                fixture: ArtifactApiFixture,
                slides: ArtifactItem,
                visit: ArtifactPreviewVisit,
                model: ArtifactCatalogModel,
                lifecycle: TestLifecycleOwner,
            ) -> Unit,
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
                    api,
                    fixture,
                    slides,
                    visit,
                    model,
                    TestLifecycleOwner(Lifecycle.State.RESUMED),
                )
            }
        } finally {
            compose.runOnUiThread { viewModels.clear() }
            if (nonTouchMode) instrumentation.resetInTouchMode()
        }
    }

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

    private fun waitForMoreActions(): SemanticsNodeInteraction {
        val matcher =
            hasContentDescription("More actions") and
                hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
        compose.waitUntil(5_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
        return compose.onNode(matcher)
    }

    private fun clickOpenInBrowser(moreActions: SemanticsNodeInteraction): Intent {
        moreActions.performClick()
        compose.onNodeWithText("Open in browser").assertIsEnabled().performClick()
        return checkNotNull(shadowOf(compose.activity).nextStartedActivity).also {
            assertEquals(Intent.ACTION_VIEW, it.action)
        }
    }

    private fun denySlidesDetail(
        api: ChatListApiFixture,
        slidesId: String,
        beforeResponse: (() -> Unit)? = null,
    ) {
        val previous = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/$slidesId") {
                beforeResponse?.invoke()
                MockResponse().setResponseCode(403)
            } else previous(request)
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
        paneWidth: androidx.compose.ui.unit.Dp? = null,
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

    @Test
    fun presentationHorizontalTouchCoordinatorRespectsBoundariesVerticalScrollAndPinch() {
        val coordinator = PresentationHorizontalTouchCoordinator(touchSlopPx = 10f)

        // No horizontal overflow: horizontal drags hand off; vertical and pinch stay with WebView.
        assertFalse(
            coordinator.onActionDown(
                x = 100f,
                y = 100f,
                canScrollLeft = false,
                canScrollRight = false,
            ),
        )
        assertFalse(coordinator.onActionMove(x = 130f, y = 100f, pointerCount = 1))
        assertEquals(PresentationTouchOwner.Pager, coordinator.owner)
        assertFalse(coordinator.onGestureEnd())
        assertEquals(PresentationTouchOwner.Undecided, coordinator.owner)

        assertFalse(
            coordinator.onActionDown(
                x = 100f,
                y = 100f,
                canScrollLeft = false,
                canScrollRight = false,
            ),
        )
        assertTrue(coordinator.onActionMove(x = 104f, y = 130f, pointerCount = 1))
        assertEquals(PresentationTouchOwner.WebView, coordinator.owner)
        assertFalse(coordinator.onGestureEnd())

        assertFalse(
            coordinator.onActionDown(
                x = 100f,
                y = 100f,
                canScrollLeft = false,
                canScrollRight = false,
            ),
        )
        assertTrue(coordinator.onPointerDown())
        assertEquals(PresentationTouchOwner.WebView, coordinator.owner)
        assertTrue(coordinator.onActionMove(x = 160f, y = 100f, pointerCount = 2))
        assertFalse(coordinator.onGestureEnd())

        // Left edge with right overflow: rightward drag (+dx) hands off; leftward drag (-dx) locks.
        assertTrue(
            coordinator.onActionDown(
                x = 100f,
                y = 100f,
                canScrollLeft = false,
                canScrollRight = true,
            ),
        )
        assertTrue(coordinator.onActionMove(x = 105f, y = 100f, pointerCount = 1))
        assertEquals(PresentationTouchOwner.Undecided, coordinator.owner)
        assertFalse(coordinator.onActionMove(x = 125f, y = 100f, pointerCount = 1))
        assertEquals(PresentationTouchOwner.Pager, coordinator.owner)
        assertFalse(coordinator.onGestureEnd())

        assertTrue(
            coordinator.onActionDown(
                x = 100f,
                y = 100f,
                canScrollLeft = false,
                canScrollRight = true,
            ),
        )
        assertTrue(coordinator.onActionMove(x = 70f, y = 100f, pointerCount = 1))
        assertEquals(PresentationTouchOwner.WebView, coordinator.owner)
        // Reversing direction mid-gesture keeps WebView ownership until gesture end.
        assertTrue(coordinator.onActionMove(x = 180f, y = 100f, pointerCount = 1))
        assertEquals(PresentationTouchOwner.WebView, coordinator.owner)
        assertFalse(coordinator.onGestureEnd())

        // Right edge with left overflow: leftward drag (-dx) hands off; rightward drag (+dx) locks.
        assertTrue(
            coordinator.onActionDown(
                x = 100f,
                y = 100f,
                canScrollLeft = true,
                canScrollRight = false,
            ),
        )
        assertFalse(coordinator.onActionMove(x = 70f, y = 100f, pointerCount = 1))
        assertEquals(PresentationTouchOwner.Pager, coordinator.owner)
        assertFalse(coordinator.onGestureEnd())

        assertTrue(
            coordinator.onActionDown(
                x = 100f,
                y = 100f,
                canScrollLeft = true,
                canScrollRight = false,
            ),
        )
        assertTrue(coordinator.onActionMove(x = 130f, y = 100f, pointerCount = 1))
        assertEquals(PresentationTouchOwner.WebView, coordinator.owner)
        assertFalse(coordinator.onGestureEnd())

        // Middle of overflowing content: both directions stay owned by WebView.
        assertTrue(
            coordinator.onActionDown(
                x = 100f,
                y = 100f,
                canScrollLeft = true,
                canScrollRight = true,
            ),
        )
        assertTrue(coordinator.onActionMove(x = 130f, y = 100f, pointerCount = 1))
        assertEquals(PresentationTouchOwner.WebView, coordinator.owner)
        assertFalse(coordinator.onGestureEnd())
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
                        if (dropRightMidDrag && moveCount >= 2) {
                            canScrollRight = false
                        }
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

        // Non-overflowing presentation hands off both horizontal directions to HorizontalPager.
        webView.performTouchInput {
            swipe(
                start = Offset(width * 0.8f, centerY),
                end = Offset(width * 0.2f, centerY),
            )
        }
        awaitSettled(2)
        pager.performTouchInput { swipeRight() }
        awaitSettled(1)
        webView.performTouchInput {
            swipe(
                start = Offset(width * 0.2f, centerY),
                end = Offset(width * 0.8f, centerY),
            )
        }
        awaitSettled(0)
        pager.performTouchInput { swipeLeft() }
        awaitSettled(1)

        // Overflowing at left edge: inward swipeLeft stays with WebView even if reaching the edge
        // mid-drag; vertical swipe stays with WebView; fresh swipeRight hands off to Page 0.
        canScrollLeft = false
        canScrollRight = true
        dropRightMidDrag = true
        observedMoves = 0
        webView.performTouchInput {
            swipe(
                start = Offset(width * 0.8f, centerY),
                end = Offset(width * 0.2f, centerY),
            )
        }
        compose.waitForIdle()
        assertEquals(1, settledPage)
        assertTrue(observedMoves > 0)
        dropRightMidDrag = false

        canScrollLeft = false
        canScrollRight = true
        webView.performTouchInput { swipeUp() }
        compose.waitForIdle()
        assertEquals(1, settledPage)

        webView.performTouchInput {
            swipe(
                start = Offset(width * 0.2f, centerY),
                end = Offset(width * 0.8f, centerY),
            )
        }
        awaitSettled(0)
        pager.performTouchInput { swipeLeft() }
        awaitSettled(1)

        // Overflowing at right edge: inward swipeRight stays with WebView; fresh swipeLeft hands
        // off to Page 2.
        canScrollLeft = true
        canScrollRight = false
        observedMoves = 0
        webView.performTouchInput {
            swipe(
                start = Offset(width * 0.2f, centerY),
                end = Offset(width * 0.8f, centerY),
            )
        }
        compose.waitForIdle()
        assertEquals(1, settledPage)
        assertTrue(observedMoves > 0)

        webView.performTouchInput {
            swipe(
                start = Offset(width * 0.8f, centerY),
                end = Offset(width * 0.2f, centerY),
            )
        }
        awaitSettled(2)
    }

    private fun activeWebView(): WebView? = compose.runOnIdle {
        WindowInspector.getGlobalWindowViews()
            .asSequence()
            .flatMap { it.allViews }
            .filterIsInstance<WebView>()
            .singleOrNull()
    }
}
