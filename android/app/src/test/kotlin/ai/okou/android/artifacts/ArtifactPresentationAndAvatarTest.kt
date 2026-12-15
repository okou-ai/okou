package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceTwoPaneLayout
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.state.ArtifactPageState
import android.content.Intent
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.setObserver
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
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
import androidx.compose.ui.unit.width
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
            assertEquals(R.string.artifact_avatar, info.item.kind.label())
            assertEquals(R.drawable.ic_videocam, info.item.kind.icon())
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
                            source = ViewerMediaSource.Remote(preview, model = null),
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
    fun hostedPresentationFillsFullViewportAndRestoresBrowserFocusThroughMoreActions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val viewModels = ViewModelStore()
        try {
            compose.activityRule.scenario.recreate()
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides =
                    ArtifactItem(
                        fixture.slides.id,
                        fixture.slides.title,
                        ArtifactKind.Presentation,
                        null,
                    )
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = listOf(slides.previewEntry()),
                        start = 0,
                    )
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply {
                            setActive(true, showCatalog = false)
                            select(slides.id, slides)
                        }
                }
                val page = ArtifactPageState(selectedId = slides.id)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                compose.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                        OkouTheme(false) {
                            val saveLauncher =
                                rememberLauncherForActivityResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                ) {}
                            ArtifactPreviewSequence(
                                model = model,
                                visit = visit,
                                wide = false,
                                onBack = {},
                                backLabel = R.string.artifact_return_list,
                                page = page,
                                saveLauncher = saveLauncher,
                                scopeTitle = "Presentations",
                                standalone =
                                    StandalonePreviewOptions(ArtifactPreviewMode.Presentation),
                            )
                        }
                    }
                }

                val moreActions =
                    compose.onNode(
                        hasContentDescription("More actions") and
                            hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
                    )
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(
                            hasContentDescription("More actions") and
                                hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
                        )
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                val loaded = checkNotNull(model.observePreview(slides.id).value)
                assertTrue(loaded.isHosted)
                assertFalse(loaded.isFullScreenMedia)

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

                moreActions.performClick()
                compose.onNodeWithText("Open in browser").assertIsEnabled().performClick()

                val activity = shadowOf(compose.activity)
                val intent = checkNotNull(activity.nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals(loaded.info?.browserUrl?.toString(), intent.dataString)
                assertFalse(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))

                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
                moreActions.assertIsFocused()
                assertNull(activity.nextStartedActivity)
            }
        } finally {
            compose.runOnUiThread { viewModels.clear() }
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun fileBackedPptxPresentationIsNotTreatedAsHostedSite() {
        val pptxType = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val item = ArtifactItem("pptx-1", "Board slides.pptx", ArtifactKind.PresentationFile, null)
        assertEquals(R.string.artifact_presentation, item.kind.label())
        assertEquals(R.drawable.ic_slideshow, item.kind.icon())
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
        assertEquals(R.string.artifact_presentation, hostedItem.kind.label())
        assertEquals(R.drawable.ic_slideshow, hostedItem.kind.icon())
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
            assertEquals(R.string.artifact_presentation, info.item.kind.label())
            assertEquals(R.drawable.ic_slideshow, info.item.kind.icon())
            assertEquals(ArtifactPreviewMode.Standard, info.item.kind.previewMode())
            assertFalse(ArtifactPreviewState(pptxId, info.item, info = info).isHosted)
            val denied = ArtifactPreviewState(pptxId, info.item, problem = ArtifactProblem.Denied)
            assertFalse(denied.isHosted)
            val entry = ArtifactPreviewEntry(pptxId, info.item.title, item = info.item)
            assertFalse(entry.isHostedPresentation)

            val viewModels = ViewModelStore()
            val model = compose.runOnUiThread {
                ViewModelProvider.create(
                        viewModels,
                        viewModelFactory {
                            initializer {
                                ArtifactCatalogModel(api.service.artifacts) {
                                    throw AssertionError(it)
                                }
                            }
                        },
                    )[ArtifactCatalogModel::class]
                    .apply {
                        val initialItem =
                            ArtifactItem(pptxId, "Board slides.pptx", ArtifactKind.File, null)
                        setActive(true, showCatalog = false)
                        select(pptxId, initialItem)
                    }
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
                            backLabel = R.string.back,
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
    fun sequencePresentationBrowserReturnSuppressesPagingEntryFocusAfterRestore() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val viewModels = ViewModelStore()
        try {
            compose.activityRule.scenario.recreate()
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides =
                    ArtifactItem(
                        fixture.slides.id,
                        fixture.slides.title,
                        ArtifactKind.Presentation,
                        null,
                    )
                val image =
                    ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null)
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = listOf(slides.previewEntry(), image.previewEntry()),
                        start = 0,
                    )
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply {
                            setActive(true, showCatalog = false)
                            showArtifactVisit(visit)
                        }
                }
                val page = ArtifactPageState(selectedId = fixture.slides.id)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                val restoration = StateRestorationTester(compose)
                restoration.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                        OkouTheme(false) {
                            val saveLauncher =
                                rememberLauncherForActivityResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                ) {}
                            ArtifactPreviewSequence(
                                model = model,
                                visit = visit,
                                wide = false,
                                onBack = {},
                                backLabel = R.string.back,
                                page = page,
                                saveLauncher = saveLauncher,
                            )
                        }
                    }
                }

                val moreActionsMatcher =
                    hasContentDescription("More actions") and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
                val moreActions = compose.onNode(moreActionsMatcher)
                compose.waitUntil(5_000) {
                    compose.onAllNodes(moreActionsMatcher).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithContentDescription(fixture.slides.title).assertIsFocused()

                moreActions.performClick()
                compose.onNodeWithText("Open in browser").assertIsEnabled().performClick()
                val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)

                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
                restoration.emulateSavedInstanceStateRestore()
                compose.onNodeWithContentDescription(fixture.slides.title).assertIsNotFocused()

                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
                moreActions.assertIsFocused()
            }
        } finally {
            compose.runOnUiThread { viewModels.clear() }
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun presentationStartupPlaceholderStaysBlankBeforeLoadingAndRespectsInteractivity() {
        val loading = mutableStateOf(false)
        val interactive = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                OkouTheme(false) {
                    ArtifactPresentationStartupPlaceholder(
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
    fun failClosedPresentationInSequenceKeepsFullViewportPresentationViewer() {
        ChatListApiFixture().use { api ->
            val slidesId = "10000000-1000-4000-8000-000000000077"
            val slides = ArtifactItem(slidesId, "Quarterly deck", ArtifactKind.Presentation, null)
            val visit = ArtifactPreviewVisit("thread-1", listOf(slides.previewEntry()), start = 0)
            val unavailable = MutableStateFlow(setOf("thread-1"))
            val viewModels = ViewModelStore()
            val model = compose.runOnUiThread {
                ViewModelProvider.create(
                        viewModels,
                        viewModelFactory {
                            initializer {
                                ArtifactCatalogModel(
                                    api.service.artifacts,
                                    unavailableThreads = unavailable,
                                ) {
                                    throw AssertionError(it)
                                }
                            }
                        },
                    )[ArtifactCatalogModel::class]
                    .apply {
                        setActive(true, showCatalog = false)
                        showArtifactVisit(visit)
                    }
            }
            val page = ArtifactPageState(selectedId = slidesId)
            try {
                compose.setContent {
                    OkouTheme(false) {
                        val saveLauncher =
                            rememberLauncherForActivityResult(
                                ActivityResultContracts.StartActivityForResult(),
                            ) {}
                        ArtifactPreviewSequence(
                            model = model,
                            visit = visit,
                            wide = false,
                            onBack = {},
                            backLabel = R.string.back,
                            page = page,
                            saveLauncher = saveLauncher,
                        )
                    }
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
                    source = ViewerMediaSource.Remote(preview, model = null),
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
    fun sequencePresentationBrowserReturnShowsDeniedStateAfterRestoreAccessLoss() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val viewModels = ViewModelStore()
        try {
            compose.activityRule.scenario.recreate()
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides =
                    ArtifactItem(
                        fixture.slides.id,
                        fixture.slides.title,
                        ArtifactKind.Presentation,
                        null,
                    )
                val image =
                    ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null)
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = listOf(slides.previewEntry(), image.previewEntry()),
                        start = 0,
                    )
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply {
                            setActive(true, showCatalog = false)
                            showArtifactVisit(visit)
                        }
                }
                val page = ArtifactPageState(selectedId = fixture.slides.id)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                val restoration = StateRestorationTester(compose)
                restoration.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                        OkouTheme(false) {
                            val saveLauncher =
                                rememberLauncherForActivityResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                ) {}
                            ArtifactPreviewSequence(
                                model = model,
                                visit = visit,
                                wide = false,
                                onBack = {},
                                backLabel = R.string.artifact_return_list,
                                page = page,
                                saveLauncher = saveLauncher,
                            )
                        }
                    }
                }

                val moreActionsMatcher =
                    hasContentDescription("More actions") and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
                val moreActions = compose.onNode(moreActionsMatcher)
                compose.waitUntil(5_000) {
                    compose.onAllNodes(moreActionsMatcher).fetchSemanticsNodes().isNotEmpty()
                }
                moreActions.performClick()
                compose.onNodeWithText("Open in browser").assertIsEnabled().performClick()
                val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)

                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath ==
                            "/api/artifacts/catalog/${fixture.slides.id}"
                    ) {
                        MockResponse().setResponseCode(403)
                    } else previous(request)
                }
                compose.runOnIdle {
                    lifecycle.currentState = Lifecycle.State.STARTED
                    model.pause()
                    model.resume()
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.observePreview(fixture.slides.id).value?.problem ==
                            ArtifactProblem.Denied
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
        } finally {
            compose.runOnUiThread { viewModels.clear() }
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun sequencePresentationBrowserReturnKeepsMoreActionsFocusedUntilInFlightAccessLoss() =
        verifySequencePresentationInFlightAccessLoss(moveFocus = false)

    @Test
    fun sequencePresentationBrowserReturnKeepsManualFocusOnInFlightAccessLoss() =
        verifySequencePresentationInFlightAccessLoss(moveFocus = true)

    private fun verifySequencePresentationInFlightAccessLoss(moveFocus: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val viewModels = ViewModelStore()
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        try {
            compose.activityRule.scenario.recreate()
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides =
                    ArtifactItem(
                        fixture.slides.id,
                        fixture.slides.title,
                        ArtifactKind.Presentation,
                        null,
                    )
                val image =
                    ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null)
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = listOf(slides.previewEntry(), image.previewEntry()),
                        start = 0,
                    )
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply {
                            setActive(true, showCatalog = false)
                            showArtifactVisit(visit)
                        }
                }
                val page = ArtifactPageState(selectedId = fixture.slides.id)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                compose.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                        OkouTheme(false) {
                            val saveLauncher =
                                rememberLauncherForActivityResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                ) {}
                            ArtifactPreviewSequence(
                                model = model,
                                visit = visit,
                                wide = false,
                                onBack = {},
                                backLabel = R.string.artifact_return_list,
                                page = page,
                                saveLauncher = saveLauncher,
                            )
                        }
                    }
                }

                val moreActionsMatcher =
                    hasContentDescription("More actions") and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
                val moreActions = compose.onNode(moreActionsMatcher)
                compose.waitUntil(5_000) {
                    compose.onAllNodes(moreActionsMatcher).fetchSemanticsNodes().isNotEmpty()
                }
                moreActions.performClick()
                compose.onNodeWithText("Open in browser").assertIsEnabled().performClick()
                val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)

                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath ==
                            "/api/artifacts/catalog/${fixture.slides.id}"
                    ) {
                        refreshStarted.countDown()
                        check(releaseRefresh.await(10, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(403)
                    } else previous(request)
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
            compose.runOnUiThread { viewModels.clear() }
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun standalonePresentationBrowserReturnShowsDeniedStateAfterAccessLoss() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val viewModels = ViewModelStore()
        try {
            compose.activityRule.scenario.recreate()
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides =
                    ArtifactItem(
                        fixture.slides.id,
                        fixture.slides.title,
                        ArtifactKind.Presentation,
                        null,
                    )
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = listOf(slides.previewEntry()),
                        start = 0,
                    )
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply {
                            setActive(true, showCatalog = false)
                            select(slides.id, slides)
                        }
                }
                val page = ArtifactPageState(selectedId = slides.id)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                compose.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                        OkouTheme(false) {
                            val saveLauncher =
                                rememberLauncherForActivityResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                ) {}
                            ArtifactPreviewSequence(
                                model = model,
                                visit = visit,
                                wide = false,
                                onBack = {},
                                backLabel = R.string.artifact_return_list,
                                page = page,
                                saveLauncher = saveLauncher,
                                scopeTitle = "Presentations",
                                standalone =
                                    StandalonePreviewOptions(ArtifactPreviewMode.Presentation),
                            )
                        }
                    }
                }

                val moreActionsMatcher =
                    hasContentDescription("More actions") and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
                val moreActions = compose.onNode(moreActionsMatcher)
                compose.waitUntil(5_000) {
                    compose.onAllNodes(moreActionsMatcher).fetchSemanticsNodes().isNotEmpty()
                }
                moreActions.performClick()
                compose.onNodeWithText("Open in browser").assertIsEnabled().performClick()
                val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)

                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
                compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
                moreActions.assertIsFocused()

                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath ==
                            "/api/artifacts/catalog/${fixture.slides.id}"
                    ) {
                        MockResponse().setResponseCode(403)
                    } else previous(request)
                }
                compose.runOnIdle {
                    model.pause()
                    model.resume()
                }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.observePreview(fixture.slides.id).value?.problem ==
                            ArtifactProblem.Denied
                    }
                }
                moreActions.assertDoesNotExist()
                compose.onNodeWithText("You don’t have access to this artifact").assertIsDisplayed()

                val back = compose.onNodeWithContentDescription("Back to artifacts")
                back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                back.assertIsFocused()
            }
        } finally {
            compose.runOnUiThread { viewModels.clear() }
            instrumentation.resetInTouchMode()
        }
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
    fun standaloneWidePresentationPreservesWebScrollAcrossExpandAndCollapse() {
        val viewModels = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides =
                    ArtifactItem(
                        fixture.slides.id,
                        fixture.slides.title,
                        ArtifactKind.Presentation,
                        null,
                    )
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = listOf(slides.previewEntry()),
                        start = 0,
                    )
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply {
                            setActive(true, showCatalog = false)
                            select(slides.id, slides)
                        }
                }
                val page = ArtifactPageState(selectedId = slides.id)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                compose.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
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
                                list = { modifier -> Box(modifier) { Text("Artifacts list") } },
                                detail = { modifier ->
                                    Box(modifier) {
                                        ArtifactPreviewSequence(
                                            model = model,
                                            visit = visit,
                                            wide = true,
                                            onBack = {},
                                            backLabel = R.string.artifact_return_list,
                                            page = page,
                                            saveLauncher = saveLauncher,
                                            scopeTitle = "Presentations",
                                            standalone =
                                                StandalonePreviewOptions(
                                                    ArtifactPreviewMode.Presentation,
                                                ),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                compose.waitUntil(5_000) { activeWebView() != null }
                val preview = compose.onNodeWithTag("artifact_preview")
                val paneWidth = preview.getUnclippedBoundsInRoot().width
                val initialView = checkNotNull(activeWebView())
                val initialUrl =
                    checkNotNull(compose.runOnIdle { shadowOf(initialView).lastLoadedUrl })
                compose.runOnIdle {
                    initialView.webViewClient.onPageCommitVisible(initialView, initialUrl)
                    initialView.webViewClient.onPageFinished(initialView, initialUrl)
                    initialView.scrollTo(0, 120)
                    assertEquals(120, initialView.scrollY)
                }

                compose.onNodeWithContentDescription("Expand preview").performClick()
                compose.onNodeWithContentDescription("Collapse preview").assertIsDisplayed()
                assertTrue(preview.getUnclippedBoundsInRoot().width > paneWidth)
                compose.runOnIdle {
                    val expandedView = checkNotNull(activeWebView())
                    assertSame(initialView, expandedView)
                    assertEquals(120, expandedView.scrollY)
                    expandedView.scrollTo(0, 240)
                    assertEquals(240, expandedView.scrollY)
                }

                compose.onNodeWithContentDescription("Collapse preview").performClick()
                compose.onNodeWithContentDescription("Expand preview").assertIsDisplayed()
                assertEquals(paneWidth, preview.getUnclippedBoundsInRoot().width)
                compose.runOnIdle {
                    val collapsedView = checkNotNull(activeWebView())
                    assertSame(initialView, collapsedView)
                    assertEquals(240, collapsedView.scrollY)
                }
            }
        } finally {
            compose.runOnUiThread { viewModels.clear() }
        }
    }

    @Test
    fun standalonePresentationRestoresWebScrollAcrossSavedInstanceStateRestore() {
        val viewModels = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides =
                    ArtifactItem(
                        fixture.slides.id,
                        fixture.slides.title,
                        ArtifactKind.Presentation,
                        null,
                    )
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply {
                            setActive(true, showCatalog = false)
                            select(slides.id, slides)
                        }
                }
                val page = ArtifactPageState(selectedId = slides.id)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                val restoration = StateRestorationTester(compose)
                restoration.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                        OkouTheme(false) {
                            val saveLauncher =
                                rememberLauncherForActivityResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                ) {}
                            val visit =
                                remember(slides.id) {
                                    ArtifactPreviewVisit(
                                        threadId = null,
                                        entries = listOf(slides.previewEntry()),
                                        start = 0,
                                    )
                                }
                            ArtifactPreviewSequence(
                                model = model,
                                visit = visit,
                                wide = false,
                                onBack = {},
                                backLabel = R.string.artifact_return_list,
                                page = page,
                                saveLauncher = saveLauncher,
                                scopeTitle = "Presentations",
                                standalone =
                                    StandalonePreviewOptions(ArtifactPreviewMode.Presentation),
                            )
                        }
                    }
                }

                compose.waitUntil(5_000) { activeWebView() != null }
                val initialView = checkNotNull(activeWebView())
                val initialUrl =
                    checkNotNull(compose.runOnIdle { shadowOf(initialView).lastLoadedUrl })
                compose.runOnIdle {
                    initialView.webViewClient.onPageCommitVisible(initialView, initialUrl)
                    initialView.webViewClient.onPageFinished(initialView, initialUrl)
                    initialView.scrollTo(0, 120)
                    assertEquals(120, initialView.scrollY)
                }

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
        } finally {
            compose.runOnUiThread { viewModels.clear() }
        }
    }

    @Test
    fun sequenceWidePresentationPreservesWebScrollAcrossExpandAndCollapse() {
        val viewModels = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides =
                    ArtifactItem(
                        fixture.slides.id,
                        fixture.slides.title,
                        ArtifactKind.Presentation,
                        null,
                    )
                val image =
                    ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null)
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = listOf(slides.previewEntry(), image.previewEntry()),
                        start = 0,
                    )
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                        .apply {
                            setActive(true, showCatalog = false)
                            showArtifactVisit(visit)
                        }
                }
                val page = ArtifactPageState(selectedId = fixture.slides.id)
                val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
                compose.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                        OkouTheme(false) {
                            val saveLauncher =
                                rememberLauncherForActivityResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                ) {}
                            ArtifactPreviewSequence(
                                model = model,
                                visit = visit,
                                wide = true,
                                onBack = {},
                                backLabel = R.string.artifact_return_list,
                                page = page,
                                saveLauncher = saveLauncher,
                            )
                        }
                    }
                }

                compose.waitUntil(5_000) { activeWebView() != null }
                val initialView = checkNotNull(activeWebView())
                val initialUrl =
                    checkNotNull(compose.runOnIdle { shadowOf(initialView).lastLoadedUrl })
                compose.runOnIdle {
                    initialView.webViewClient.onPageCommitVisible(initialView, initialUrl)
                    initialView.webViewClient.onPageFinished(initialView, initialUrl)
                    initialView.scrollTo(0, 120)
                    assertEquals(120, initialView.scrollY)
                }

                compose.onNodeWithContentDescription("Expand preview").performClick()
                compose.onNodeWithContentDescription("Collapse preview").assertIsDisplayed()
                compose.runOnIdle {
                    val expandedView = checkNotNull(activeWebView())
                    assertSame(initialView, expandedView)
                    assertEquals(120, expandedView.scrollY)
                    expandedView.scrollTo(0, 240)
                    assertEquals(240, expandedView.scrollY)
                }

                compose.onNodeWithContentDescription("Collapse preview").performClick()
                compose.onNodeWithContentDescription("Expand preview").assertIsDisplayed()
                compose.runOnIdle {
                    val collapsedView = checkNotNull(activeWebView())
                    assertSame(initialView, collapsedView)
                    assertEquals(240, collapsedView.scrollY)
                }
            }
        } finally {
            compose.runOnUiThread { viewModels.clear() }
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
