package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactItem as Item
import ai.okou.android.artifacts.ArtifactKind as Kind
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.state.ArtifactPageState
import android.content.*
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.runtime.*
import androidx.compose.runtime.tooling.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.*
import androidx.core.view.allViews
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ArtifactPresentationAndAvatarTest : ActivityFileFixture() {
    private class SlidesEnv(
        val api: ChatListApiFixture,
        val slides: Item,
        val visit: ArtifactPreviewVisit,
        val model: ArtifactCatalogModel,
        val lifecycle: TestLifecycleOwner,
        val page: ArtifactPageState,
    )

    @Test
    fun revokedCatalogPptxKeepsFileBackedNonHostedStateAfterInfoClears(): Unit =
        ChatListApiFixture().use { api ->
            val pptxId = "10000000-1000-4000-8000-000000000066"
            val pptxType =
                "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            val fileUrl = api.server.url("/artifact-bytes/board-slides.pptx").toString()
            var revokeDetail = false
            api.stubCatalogDetail(pptxId) {
                if (revokeDetail) httpStatusResponse(403)
                else
                    """{"id":"$pptxId","kind":"file","title":"Board slides.pptx","thumbnail":null,"createdAt":"2026-12-14T08:00:00.000Z","updatedAt":"2026-12-14T08:30:00.000Z","sourceChatThreadId":"thread-1","file":{"id":"file-pptx-1","filename":"board-slides.pptx","contentType":"$pptxType","size":4096,"url":"$fileUrl","previewImageUrl":null}}"""
                        .toJsonResponse()
            }
            val info = runBlocking { api.service.artifacts.info(pptxId) }
            assertEquals(Kind.PresentationFile, info.item.kind)
            assertEquals(MediaR.string.artifact_presentation, info.item.kind.label())
            assertEquals(UiR.drawable.okou_ic_slideshow, info.item.kind.icon())
            assertEquals(ArtifactPreviewMode.Standard, info.item.kind.previewMode())
            assertFalse(ArtifactPreviewState(pptxId, info.item, info = info).isHosted)
            assertFalse(
                ArtifactPreviewState(pptxId, info.item, problem = ArtifactProblem.Denied).isHosted,
            )
            val hosted = ArtifactPreviewEntry(pptxId, info.item.title, item = info.item).isHosted
            assertFalse(hosted)
            compose.withViewModelStore { viewModels ->
                val model =
                    createCatalogModel(viewModels, api) {
                        select(pptxId, Item(pptxId, "Board slides.pptx", Kind.File, null))
                    }
                val page = ArtifactPageState(selectedId = pptxId)
                compose.setOkouContent {
                    val contract = ActivityResultContracts.StartActivityForResult()
                    val saveLauncher = rememberLauncherForActivityResult(contract) {}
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
                val loaded =
                    waitForPreview(model, pptxId) { it.content == ArtifactContent.Unsupported }
                assertEquals(Kind.PresentationFile, loaded.item?.kind)
                assertFalse(loaded.isHosted)
                assertEquals(Kind.PresentationFile, model.knownArtifactKind(pptxId))
                tag("artifact_preview_title").assertIsDisplayed()
                revokeDetail = true
                compose.runOnIdle(model::pauseAndResume)
                val revoked = waitForPreview(model, pptxId) { it.problem == ArtifactProblem.Denied }
                assertEquals(Kind.PresentationFile, revoked.item?.kind)
                assertNull(revoked.info)
                assertFalse(revoked.isHosted)
                assertEquals(Kind.PresentationFile, model.knownArtifactKind(pptxId))
                tag("artifact_preview_title").assertIsDisplayed()
            }
        }

    @Test
    fun failClosedPresentationInSequenceKeepsFullViewportPresentationViewer(): Unit =
        ChatListApiFixture().use { api ->
            val slidesId = "10000000-1000-4000-8000-000000000077"
            val slides = Item(slidesId, "Quarterly deck", Kind.Presentation, null)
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
                waitAny(hasText("Source unavailable"), 5_000)
                assertNull(model.observePreview(slidesId).value?.item)
                tag("artifact_preview_title").assertTextEquals(slides.title)
                assertPresentationFillsViewport()
            }
        }

    @Test
    @KeyboardInput
    fun sequencePresentationBrowserReturnShowsDeniedStateAfterRestoreAccessLoss() =
        withSlidesFixture(includeImage = true) { env ->
            val restoration = StateRestorationTester(compose)
            restoration.setContent { SlidesSequenceHost(env) }
            val moreActions = waitForMoreActions()
            clickOpenInBrowser()
            denySlidesDetail(env.api, env.slides.id)
            compose.runOnIdle {
                env.lifecycle.currentState = Lifecycle.State.STARTED
                env.model.pauseAndResume()
            }
            waitForPreview(env.model, env.slides.id) { it.problem == ArtifactProblem.Denied }
            restoration.emulateSavedInstanceStateRestore()
            desc(env.slides.title).assertIsNotFocused()
            env.lifecycle.setLifecycle(Lifecycle.State.RESUMED)
            assertDeniedState(moreActions)
            desc("Back to artifacts").requestFocusAndAssert()
        }

    @Test
    @KeyboardInput
    fun sequencePresentationBrowserReturnKeepsManualFocusOnInFlightAccessLoss() =
        withSlidesFixture(includeImage = true) { env ->
            val refreshGate = LatchGate()
            releaseLatches(refreshGate.release) {
                compose.setContent { SlidesSequenceHost(env) }
                val moreActions = waitForMoreActions()
                clickOpenInBrowser()
                denySlidesDetail(env.api, env.slides.id) { refreshGate.hold(10) }
                env.lifecycle.setLifecycle(Lifecycle.State.STARTED)
                compose.runOnIdle {
                    env.lifecycle.currentState = Lifecycle.State.RESUMED
                    env.model.pauseAndResume()
                }
                waitIdle(5_000) { refreshGate.started.count == 0L }
                browserAction().assertIsFocused()
                val back = desc("Back to artifacts")
                back.requestFocusAndAssert()

                refreshGate.release.countDown()
                waitForPreview(env.model, env.slides.id) { it.problem == ArtifactProblem.Denied }
                assertDeniedState(moreActions)
                back.assertIsFocused()
                desc(env.slides.title).assertIsNotFocused()
            }
        }

    @Test
    @KeyboardInput
    fun standalonePresentationFillsViewportRestoresBrowserFocusAndHandlesAccessLoss() =
        withSlidesFixture { env ->
            compose.setContent { SlidesSequenceHost(env, standalone = true) }
            val moreActions = waitForMoreActions()
            compose.waitUntil(5_000) { activeWebView() != null }
            val loaded = checkNotNull(env.model.observePreview(env.slides.id).value)
            assertPresentationFillsViewport()
            val intent = clickOpenInBrowser()
            assertEquals(loaded.info?.browserUrl?.toString(), intent.dataString)
            assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
            env.lifecycle.setLifecycle(Lifecycle.State.STARTED)
            env.lifecycle.setLifecycle(Lifecycle.State.RESUMED)
            browserAction().assertIsFocused()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            denySlidesDetail(env.api, env.slides.id)
            compose.runOnIdle(env.model::pauseAndResume)
            waitForPreview(env.model, env.slides.id) { it.problem == ArtifactProblem.Denied }
            assertDeniedState(moreActions)
            desc("Back to artifacts").requestFocusAndAssert()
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
        includeImage: Boolean = false,
        block: (SlidesEnv) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            compose.withViewModelStore { viewModels ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val slides = fixture.slides.asItem(Kind.Presentation)
                val entries =
                    if (includeImage) {
                        listOf(
                            slides.previewEntry(),
                            fixture.image.asItem(Kind.Image).previewEntry(),
                        )
                    } else listOf(slides.previewEntry())
                val visit = ArtifactPreviewVisit(threadId = null, entries = entries, start = 0)
                val model =
                    createCatalogModel(viewModels, api) {
                        if (includeImage) showArtifactVisit(visit) else select(slides.id, slides)
                    }
                val slidesEnv =
                    SlidesEnv(
                        api,
                        slides,
                        visit,
                        model,
                        TestLifecycleOwner(Lifecycle.State.RESUMED),
                        ArtifactPageState(selectedId = slides.id),
                    )
                block(slidesEnv)
            }
        }
    }

    @Composable
    private fun TestArtifactDocumentHost(
        model: ArtifactCatalogModel,
        visit: ArtifactPreviewVisit,
        page: ArtifactPageState,
        wide: Boolean = false,
        onBack: () -> Unit = {},
        backLabel: Int = ArtifactsR.string.artifact_return_list,
        standalone: Boolean = false,
    ) {
        val saveLauncher =
            rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
        ArtifactDocumentHost(
            model = model,
            visit = visit,
            wide = wide,
            onBack = onBack,
            backLabel = backLabel,
            page = page,
            saveLauncher = saveLauncher,
            scopeTitle = if (standalone) "Presentations" else null,
            standalone =
                if (standalone) StandalonePreviewOptions(ArtifactPreviewMode.HostedWeb) else null,
            actions = rememberArtifactPreviewActions(),
        )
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
                TestArtifactDocumentHost(
                    model = model,
                    visit = visit,
                    page = page,
                    wide = wide,
                    backLabel = backLabel,
                    standalone = standalone,
                )
            }
        }
        if (lifecycle != null)
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle, content = content)
        else content()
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

    private fun waitForPreview(
        model: ArtifactCatalogModel,
        id: String,
        predicate: (ArtifactPreviewState) -> Boolean,
    ): ArtifactPreviewState {
        waitIdle(5_000) { model.observePreview(id).value?.let(predicate) == true }
        return checkNotNull(model.observePreview(id).value)
    }

    private fun assertDeniedState(moreActions: SemanticsNodeInteraction) {
        moreActions.assertDoesNotExist()
        assertDisplayed("You don’t have access to this artifact")
    }

    private fun SemanticsNodeInteraction.requestFocusAndAssert() {
        focus()
        assertIsFocused()
    }

    private fun TestLifecycleOwner.setLifecycle(state: Lifecycle.State) = onIdle {
        currentState = state
    }

    private fun assertPresentationFillsViewport() {
        val previewBounds = tag("artifact_preview").bounds()
        val toolbarBounds = tag("artifact_image_toolbar").bounds()
        val surfaceBounds = tag("artifact_preview_surface").bounds()
        assertEquals(previewBounds.left, surfaceBounds.left)
        assertEquals(previewBounds.right, surfaceBounds.right)
        assertEquals(toolbarBounds.bottom, surfaceBounds.top)
        assertEquals(previewBounds.bottom, surfaceBounds.bottom)
    }

    private fun waitForMoreActions(): SemanticsNodeInteraction {
        val matcher = hasContentDescription("More actions") and inTag("artifact_image_toolbar")
        return awaitAnyMatch(matcher, 5_000)
    }

    private fun browserAction() =
        node(
            hasContentDescription("Open in browser") and
                hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
        )

    private fun clickOpenInBrowser(): Intent {
        // The bar can appear for sharing before the preview grant supplies the browser URL.
        val action =
            hasContentDescription("Open in browser") and
                hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
        awaitAnyMatch(action, 5_000).assertEnabledAndClick()
        return checkNotNull(shadowOf(compose.activity).nextStartedActivity).also {
            assertEquals(Intent.ACTION_VIEW, it.action)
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
