package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactDetailPane
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.rememberArtifactSaveLauncher
import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.HistoryCheckpoint
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.projectHistory
import ai.okou.android.connectors.DirectConnectorDetailScreen
import ai.okou.android.state.rememberArtifactPageState
import android.os.Looper
import android.text.format.DateFormat
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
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
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        val scope = compose.onNodeWithTag("artifact_preview_title")
        toolbar.assertHeightIsEqualTo(64.dp)
        scope.assertTextEquals("Search results")
        val backTouch = close.fetchSemanticsNode().touchBoundsInRoot
        val minimumAction = with(compose.density) { 48.dp.roundToPx() }
        assertTrue(backTouch.width >= minimumAction && backTouch.height >= minimumAction)
        val originalScope = scope.getUnclippedBoundsInRoot()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()
        compose.onNodeWithTag("artifact_catalog").assertDoesNotExist()
        compose.runWithManualClock {
            compose.runOnIdle { Snapshot.withMutableSnapshot { selected = "replacement-artifact" } }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
            compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()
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
            ownerSuffix = "",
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
            ownerSuffix = "-video",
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
            compose.withKeyboardInput {
                releaseLatches(grantResponse) {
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

                    compose.runWithManualClock {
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
                    }
                    loading.assertDoesNotExist()
                }
            }
        }
    }

    @Test
    fun restoredConnectorDetailShowsBackAndLoadingBeforeWorkspaceAccess() {
        var failed by mutableStateOf(false)
        var closed = false
        compose.setContent {
            OkouTheme(false) {
                DirectConnectorDetailScreen(
                    model = null,
                    slug = "github",
                    actionsEnabled = false,
                    startupRecovery = if (failed) ({ Text("Workspace recovery") }) else null,
                    close = { closed = true },
                )
            }
        }

        val back = compose.onNodeWithContentDescription("Back")
        back.assertIsDisplayed().assertIsEnabled()
        val loading = compose.onNodeWithContentDescription("Loading connectors…")
        loading.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        loading.assertIsDisplayed()

        compose.runOnIdle { failed = true }
        compose.onNodeWithText("Workspace recovery").assertIsDisplayed()
        loading.assertDoesNotExist()
        back.performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test
    fun restoredWorkflowDetailShowsLoadingAndWorkspaceRecovery() {
        var failed by mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.Workflows,
                    initialWorkflowId = "workflow",
                    actionsEnabled = false,
                    startupRecovery = if (failed) ({ Text("Workspace recovery") }) else null,
                )
            }
        }

        val back = compose.onNodeWithContentDescription("Back")
        back.assertIsDisplayed().assertIsEnabled()
        val use = compose.onNodeWithTag("workflow_use")
        use.assertIsDisplayed().assertIsNotEnabled()
        val loading = compose.onNodeWithTag("workflow_loading")
        loading.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        loading.assertIsDisplayed()

        compose.runOnIdle { failed = true }
        compose.onNodeWithText("Workspace recovery").assertIsDisplayed()
        loading.assertDoesNotExist()
        use.assertIsNotEnabled()
        back.performClick()
        compose.onNodeWithTag("workflow_directory").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideRestoredArtifactPreviewRendersSingleWorkspaceRecoveryAcrossHubTabs() {
        var failed by mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceHubStandalone(
                    initialType = WorkspaceSearchType.All,
                    listWidth = 360,
                    initialArtifactId = "restored-artifact",
                    actionsEnabled = false,
                    startupRecovery = if (failed) ({ Text("Workspace recovery") }) else null,
                )
            }
        }

        compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 48)
        compose.onNodeWithTag("artifact_preview_loading").assertIsDisplayed()

        compose.runOnIdle { failed = true }
        assertEquals(1, compose.onAllNodesWithText("Workspace recovery").fetchSemanticsNodes().size)
        compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()

        listOf(
                "search_type_Artifacts",
                "search_type_Workflows",
                "search_type_Connectors",
            )
            .forEach { tabTag ->
                compose.onNodeWithTag(tabTag).performScrollTo().performClick()
                assertEquals(
                    1,
                    compose.onAllNodesWithText("Workspace recovery").fetchSemanticsNodes().size,
                )
            }
    }

    @Test
    fun findBrowsesAttachmentOnlyTurnsAndOpensOneResultPerMatchingMessage() {
        val first = "77777777-7777-4777-8777-777777777771"
        val second = "77777777-7777-4777-8777-777777777772"
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val older = today.minusDays(4)
        val previousYear = today.minusYears(1).withDayOfYear(180)
        fun heading(day: LocalDate): String {
            val skeleton = if (day.year == today.year) "MMMd" else "yMMMd"
            val pattern = DateFormat.getBestDateTimePattern(Locale.US, skeleton)
            return day.format(DateTimeFormatter.ofPattern(pattern, Locale.US))
        }
        fun assertOlderRows() {
            val clock =
                DateFormat.getTimeFormat(compose.activity)
                    .format(Date.from(older.atTime(12, 0).atZone(zone).toInstant()))
            compose.onNodeWithText(heading(older)).assertIsDisplayed()
            compose.onNodeWithText(heading(previousYear)).assertIsDisplayed()
            compose
                .onNode(hasText("Launch planning") and hasClickAction())
                .assertIsDisplayed()
                .assertTextContains(clock)
        }
        fun prompt(id: String, sequence: Long, parts: String, day: LocalDate) =
            HistoryEvent.decode(
                historyEventWire(
                    id = id,
                    seq = sequence,
                    type = "input.prompt",
                    payload = """{"userMessage":{"version":1,"parts":[$parts]}}""",
                    createdAt = day.atTime(12, 0).atZone(zone).toInstant().toString(),
                ),
            )
        val file =
            """{"type":"file","fileId":"42","filenameSnapshot":"Launch Checklist.txt","contentType":"text/plain"}"""
        val otherFile =
            """{"type":"file","fileId":"43","filenameSnapshot":"Launch Review.txt","contentType":"text/plain"}"""
        val rows =
            listOf(
                prompt(
                    "77777777-7777-4777-8777-777777777773",
                    34,
                    """{"type":"text","text":"Launch kickoff"}""",
                    previousYear,
                ),
                prompt(
                    "77777777-7777-4777-8777-777777777774",
                    35,
                    """{"type":"text","text":"Launch planning"}""",
                    older,
                ),
                prompt(first, 36, "$file,$otherFile", today.minusDays(1)),
                prompt(second, 37, """{"type":"text","text":"Review the draft"},$file""", today),
            )
        val visit = findVisit(rows)
        var closed = false
        setSearchContent { ConversationFind(visit) { closed = true } }
        waitSearchText("Today")
        compose.onNodeWithText("Only searches loaded messages").assertDoesNotExist()
        compose.onNodeWithText("Attachment").assertIsDisplayed()
        val barBounds = compose.onNodeWithTag("conversation_find_bar").getUnclippedBoundsInRoot()
        assertEquals(16.dp, barBounds.left)
        assertEquals(400.dp - 16.dp, barBounds.right)
        assertEquals(56.dp, barBounds.bottom - barBounds.top)
        val query = compose.onNodeWithTag("conversation_find_query")
        val queryBounds = query.getUnclippedBoundsInRoot()
        assertEquals(56.dp, queryBounds.bottom - queryBounds.top)
        val backBounds = compose.onNodeWithContentDescription("Back").getUnclippedBoundsInRoot()
        assertTrue(backBounds.left >= barBounds.left && backBounds.right <= queryBounds.left)
        val turnRow =
            compose.onNode(hasText("Review the draft") and hasClickAction()).assertIsDisplayed()
        val turn =
            compose.onNodeWithText("Review the draft", useUnmergedTree = true).assertIsDisplayed()
        val heading = compose.onNodeWithText("Today").getUnclippedBoundsInRoot()
        assertEquals(16.dp, heading.left)
        assertEquals(heading.left, turnRow.getUnclippedBoundsInRoot().left)
        assertEquals(heading.left + 16.dp, turn.getUnclippedBoundsInRoot().left)
        assertOlderRows()

        query.performTextReplacement("draft Launch")
        waitSearchText("No matching messages")
        compose.onNodeWithText("Only searches loaded messages").assertDoesNotExist()
        compose.runOnIdle { assertFalse(visit.position.canScrollForward) }
        query.performTextReplacement("  LAUNCH  ")
        waitSearchNode(hasFindMatchCount(4))
        compose.onNodeWithText("Today").assertIsDisplayed()
        compose.onNodeWithText("Yesterday").assertIsDisplayed()
        assertOlderRows()
        compose.onAllNodes(hasText("Launch Checklist.txt"))[1].performClick()
        compose.runOnIdle { assertEquals(first, visit.target?.id) }
        compose.onNodeWithContentDescription("Back").performClick()
        assertTrue(closed)
    }

    @Test
    fun findKeepsTheTurnListUntilImeCommitAndRestoresFocusOnClear() {
        val prompt =
            HistoryEvent.decode(
                historyEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 36,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello"}]}}""",
                ),
            )
        val visit = findVisit(listOf(prompt, HistoryEvent.decode(historyEventWire())))
        val ime = SearchTestIme()
        setSearchContent(ime) { ConversationFind(visit) {} }
        val query = compose.onNodeWithTag("conversation_find_query").assertIsFocused()
        waitSearchText("Hello")
        compose.waitUntil(5_000) { ime.connection != null }
        ime.runConnection { setComposingText("Native", 1) }
        query.assertTextContains("Native").assertIsFocused()
        compose.onNodeWithText("Hello").assertIsDisplayed()

        ime.runConnection { commitText("Native history", 1) }
        waitSearchNode(hasFindMatchCount(1))
        compose.onNodeWithText("Native history reply").assertIsDisplayed()
        compose
            .onNodeWithContentDescription("Clear search")
            .assertWidthIsEqualTo(40.dp)
            .assertHeightIsEqualTo(40.dp)
            .assertTouchWidthIsEqualTo(48.dp)
            .assertTouchHeightIsEqualTo(48.dp)
            .performClick()
        query.assertIsFocused()
        waitSearchText("Hello")
    }

    @Test
    fun artifactsShowCommittedResultsWhileTheImeOffersSuggestionsForTheSameText() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api)
            val committed = "Product launch"
            val searchStarted = CountDownLatch(1)
            val finishSearch = CountDownLatch(1)
            fixture.beforeCatalog = { request ->
                if (request.requestUrl?.queryParameter("keyword") == committed) {
                    searchStarted.countDown()
                    finishSearch.await()
                }
            }
            fixture.install()
            compose.withViewModelStore { store ->
                releaseLatches(finishSearch) {
                    val model = compose.runOnUiThread {
                        store.own(
                            "artifacts",
                            ArtifactCatalogModel(api.service.artifacts) {
                                throw AssertionError(it)
                            },
                        )
                    }
                    val ime = SearchTestIme()
                    setSearchContent(ime) {
                        WorkspaceHubStandalone(
                            initialType = WorkspaceSearchType.Artifacts,
                            artifacts = model,
                            listWidth = null,
                            onClose = {},
                        )
                    }

                    compose.onNodeWithTag("artifact_type_filter").performClick()
                    compose.onNodeWithText("Files").performClick()
                    waitSearchText(fixture.checklist.title)
                    val query = compose.onNodeWithTag("chat_search_query")
                    query.performTouchInput { click() }.assertIsFocused()
                    compose.waitUntil(5_000) { ime.connection != null }
                    ime.runConnection { setComposingText("Product", 1) }
                    query.assertTextContains("Product").assertIsFocused()
                    compose.onNodeWithText(fixture.checklist.title).assertIsDisplayed()
                    assertNull(
                        model
                            .observeCatalog(ArtifactQuery(ArtifactFilter.Files, "Product"))
                            .value
                            .reading,
                    )

                    ime.runConnection { setComposingText(committed, 1) }
                    query.assertTextContains(committed).assertIsFocused()
                    ime.runConnection { finishComposingText() }
                    val search =
                        model.observeCatalog(ArtifactQuery(ArtifactFilter.Files, committed))
                    compose.waitUntil(5_000) { search.value.reading != null }
                    compose.waitForIdle()
                    shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
                    compose.waitUntil(5_000) { searchStarted.count == 0L }
                    ime.runConnection { setComposingRegion(0, committed.length) }
                    finishSearch.countDown()
                    waitSearchText(fixture.summary.title)
                    compose.onNodeWithText(fixture.checklist.title).assertDoesNotExist()
                    assertTrue(fixture.catalogQueries.contains("file" to committed))
                    assertTrue(fixture.catalogQueries.none { it.second == "Product" })

                    compose.onNodeWithContentDescription("Clear search").performClick()
                    waitSearchText(fixture.checklist.title)
                    query.assertIsFocused()
                    compose.onNodeWithTag("artifact_type_filter").performClick()
                    compose.onNodeWithText("Files").assertIsSelected()
                }
            }
        }
    }

    private fun assertRestoredWideFilePreview(
        createFixture: (ChatListApiFixture) -> ArtifactApiFixture,
        ownerSuffix: String,
        openedTitle: (ArtifactApiFixture) -> String,
        expandDescription: String,
        skeletonTag: String,
        skeletonHeight: Dp,
        awaitInitialOpen: (SemanticsMatcher) -> Unit,
        awaitScopedReady: () -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = createFixture(api).apply { install() }
            compose.withKeyboardInput {
                val warm = artifactOwner(api, "warm$ownerSuffix")
                val scoped = artifactOwner(api, "scoped$ownerSuffix")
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
                val scope = compose.onNodeWithTag("artifact_preview_title")
                scope.assertTextEquals(title)
                val startingScope = scope.getUnclippedBoundsInRoot()
                compose.onNodeWithTag("artifact_type_filter").performClick()
                compose.onNode(hasText("All") and hasAnyAncestor(isPopup())).performClick()
                compose.onNodeWithTag("chat_search_query").performTextReplacement("checklist")
                compose.waitUntilExactlyOneExists(
                    hasTestTag("artifact_row") and hasText(fixture.checklist.title),
                    10_000,
                )
                restoration.emulateSavedInstanceStateRestore()

                // Until the file is read again, the bar names the list it was opened from.
                scope.assertTextEquals("Files")
                val restoredScope = scope.getUnclippedBoundsInRoot()
                assertEquals(startingScope.left, restoredScope.left)
                assertEquals(startingScope.top, restoredScope.top)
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
                scope.assertTextEquals(title)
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
            compose.withKeyboardInput {
                releaseLatches(gate) {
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
    }

    private fun awaitVideoPlayReady() {
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        compose
            .onNodeWithTag("artifact_video_play_overlay", useUnmergedTree = true)
            .assertIsDisplayed()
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

    private fun waitSearchNode(matcher: SemanticsMatcher) =
        compose.waitUntilExactlyOneExists(matcher, 5_000)

    private fun waitSearchText(value: String) = waitSearchNode(hasText(value))

    private fun setSearchContent(ime: SearchTestIme? = null, content: @Composable () -> Unit) =
        compose.setContent {
            OkouTheme(false) {
                if (ime != null) InterceptPlatformTextInput(ime.interceptor, content) else content()
            }
        }

    private fun findVisit(rows: List<HistoryEvent>): ConversationFindVisit {
        val latest = rows.last()
        return ConversationFindVisit(
            projectHistory(
                HistoryCheckpoint(latest.threadId, rows, HistoryCursor(latest.id, latest.seqId)),
            ),
            rows,
            artifactCards = false,
            restoreActionsFocus = false,
        )
    }

    private fun SearchTestIme.runConnection(action: InputConnection.() -> Boolean) =
        compose.runOnIdle {
            assertTrue(checkNotNull(connection).action())
        }
}

private class SearchTestIme {
    @Volatile
    var connection: InputConnection? = null
        private set

    val interceptor = PlatformTextInputInterceptor { request, _ ->
        connection = request.createInputConnection(EditorInfo())
        try {
            awaitCancellation()
        } finally {
            connection = null
        }
    }
}
