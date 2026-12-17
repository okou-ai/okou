package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactDetailPane
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.rememberArtifactSaveLauncher
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.state.rememberArtifactPageState
import android.os.Looper
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ColdStartArtifactPreviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun restoredSearchPreviewCanCloseWhileWaitingForTheWorkspace() {
        var closed = false
        var recovering by mutableStateOf(false)
        var selected by mutableStateOf("restored-artifact")
        compose.setContent {
            OkouTheme(false) {
                SearchArtifactPreviewHost(
                    model = null,
                    searchArtifactId = selected,
                    onClose = { closed = true },
                    startupRecovery = if (recovering) ({ Text("Retry workspace") }) else null,
                )
            }
        }
        val close = compose.onNodeWithContentDescription("Close artifact preview")
        close.assertIsDisplayed().assertIsEnabled()
        val toolbar = compose.onNodeWithTag("artifact_image_toolbar")
        val scope = compose.onNodeWithTag("artifact_preview_scope_title")
        toolbar.assertHeightIsEqualTo(64.dp)
        scope.assertTextEquals("Search results")
        val backTouch = close.fetchSemanticsNode().touchBoundsInRoot
        val minimumAction = with(compose.density) { 48.dp.roundToPx() }
        assertTrue(backTouch.width >= minimumAction && backTouch.height >= minimumAction)
        val originalScope = scope.getUnclippedBoundsInRoot()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()
        compose.onNodeWithTag("artifact_catalog").assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { Snapshot.withMutableSnapshot { selected = "replacement-artifact" } }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
            compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { recovering = true }
        compose.onNodeWithText("Retry workspace").assertIsDisplayed()
        compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()
        scope.assertTextEquals("Search results")
        assertEquals(originalScope, scope.getUnclippedBoundsInRoot())
        close.performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun restoredWideFileImageKeepsItsOpeningScopeInsetsAndBackFocus() =
        assertRestoredWideFilePreview(
            createFixture = { ArtifactApiFixture(it, includeGalleryImages = true) },
            ownerPrefix = "",
            openedTitle = { it.galleryImages.first().title },
            expandDescription = "Expand image viewer",
            skeletonTag = "artifact_image_loading_skeleton",
            skeletonHeight = 195.dp,
            awaitInitialOpen = { expand -> compose.waitUntilExactlyOneExists(expand, 10_000) },
            awaitScopedReady = {
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)
            },
        )

    @Test
    fun restoredImageKeepsBackFocusedDuringItsInitialRead() =
        assertRestoredMediaInitialRead(
            createFixture = { ArtifactApiFixture(it, imageDownloadAllowed = true) },
            artifactId = { it.image.id },
            openingMode = ArtifactPreviewMode.Image,
            skeletonTag = "artifact_image_loading_skeleton",
            skeletonHeight = 195.dp,
            installGate = { _, fixture, gate ->
                val respond = fixture.imageResponse
                fixture.imageResponse = {
                    check(gate.await(10, TimeUnit.SECONDS))
                    respond()
                }
            },
            awaitReady = {
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_transform"), 10_000)
            },
        )

    @Test
    @OptIn(ExperimentalTestApi::class)
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun restoredWideFileVideoKeepsItsOpeningScopeInsetsAndBackFocus() =
        assertRestoredWideFilePreview(
            createFixture = { ArtifactApiFixture(it, includeVideo = true) },
            ownerPrefix = "-video",
            openedTitle = { it.video.title },
            expandDescription = "Expand preview",
            skeletonTag = "artifact_video_loading_skeleton",
            skeletonHeight = 146.25.dp,
            awaitInitialOpen = { expand ->
                compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
                compose.onNode(expand).assertIsDisplayed()
            },
            awaitScopedReady = { awaitVideoPlayReady() },
        )

    @Test
    fun restoredVideoKeepsBackFocusedAndSkeletonBoundsDuringInitialRead() =
        assertRestoredMediaInitialRead(
            createFixture = { ArtifactApiFixture(it, includeVideo = true) },
            artifactId = { it.video.id },
            openingMode = ArtifactPreviewMode.Video,
            skeletonTag = "artifact_video_loading_skeleton",
            skeletonHeight = 146.25.dp,
            installGate = { api, fixture, gate ->
                val baseHandler = api.commandResponse
                api.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath ==
                            "/api/artifacts/catalog/${fixture.video.id}"
                    ) {
                        check(gate.await(10, TimeUnit.SECONDS))
                    }
                    baseHandler(request)
                }
            },
            awaitReady = { awaitVideoPlayReady() },
        )

    @Test
    fun restoredPresentationKeepsBackFocusAndLoadingThroughTheScopedRead() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val owner = artifactOwner(api)
            val grantResponse = CountDownLatch(1)
            fixture.beforeSitePreview = { check(grantResponse.await(10, TimeUnit.SECONDS)) }
            var model by mutableStateOf<ArtifactCatalogModel?>(null)
            withKeyboardMode(
                onFinally = {
                    grantResponse.countDown()
                    compose.mainClock.autoAdvance = true
                },
            ) {
                compose.setContent {
                    OkouTheme(false) {
                        SearchArtifactPreviewHost(
                            model = model,
                            searchArtifactId = fixture.slides.id,
                            openingMode = ArtifactPreviewMode.Presentation,
                        )
                    }
                }
                val loading = compose.onNodeWithTag("artifact_preview_loading")
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                loading.assertIsDisplayed()
                val back = compose.onNodeWithContentDescription("Close artifact preview")
                back.requestAndAssertFocus()

                compose.mainClock.autoAdvance = false
                compose.runOnIdle {
                    model = owner
                    Snapshot.sendApplyNotifications()
                }
                val mountedPreview = compose.onAllNodesWithTag("artifact_preview")
                // Mount the scoped body before a replacement loading deadline could elapse.
                compose.mainClock.advanceTimeUntil(128) {
                    shadowOf(Looper.getMainLooper()).idle()
                    mountedPreview.fetchSemanticsNodes().isNotEmpty()
                }
                loading.assertIsDisplayed()
                back.assertIsFocused()

                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    fixture.requestedSiteGrants.isNotEmpty()
                }
                grantResponse.countDown()
                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    owner.observePreview(fixture.slides.id).value?.content is
                        ArtifactContent.HostedPresentation
                }
                compose.mainClock.advanceTimeBy(32)
                loading.assertIsDisplayed()

                compose.runOnIdle {
                    val view =
                        compose.activity.window.decorView.allViews
                            .filterIsInstance<WebView>()
                            .single()
                    view.webViewClient.onPageCommitVisible(
                        view,
                        checkNotNull(shadowOf(view).lastLoadedUrl),
                    )
                }
                compose.mainClock.autoAdvance = true
                loading.assertDoesNotExist()
            }
        }
    }

    private fun assertRestoredWideFilePreview(
        createFixture: (ChatListApiFixture) -> ArtifactApiFixture,
        ownerPrefix: String,
        openedTitle: (ArtifactApiFixture) -> String,
        expandDescription: String,
        skeletonTag: String,
        skeletonHeight: Dp,
        awaitInitialOpen: (SemanticsMatcher) -> Unit,
        awaitScopedReady: () -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = createFixture(api).apply { install() }
            withKeyboardMode {
                val warm = artifactOwner(api, "warm$ownerPrefix")
                val scoped = artifactOwner(api, "scoped$ownerPrefix")
                var model by mutableStateOf<ArtifactCatalogModel?>(warm)
                val restoration = StateRestorationTester(compose)
                restoration.setContent {
                    // Restoring the Activity saves warm state before releasing the scoped owner.
                    DisposableEffect(Unit) { onDispose { model = null } }
                    OkouTheme(false) {
                        WorkspaceHubStandalone(
                            initialType = WorkspaceSearchType.Artifacts,
                            listWidth = 360,
                            artifacts = model,
                        )
                    }
                }
                compose.onNodeWithTag("artifact_type_filter").performClick()
                compose.onNodeWithText("Files").performClick()
                val title = openedTitle(fixture)
                compose.onNodeWithTag("chat_search_query").performTextReplacement(title)
                val artifact = hasTestTag("artifact_row") and hasText(title)
                compose.waitUntilExactlyOneExists(artifact, 10_000)
                compose.onNode(artifact).performClick()
                val expand = hasContentDescription(expandDescription)
                awaitInitialOpen(expand)
                val back = compose.onNodeWithContentDescription("Back to artifacts")
                back.assertIsDisplayed()
                val startingBack = back.getUnclippedBoundsInRoot()
                val scope = compose.onNodeWithTag("artifact_preview_scope_title")
                scope.assertTextEquals("Files")
                val startingScope = scope.getUnclippedBoundsInRoot()
                compose.onNodeWithTag("artifact_type_filter").performClick()
                compose.onNode(hasText("All") and hasAnyAncestor(isPopup())).performClick()
                compose.onNodeWithTag("chat_search_query").performTextReplacement("checklist")
                compose.waitUntilExactlyOneExists(
                    hasTestTag("artifact_row") and hasText(fixture.checklist.title),
                    10_000,
                )
                restoration.emulateSavedInstanceStateRestore()

                scope.assertTextEquals("Files")
                assertEquals(startingScope, scope.getUnclippedBoundsInRoot())
                assertEquals(startingBack, back.getUnclippedBoundsInRoot())
                compose.onNode(expand).assertDoesNotExist()
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                compose
                    .onNodeWithTag(skeletonTag)
                    .assertWidthIsEqualTo(260.dp)
                    .assertHeightIsEqualTo(skeletonHeight)
                compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()
                back.requestAndAssertFocus()
                compose.runOnIdle { model = scoped }
                awaitScopedReady()
                back.assertIsFocused()
                scope.assertTextEquals("Files")
                assertEquals(startingScope, scope.getUnclippedBoundsInRoot())
                assertEquals(startingBack, back.getUnclippedBoundsInRoot())
                compose.onNode(expand).assertIsDisplayed()

                restoration.emulateSavedInstanceStateRestore()
                back.performClick()
                compose
                    .onNodeWithTag("artifact_type_filter")
                    .assert(
                        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Files"),
                    )
                compose.onNodeWithTag("chat_search_query").assertTextEquals(title)
                compose.runOnIdle { model = scoped }
                compose.waitUntilExactlyOneExists(artifact, 10_000)
                compose.onNode(artifact).assertIsFocused()
            }
        }
    }

    private fun assertRestoredMediaInitialRead(
        createFixture: (ChatListApiFixture) -> ArtifactApiFixture,
        artifactId: (ArtifactApiFixture) -> String,
        openingMode: ArtifactPreviewMode,
        skeletonTag: String,
        skeletonHeight: Dp,
        installGate: (ChatListApiFixture, ArtifactApiFixture, CountDownLatch) -> Unit,
        awaitReady: () -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = createFixture(api).apply { install() }
            val gate = CountDownLatch(1)
            installGate(api, fixture, gate)
            withKeyboardMode(onFinally = { gate.countDown() }) {
                val owner = artifactOwner(api)
                var model by mutableStateOf<ArtifactCatalogModel?>(null)
                compose.setContent {
                    OkouTheme(false) {
                        SearchArtifactPreviewHost(
                            model = model,
                            searchArtifactId = artifactId(fixture),
                            openingMode = openingMode,
                        )
                    }
                }
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
                val loading = compose.onNodeWithTag(skeletonTag)
                loading.assertWidthIsEqualTo(260.dp).assertHeightIsEqualTo(skeletonHeight)
                val startupBounds = loading.getUnclippedBoundsInRoot()
                compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()
                compose.runOnIdle { model = owner }
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_preview"), 10_000)
                compose.waitUntilExactlyOneExists(hasTestTag(skeletonTag), 10_000)
                assertEquals(startupBounds, loading.getUnclippedBoundsInRoot())

                val back = compose.onNodeWithContentDescription("Close artifact preview")
                back.requestAndAssertFocus()
                gate.countDown()

                awaitReady()
                back.assertIsFocused()
            }
        }
    }

    private fun awaitVideoPlayReady() {
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        compose
            .onNodeWithTag("artifact_video_play_overlay", useUnmergedTree = true)
            .assertIsDisplayed()
    }

    private fun withKeyboardMode(onFinally: () -> Unit = {}, block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            block()
        } finally {
            onFinally()
            instrumentation.resetInTouchMode()
        }
    }

    private fun SemanticsNodeInteraction.requestAndAssertFocus() {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        assertIsFocused()
    }

    @Composable
    private fun SearchArtifactPreviewHost(
        model: ArtifactCatalogModel?,
        searchArtifactId: String,
        openingMode: ArtifactPreviewMode = ArtifactPreviewMode.Standard,
        onClose: () -> Unit = {},
        startupRecovery: (@Composable () -> Unit)? = null,
    ) {
        val page = rememberArtifactPageState()
        val saveLauncher = model?.let { rememberArtifactSaveLauncher(it, page) }
        LifecycleStartEffect(model, searchArtifactId) {
            model?.setActive(true, showCatalog = false)
            onStopOrDispose { model?.setActive(false) }
        }
        ArtifactDetailPane(
            model = model,
            page = page,
            selectedId = searchArtifactId,
            fromAllSearch = true,
            openingMode = openingMode,
            wide = false,
            saveLauncher = saveLauncher,
            threads = emptyList(),
            onBack = onClose,
            onSource = {},
            startupRecovery = startupRecovery,
        )
    }

    private fun artifactOwner(
        api: ChatListApiFixture,
        key: String = "scoped",
    ): ArtifactCatalogModel = compose.runOnUiThread {
        ViewModelProvider(
            compose.activity,
            viewModelFactory {
                initializer { ArtifactCatalogModel(api.service.artifacts) { throw it } }
            },
        )[key, ArtifactCatalogModel::class.java]
    }
}
