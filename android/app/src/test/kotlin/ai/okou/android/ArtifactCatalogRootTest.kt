package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.artifacts.ArtifactCatalogFailure
import ai.okou.android.artifacts.ArtifactCatalogSearchDebounceMillis
import ai.okou.android.artifacts.ArtifactCatalogState
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactSaveResult
import ai.okou.android.artifacts.ConfirmedArtifactCatalog
import ai.okou.android.artifacts.ConfirmedWorkflowResources
import ai.okou.android.artifacts.WorkflowResource
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.SessionStage
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ConversationHistorySync
import ai.okou.android.chat.SearchRead
import ai.okou.android.state.SavedStatePolicy
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.security.Security
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.TrustManagerFactory
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal abstract class ArtifactCatalogRootTestFixture {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    protected val app
        get() = compose.activity.application as ChatListApplication

    protected val ready
        get() =
            checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )

    protected val artifactModel
        get() = ready.artifacts

    protected val chatCatalog
        get() = ready.chatArtifacts.observeCatalog(ArtifactQuery(chatThreadId = CHAT_PERSONAL))

    @After
    fun close() {
        val application = RuntimeEnvironment.getApplication() as ChatListApplication
        application.closeArtifactCatalogFixture { compose.activityRule.scenario.close() }
    }

    protected fun resumeArtifactRoute() {
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
    }

    // Compose UI Test v2 waitUntil advances only its TestCoroutineScheduler; under Robolectric's
    // paused main looper, drain Android's main looper so viewModelScope continuations progress.
    protected fun waitUntilMainIdle(timeoutMillis: Long, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    protected fun waitUntilMainIdle(
        conditionDescription: String,
        timeoutMillis: Long,
        condition: () -> Boolean,
    ) {
        compose.waitUntil(conditionDescription, timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    protected fun awaitPreviewRefreshFailure(id: String) {
        val preview = artifactModel.observePreview(id)
        waitUntilMainIdle(10_000) {
            preview.value?.problem == ArtifactProblem.Temporary
        }
    }

    protected fun assertToolbarButtonSize(label: String) {
        val control = compose.onNodeWithContentDescription(label)
        val visibleBounds = control.getUnclippedBoundsInRoot()
        val touchBounds = control.fetchSemanticsNode().touchBoundsInRoot
        val minimum = with(compose.density) { 48.dp.roundToPx() }
        assertEquals("Visual width for $label", 40.dp, visibleBounds.width)
        assertEquals("Visual height for $label", 40.dp, visibleBounds.height)
        assertTrue(
            "Touch bounds for $label: $touchBounds",
            touchBounds.width >= minimum && touchBounds.height >= minimum,
        )
    }

    protected fun loadedWebsiteUrl(): String? = websiteView()?.let { shadowOf(it).lastLoadedUrl }

    protected fun websiteView(): WebView? = compose.runOnIdle {
        compose.activity.window.decorView.website()
    }

    protected fun openArtifactsHub() {
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("search_type_Artifacts").performScrollTo().performClick()
    }

    protected fun selectArtifactFilter(label: String) {
        compose.onNodeWithTag("artifact_type_filter").performClick()
        compose.onNode(hasText(label) and hasAnyAncestor(isPopup())).performClick()
    }

    protected fun assertArtifactFilterSelected(label: String) {
        compose
            .onNodeWithTag("artifact_type_filter")
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label),
            )
    }

    protected fun openWebsite(fixture: ArtifactApiFixture) {
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Websites")
        awaitText(fixture.site.title)
        compose.onNodeWithText(fixture.site.title).performClick()
        awaitText("Open in browser")
    }

    protected fun openPresentation(fixture: ArtifactApiFixture) {
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Presentations")
        awaitText(fixture.slides.title)
        compose.onNodeWithText(fixture.slides.title).performClick()
        compose.waitUntil(10_000) { loadedWebsiteUrl() != null }
    }

    protected fun awaitFileAction(label: String) {
        if (compose.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty()) openArtifactActions()
        awaitText(label)
    }

    protected fun openArtifactActions() {
        val control =
            hasContentDescription("More actions") and
                hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
        compose.waitUntilExactlyOneExists(control, 10_000)
        compose.onNode(control).performClick()
    }

    protected fun closeArtifactActions() {
        compose.onNodeWithTag("workspace_popup").performKeyInput { pressKey(Key.Escape) }
    }

    protected fun awaitSource() {
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_source_conversation"), 10_000)
    }

    protected fun failWebsiteDocument(
        view: WebView,
        status: Int = 503,
        retryAfter: String? = null,
    ) {
        compose.runOnIdle {
            val address = Uri.parse(checkNotNull(shadowOf(view).lastLoadedUrl))
            val request =
                object : WebResourceRequest {
                    override fun getUrl() = address

                    override fun isForMainFrame() = true

                    override fun isRedirect() = false

                    override fun hasGesture() = false

                    override fun getMethod() = "GET"

                    override fun getRequestHeaders() = emptyMap<String, String>()
                }
            val response =
                WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    status,
                    "Unavailable",
                    retryAfter?.let { mapOf("retry-after" to it) }.orEmpty(),
                    null,
                )
            view.webViewClient.onReceivedHttpError(view, request, response)
        }
    }

    private fun View.website(): WebView? =
        when (this) {
            is WebView -> this
            is ViewGroup -> children.firstNotNullOfOrNull { it.website() }
            else -> null
        }

    protected fun awaitText(value: String, partial: Boolean = false) {
        compose.waitUntil(10_000) {
            compose
                .onAllNodesWithText(value, substring = partial)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    protected fun openChatResources(chat: String) {
        awaitText(chat)
        compose.onNodeWithText(chat).performClick()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Chat resources").performClick()
    }

    protected fun cancelSaveAfterLeavingPreview(title: String, backDescription: String) {
        awaitText(title)
        compose.onNodeWithText(title).performClick()
        awaitFileAction("Save file")
        compose.onNodeWithText("Save file").performClick()
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        awaitFileAction("Save file")
        compose.onNodeWithText("Save file").assertIsNotEnabled()
        closeArtifactActions()

        compose.onNodeWithContentDescription(backDescription).performClick()
        compose.onNodeWithTag("artifact_preview").assertDoesNotExist()
        compose.activityRule.scenario.onActivity {
            assertTrue(
                it.activityResultRegistry.dispatchResult(
                    launch.requestCode,
                    Activity.RESULT_CANCELED,
                    null,
                ),
            )
        }
        compose.onNodeWithText(title).performClick()
        awaitFileAction("Save file")
        compose.onNodeWithText("Save file").assertIsEnabled()
    }
}

private fun ChatListApplication.closeArtifactCatalogFixture(closeActivity: () -> Unit) {
    responseGate.countDown()
    Closeable { cacheSnapshot.restore() }.use { fixture.use { closeActivity() } }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ChatListApplication::class)
internal class ArtifactCatalogFixtureCleanupTest {
    @Test
    fun failedActivityCleanupRestoresCacheAndReleasesHttpsTrust() {
        val app = RuntimeEnvironment.getApplication() as ChatListApplication
        val cacheFile = app.noBackupFilesDir.resolve("chat-list/fixture-only")
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        val failure = IllegalStateException("Activity cleanup failed")

        val thrown =
            assertThrows(IllegalStateException::class.java) {
                app.closeArtifactCatalogFixture {
                    cacheFile.parentFile?.mkdirs()
                    cacheFile.writeText("test cache")
                    throw failure
                }
            }
        assertSame(failure, thrown)
        assertFalse(cacheFile.exists())
        assertNull(Security.getProvider(trust.provider.name))

        ChatListApiFixture().use { fresh ->
            assertTrue(
                runBlocking { fresh.service.artifacts.page(ArtifactQuery(), null) }.items.isEmpty(),
            )
        }
    }
}

class ArtifactWorkflowResourcesApplication : ChatListApplication() {
    override fun onCreate() {
        super.onCreate()
        workflows = fixture.service
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h820dp", application = ChatListApplication::class)
internal class ArtifactSearchCatalogRootTest : ArtifactCatalogRootTestFixture() {
    private val artifactsTab
        get() = compose.onNodeWithTag("search_type_Artifacts")

    private fun findSummary(): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithTag("workspace_search_entry").performClick()
        compose.onNodeWithTag("chat_search_query").performTextReplacement("summary")
        awaitText(fixture.summary.title)
        artifactsTab.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Results: 1"),
        )
        return fixture
    }

    private fun denyCatalog() {
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog")
                MockResponse().setResponseCode(403)
            else respond(request)
        }
    }

    private fun assertNoArtifactCount() {
        assertNull(
            artifactsTab
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.StateDescription),
        )
    }

    @Test
    fun returningToAllAfterDirectoryRemovalRechecksTheSameKeyword() {
        val fixture = findSummary()
        fixture.removedCatalogIds = setOf(fixture.summary.id)
        artifactsTab.performScrollTo().performClick()
        awaitText("No matching artifacts")
        assertNoArtifactCount()

        compose.onNodeWithTag("search_type_All").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(
            hasTestTag("search_type_Artifacts") and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Results: 0"),
            10_000,
        )
        compose.onNodeWithText(fixture.summary.title).assertDoesNotExist()
    }

    @Test
    fun directoryDenialWithdrawsTheAllCountBeforeReturningAndAllowsRecovery() {
        val fixture = findSummary()
        val respond = app.fixture.commandResponse
        denyCatalog()
        artifactsTab.performScrollTo().performClick()
        awaitText("You don’t have access to this artifact catalog")
        assertNoArtifactCount()
        assertEquals(SearchRead.AccessLost, ready.search.results.value.artifacts)
        assertEquals(ArtifactCatalogFailure.Denied, chatCatalog.value.failedRead)

        app.fixture.commandResponse = respond
        compose.onNodeWithTag("search_type_All").performScrollTo().performClick()
        awaitText(fixture.summary.title)
    }

    @Test
    fun allDenialWithdrawsTheRetainedDirectoryAndChatCatalogs() {
        val fixture = findSummary()
        artifactsTab.performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(
            hasText(fixture.summary.title) and hasTestTag("artifact_row"),
            10_000,
        )
        denyCatalog()
        compose.onNodeWithTag("search_type_All").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(
            hasText(app.getString(R.string.chat_list_first_load_failed)) and
                hasAnyAncestor(hasTestTag("chat_search_results")),
            10_000,
        )
        assertEquals(SearchRead.AccessLost, ready.search.results.value.artifacts)
        assertNoArtifactCount()
        assertNull(artifactModel.observeCatalog(ArtifactQuery(keyword = "summary")).value.page)
        assertEquals(
            ArtifactCatalogFailure.Denied,
            artifactModel.observeCatalog(ArtifactQuery(keyword = "summary")).value.failedRead,
        )
        assertEquals(ArtifactCatalogFailure.Denied, chatCatalog.value.failedRead)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h820dp", application = ChatListApplication::class)
internal class ArtifactCatalogReturnRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun recreatedArtifactHubReturnsKeyboardFocusToWorkspaceSearch() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            val entry = compose.onNodeWithTag("workspace_search_entry")
            entry.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            entry.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            val category = compose.onNodeWithTag("search_type_Artifacts")
            category.performScrollTo().performClick().assertIsSelected()

            compose.activityRule.scenario.recreate()
            category.assertIsDisplayed().assertIsSelected()
            compose
                .onNode(
                    hasContentDescription("Back") and hasAnyAncestor(hasTestTag("chat_search")),
                )
                .performClick()
            entry.assertIsDisplayed().assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun closingFromAnotherSearchRevealsTheNeighborOfARemovedOpeningRow() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val releaseRefresh = CountDownLatch(1)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture, extraFiles = 20)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            val query = compose.onNodeWithTag("chat_search_query")
            query.performTextReplacement("launch")
            compose.waitUntilDoesNotExist(hasText(fixture.checklist.title), 10_000)
            awaitText(fixture.summary.title)

            val openingItem = fixture.allItems.first { it.title == "Launch reference 12" }
            val openingRow = hasText(openingItem.title) and hasTestTag("artifact_row")
            compose.onNodeWithTag("artifact_list").performScrollToNode(openingRow)
            val opened = compose.onNode(openingRow)
            opened.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            opened.performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithTag("artifact_preview_title").assertTextContains(openingItem.title)

            fixture.removedCatalogIds = setOf(openingItem.id)
            resumeArtifactRoute()
            compose.waitUntilDoesNotExist(openingRow, 10_000)
            query.performTextReplacement("checklist")
            awaitText(fixture.checklist.title)

            val cachedNeighbor = fixture.allItems.single { it.title == "Launch reference 13" }
            fixture.removedCatalogIds = setOf(openingItem.id, cachedNeighbor.id)
            fixture.beforeCatalog = { request ->
                if (request.requestUrl?.queryParameter("keyword") == "launch") {
                    check(releaseRefresh.await(10, TimeUnit.SECONDS))
                }
            }
            compose.onNodeWithContentDescription("Back to artifacts").performClick()

            query.assertTextContains("launch")
            compose.onNodeWithText(cachedNeighbor.title).assertIsDisplayed().assertIsFocused()
            releaseRefresh.countDown()
            compose.waitUntilDoesNotExist(hasText(cachedNeighbor.title), 10_000)
            compose.onNodeWithText("Launch reference 14").assertIsDisplayed().assertIsFocused()
        } finally {
            releaseRefresh.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun returningToTheOpeningSearchRefocusesWhenRefreshRemovesTheCachedRow() =
        verifyFocusAfterOpeningSearchRefresh(moveFocusToSearch = false)

    @Test
    fun returningToTheOpeningSearchKeepsManualFocusWhenRefreshRemovesTheCachedRow() =
        verifyFocusAfterOpeningSearchRefresh(moveFocusToSearch = true)

    @Test
    fun catalogDenialClosesThePreviewWithoutRereadingItsOpeningSearch() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openImageFromLaunchSearch()
            val query = compose.onNodeWithTag("chat_search_query")
            val openingReads = AtomicInteger()
            val respond = app.fixture.commandResponse
            app.fixture.commandResponse = { request ->
                val url = request.requestUrl
                if (url?.encodedPath == "/api/artifacts/catalog") {
                    if (url.queryParameter("keyword") == "launch") openingReads.incrementAndGet()
                    MockResponse().setResponseCode(403)
                } else respond(request)
            }

            resumeArtifactRoute()

            compose.waitUntilDoesNotExist(hasTestTag("artifact_image_toolbar"), 10_000)
            query.assertTextContains("checklist")
            assertEquals(
                ArtifactCatalogFailure.Denied,
                artifactModel.observeCatalog(ArtifactQuery(keyword = "checklist")).value.failedRead,
            )
            assertEquals(0, openingReads.get())
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun wideAllSearchArtifactPreviewLoadsCatalogWhenSwitchingToArtifactsTab() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val previewPath = "/api/artifacts/catalog/${fixture.summary.id}"
        val previewReads = AtomicInteger()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == previewPath) previewReads.incrementAndGet()
            respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)

        compose.onNodeWithTag("workspace_search_entry").performClick()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextReplacement("launch")
        awaitText(fixture.summary.title)

        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()
        compose.onNodeWithTag("artifact_preview_title").assertTextContains(fixture.summary.title)
        val readsBeforeSwitching = previewReads.get()
        assertTrue(readsBeforeSwitching > 0)

        compose.onNodeWithTag("search_type_All").performClick()
        compose.onNodeWithTag("artifact_preview_title").assertTextContains(fixture.summary.title)

        compose.onNodeWithTag("search_type_Artifacts").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("artifact_row")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("artifact_preview_title").assertTextContains(fixture.summary.title)
        assertEquals(readsBeforeSwitching, previewReads.get())
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        compose.onNodeWithTag("artifact_preview").assertDoesNotExist()
        compose
            .onNode(hasText(fixture.summary.title) and hasTestTag("artifact_row"))
            .assertIsDisplayed()
    }

    @Test
    fun oversizedSearchQueryKeepsSavedInstanceStateWithinBudgetAndPreservesTab() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)

        compose.onNodeWithTag("workspace_search_entry").performClick()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextReplacement("launch")
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        compose.onNodeWithTag("artifact_preview_title").assertTextContains(fixture.summary.title)

        query.performTextReplacement("launch " + "x".repeat(5_000))
        compose.onNodeWithTag("search_type_Artifacts").performScrollTo().performClick()
        compose.onNodeWithTag("search_type_Artifacts").assertIsSelected()

        compose.runOnIdle {
            val saved = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, saved)
            SavedStatePolicy.verify(saved)
        }

        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("search_type_Artifacts").assertIsSelected()
        compose.waitUntilExactlyOneExists(
            hasTestTag("artifact_preview_title") and hasText(fixture.summary.title),
            10_000,
        )
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("artifact_preview_title").assertDoesNotExist()
        compose.onNodeWithTag("search_type_Artifacts").assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun reopeningHubAndChangingSearchKeywordResetDirectoryScrollPosition() {
        compose.activityRule.scenario.recreate()
        val fixture = ArtifactApiFixture(app.fixture, extraFiles = 20)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)

        openArtifactsHub()
        awaitText(fixture.checklist.title)
        val deepRow = hasText("Launch reference 18") and hasTestTag("artifact_row")
        compose.onNodeWithTag("artifact_list").performScrollToNode(deepRow)
        compose.onNode(deepRow).assertIsDisplayed()
        compose.onNodeWithText(fixture.checklist.title).assertDoesNotExist()

        compose.onNodeWithTag("search_type_All").performScrollTo().performClick()
        compose.onNodeWithTag("chat_search_query").performTextReplacement("launch")
        compose.onNodeWithTag("search_type_Artifacts").performScrollTo().performClick()
        awaitText(fixture.summary.title)
        compose
            .onNode(hasText(fixture.summary.title) and hasTestTag("artifact_row"))
            .assertIsDisplayed()

        compose.onNodeWithTag("artifact_list").performScrollToNode(deepRow)
        compose.onNode(deepRow).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("chat_search").assertDoesNotExist()

        openArtifactsHub()
        awaitText(fixture.checklist.title)
        compose
            .onNode(hasText(fixture.checklist.title) and hasTestTag("artifact_row"))
            .assertIsDisplayed()
    }

    private fun verifyFocusAfterOpeningSearchRefresh(moveFocusToSearch: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val releaseRefresh = CountDownLatch(1)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = openImageFromLaunchSearch()
            val query = compose.onNodeWithTag("chat_search_query")
            val opened = compose.onNode(hasText(fixture.image.title) and hasTestTag("artifact_row"))
            fixture.removedCatalogIds = setOf(fixture.image.id)
            fixture.beforeCatalog = { request ->
                if (request.requestUrl?.queryParameter("keyword") == "launch") {
                    check(releaseRefresh.await(10, TimeUnit.SECONDS))
                }
            }
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
            query.assertTextContains("launch")
            opened.assertIsFocused()
            val expected =
                if (moveFocusToSearch) {
                    query.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                    query.assertIsFocused()
                } else compose.onNodeWithText(fixture.slides.title)

            releaseRefresh.countDown()
            waitUntilMainIdle("refreshed catalog omits the opening row", 10_000) {
                artifactModel
                    .observeCatalog(ArtifactQuery(keyword = "launch"))
                    .value
                    .page
                    ?.items
                    ?.none { it.id == fixture.image.id } == true
            }
            opened.assertDoesNotExist()
            expected.assertIsFocused()
        } finally {
            releaseRefresh.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    private fun openImageFromLaunchSearch(): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextReplacement("launch")
        awaitText(fixture.image.title)
        val opened = compose.onNodeWithText(fixture.image.title)
        opened.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        opened.performKeyInput { pressKey(Key.Enter) }
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 10_000)
        query.performTextReplacement("checklist")
        awaitText(fixture.checklist.title)
        return fixture
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactCatalogPreviewReturnRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun catalogReturnsFocusToTheNearestVisibleResultWhenTheOpenedImageIsRemoved() =
        verifyReturnAfterImageRemoval()

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCatalogRestoresFocusWithoutReplacingTheVisibleList() = verifyReturnAfterImageRemoval()

    @Test
    fun artifactsCategoryReceivesFocusWhenThePreviewWasTheLastResult() =
        verifyReturnAfterImageRemoval(removeAll = true)

    @Test
    fun recreatedCatalogReturnsToTheNearestResultWhenTheOpenedImageIsRemoved() =
        verifyReturnAfterImageRemoval(recreateActivity = true)

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun closingAWidePreviewRestoresTheOpeningRowAndViewport() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture, extraFiles = 12)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.checklist.title)

            val list = compose.onNodeWithTag("artifact_list")
            val openingItem = fixture.allItems.first { it.title == "Launch reference 6" }
            val openingRow = hasText(openingItem.title) and hasTestTag("artifact_row")
            list.performScrollToNode(openingRow)
            val opened = compose.onNode(openingRow)
            opened.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            val openingBounds = opened.getUnclippedBoundsInRoot()
            opened.performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithTag("artifact_preview_title").assertTextContains(openingItem.title)

            list.performScrollToNode(hasText(fixture.checklist.title))
            opened.assertDoesNotExist()
            compose.onNodeWithContentDescription("Back to artifacts").performClick()

            opened.assertIsDisplayed().assertIsFocused()
            assertEquals(openingBounds, opened.getUnclippedBoundsInRoot())

            opened.performKeyInput { pressKey(Key.Enter) }
            fixture.removedCatalogIds =
                fixture.allItems.drop(1).takeWhile { it != openingItem }.map { it.id }.toSet()
            resumeArtifactRoute()
            waitUntilMainIdle("catalog refreshed without the removed rows", 10_000) {
                artifactModel.observeCatalog(ArtifactQuery()).value.page?.items.orEmpty().let {
                    items ->
                    items.any { it.id == openingItem.id } &&
                        items.none { it.id in fixture.removedCatalogIds }
                }
            }
            list.performScrollToNode(hasText("Launch reference 12"))
            opened.assertDoesNotExist()
            RuntimeEnvironment.setQualifiers("en-rUS-w1180dp-h300dp")
            compose.activityRule.scenario.recreate()
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
            opened.assertIsDisplayed().assertIsFocused()
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun returningToAPartlyVisibleNeighborKeepsTheCatalogPosition() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture, includeVideo = true)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.checklist.title)

            val list = compose.onNodeWithTag("artifact_list")
            val opened = compose.onNodeWithText(fixture.image.title)
            list.performScrollToNode(hasText(fixture.image.title))
            opened.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            opened.performKeyInput { pressKey(Key.Enter) }
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 10_000)

            fixture.removedCatalogIds = setOf(fixture.image.id)
            resumeArtifactRoute()
            waitUntilMainIdle("refreshed catalog omits the original row", 10_000) {
                artifactModel.observeCatalog(ArtifactQuery()).value.page?.items?.none {
                    it.id == fixture.image.id
                } == true
            }
            val neighbor = compose.onNodeWithText(fixture.video.title)
            list.performScrollToNode(hasText(fixture.video.title))
            val viewportBottom = list.getUnclippedBoundsInRoot().bottom
            val neighborBounds = neighbor.getUnclippedBoundsInRoot()
            val visibleHeight = viewportBottom - neighborBounds.top
            list.performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(
                    it(
                        0f,
                        with(compose.density) {
                            (neighborBounds.height / 2 - visibleHeight).toPx()
                        },
                    ),
                )
            }
            val before = neighbor.assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(before.top < viewportBottom && before.bottom > viewportBottom)

            compose.onNodeWithContentDescription("Back to artifacts").performClick()

            neighbor.assertIsFocused()
            assertEquals(before, neighbor.getUnclippedBoundsInRoot())
            opened.assertDoesNotExist()

            neighbor.performKeyInput { pressKey(Key.DirectionUp) }
            compose.onNodeWithText(fixture.slides.title).assertIsFocused().performKeyInput {
                pressKey(Key.DirectionDown)
            }
            assertTrue(
                neighbor.assertIsFocused().getUnclippedBoundsInRoot().bottom <= viewportBottom,
            )
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun verifyReturnAfterImageRemoval(
        recreateActivity: Boolean = false,
        removeAll: Boolean = false,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            val query = compose.onNodeWithTag("chat_search_query")
            query.performTextReplacement("launch")
            awaitText(fixture.image.title)
            val opened = compose.onNodeWithText(fixture.image.title)
            opened.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            fun openImage() {
                opened.performKeyInput { pressKey(Key.Enter) }
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 10_000)
            }
            openImage()
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
            opened.assertIsFocused()
            openImage()

            fixture.removedCatalogIds =
                if (removeAll) fixture.allItems.map { it.id }.toSet() else setOf(fixture.image.id)
            if (recreateActivity) {
                compose.activityRule.scenario.recreate()
                compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 10_000)
            } else resumeArtifactRoute()
            waitUntilMainIdle("refreshed catalog omits the original row", 10_000) {
                artifactModel
                    .observeCatalog(ArtifactQuery(keyword = "launch"))
                    .value
                    .page
                    ?.items
                    ?.none { it.id == fixture.image.id } == true
            }
            compose.onNodeWithContentDescription("Back to artifacts").performClick()

            query.assertTextContains("launch").assertIsNotFocused()
            opened.assertDoesNotExist()
            if (removeAll) {
                val category = hasTestTag("search_type_Artifacts") and isFocused()
                compose.waitUntilExactlyOneExists(category, 10_000)
                compose.onNode(category).assertIsDisplayed()
            } else {
                val nearest = hasText(fixture.slides.title) and isFocused()
                compose.waitUntilExactlyOneExists(nearest, 10_000)
                compose.onNode(nearest).assertIsDisplayed().assertHeightIsAtLeast(72.dp)
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactCatalogReadRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun refreshedCatalogReplacesTheThumbnailWithoutMovingTheRow() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val original = Color.rgb(220, 190, 164)
        val replacement = Color.BLUE
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.imageResponse = {
            requested.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            MockResponse().setBody(Buffer().write(fixture.sampleImage(replacement)))
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.image.title)
        val row = compose.onNode(hasText(fixture.image.title) and hasTestTag("artifact_row"))
        val bounds = row.getUnclippedBoundsInRoot()
        fun thumbnailColor(): Int {
            val image = row.captureToImage().toPixelMap()
            return with(compose.density) { image[36.dp.roundToPx(), 36.dp.roundToPx()].toArgb() }
        }
        try {
            compose.waitUntil(5_000) { thumbnailColor() == original }
            val replacementUrl = app.fixture.server.url("/artifact-bytes/image-preview").toString()
            fixture.imageThumbnailUrl = replacementUrl
            resumeArtifactRoute()
            waitUntilMainIdle("replacement thumbnail in refreshed catalog", 5_000) {
                artifactModel
                    .observeCatalog(ArtifactQuery())
                    .value
                    .page
                    ?.items
                    ?.firstOrNull { it.id == fixture.image.id }
                    ?.thumbnail == replacementUrl
            }
            waitUntilMainIdle("replacement thumbnail request", 5_000) { requested.count == 0L }
            val fallback = thumbnailColor()
            assertTrue(fallback != original && fallback != replacement)
            assertEquals(bounds, row.getUnclippedBoundsInRoot())

            release.countDown()
            compose.waitUntil(5_000) { thumbnailColor() == replacement }
            assertEquals(bounds, row.getUnclippedBoundsInRoot())

            fixture.imageThumbnailUrl = null
            resumeArtifactRoute()
            compose.waitUntil(5_000) { thumbnailColor() == fallback }
            assertEquals(bounds, row.getUnclippedBoundsInRoot())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun uncachedFiltersStartTheirOwnSkeletonDelay() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.removedCatalogIds = setOf(fixture.slides.id)
        fixture.install()
        val release = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") release.await()
            respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        val skeletons = compose.onAllNodes(hasTestTag("artifact_row_skeleton"))
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val artifacts = compose.onNodeWithTag("search_type_Artifacts").performScrollTo()
        compose.mainClock.autoAdvance = false
        try {
            artifacts.performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(144)
            assertTrue(skeletons.fetchSemanticsNodes().isEmpty())

            compose.onNodeWithTag("artifact_type_filter").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onNode(hasText("Images") and hasAnyAncestor(isPopup())).performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(144)
            assertTrue(skeletons.fetchSemanticsNodes().isEmpty())
            compose.mainClock.advanceTimeBy(144)
            assertTrue(skeletons.fetchSemanticsNodes().isNotEmpty())
            val search = compose.onNodeWithTag("chat_search_bar").getUnclippedBoundsInRoot()
            val placeholder = skeletons[0].getUnclippedBoundsInRoot()
            assertEquals(16.dp, placeholder.left)
            assertEquals(search.right, placeholder.right)

            compose.onNodeWithTag("artifact_type_filter").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onNode(hasText("Presentations") and hasAnyAncestor(isPopup())).performClick()
            compose.mainClock.advanceTimeByFrame()
            assertTrue(skeletons.fetchSemanticsNodes().isEmpty())
            compose.mainClock.advanceTimeBy(288)
            assertTrue(skeletons.fetchSemanticsNodes().isNotEmpty())
        } finally {
            release.countDown()
            compose.mainClock.autoAdvance = true
        }
        awaitText("No artifacts of this type")
        assertTrue(skeletons.fetchSemanticsNodes().isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun catalogSkeletonReservesRoomForLargeText() {
        val scale = RuntimeEnvironment.getFontScale()
        val releaseCatalog = CountDownLatch(1)
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.beforeCatalog = { check(releaseCatalog.await(10, TimeUnit.SECONDS)) }
        fixture.install()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            compose.activityRule.scenario.onActivity {
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)

            val skeletons = compose.onAllNodes(hasTestTag("artifact_row_skeleton"))
            openArtifactsHub()
            compose.waitUntil(5_000) { skeletons.fetchSemanticsNodes().isNotEmpty() }
            val first = skeletons[0].assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("Large-font skeleton height was ${first.height}", first.height > 80.dp)

            releaseCatalog.countDown()
            awaitText(fixture.checklist.title)
            assertTrue(skeletons.fetchSemanticsNodes().isEmpty())
        } finally {
            releaseCatalog.countDown()
            RuntimeEnvironment.setFontScale(scale)
        }
    }

    @Test
    fun firstCatalogReadRespectsRetryAfterAndReportsExhaustedRetries() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val release = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        val attempts = CopyOnWriteArrayList<Long>()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                attempts.add(SystemClock.uptimeMillis())
                when (attempts.size) {
                    1 -> {
                        release.await()
                        MockResponse().setResponseCode(503).setHeader("Retry-After", "4")
                    }
                    2 -> {
                        releaseRetry.await()
                        MockResponse().setResponseCode(503)
                    }
                    else -> MockResponse().setResponseCode(503)
                }
            } else respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        val failureText = "Couldn’t load"
        val skeletons = compose.onAllNodes(hasTestTag("artifact_row_skeleton"))
        try {
            openArtifactsHub()
            waitUntilMainIdle(10_000) {
                attempts.size == 1 && skeletons.fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(failureText).assertDoesNotExist()
            release.countDown()
            compose.waitThroughRetries {
                assertTrue(skeletons.fetchSemanticsNodes().isNotEmpty())
                attempts.size == 2
            }
        } finally {
            release.countDown()
            releaseRetry.countDown()
        }
        compose.waitForRetryError(failureText)
        compose.onNodeWithContentDescription("Search artifacts").assertIsDisplayed()
        assertTrue(
            compose.onAllNodes(hasTestTag("artifact_row_skeleton")).fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(3, attempts.size)
        assertTrue(attempts[1] - attempts[0] >= 4_000)
        assertTrue(attempts[2] - attempts[1] >= 3_000)
        val panel = compose.onNodeWithTag("artifact_read_failure").assertIsDisplayed()
        val bounds = panel.getUnclippedBoundsInRoot()
        val label =
            compose
                .onNodeWithText(failureText)
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
                .getUnclippedBoundsInRoot()
        assertTrue(abs(((label.left - bounds.left) - (bounds.right - label.right)).value) <= 1f)
        assertTrue(label.top > bounds.top)
        shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.SECONDS)
        assertEquals(3, attempts.size)
        app.fixture.commandResponse = respond
        resumeArtifactRoute()
        awaitText(fixture.summary.title)
    }

    @Test
    fun resourcesIllustrationWaitsForBothRelatedReadsAndClearsWhenARelationArrives() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.removedCatalogIds = fixture.allItems.map { it.id }.toSet()
        fixture.install()
        val events = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") != null) events(request)
            else
                jsonResponse(
                    """{"events":[${chatEventWire(title = fixture.sourceTitle)},${chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    thread = CHAT_IN_PROJECT,
                    title = "Related conversation",
                )}],"hasMore":false}""",
                )
        }
        val communication = CountDownLatch(1)
        val related = AtomicBoolean()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/relations/children" ->
                    jsonResponse("""{"items":[]}""")
                "/api/chat-threads/$CHAT_PERSONAL/relations/communications" -> {
                    communication.await()
                    if (related.get())
                        jsonResponse(
                            """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Related conversation","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                        )
                    else jsonResponse("""{"items":[]}""")
                }
                else -> respond(request)
            }
        }
        val art = compose.onNodeWithTag("content-empty-illustration")
        try {
            app.responseGate.countDown()
            openChatResources(fixture.sourceTitle)
            awaitText("No artifacts yet")
            art.assertDoesNotExist()
        } finally {
            communication.countDown()
        }
        awaitText("No chat resources yet")
        art.assertIsDisplayed()
        related.set(true)
        (app.realtimeService as TestRealtimeService).invalidate()
        awaitText("Related chats")
        compose.onNodeWithText("Related conversation").assertIsDisplayed()
        compose.onNodeWithText("No artifacts yet").assertIsDisplayed()
        art.assertDoesNotExist()
    }

    @Test
    fun chatResourcesRestartsItsSkeletonDelayWhenTheReadIsReplaced() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val release = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog")
                check(release.await(10, TimeUnit.SECONDS))
            respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        val realtime = app.realtimeService as TestRealtimeService
        val skeletons = compose.onAllNodes(hasTestTag("artifact_row_skeleton"))
        try {
            openChatResources(fixture.sourceTitle)
            val catalog = chatCatalog
            waitUntilMainIdle(5_000) { catalog.value.initialReadRound != null }
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeBy(320)
            assertTrue(skeletons.fetchSemanticsNodes().isNotEmpty())
            val firstRound = catalog.value.initialReadRound
            realtime.invalidate(ChatChanges(artifactThreads = setOf(CHAT_PERSONAL)))
            waitUntilMainIdle(5_000) {
                catalog.value.initialReadRound?.let { it !== firstRound } == true
            }
            compose.mainClock.advanceTimeByFrame()
            assertTrue(skeletons.fetchSemanticsNodes().isEmpty())
        } finally {
            compose.mainClock.autoAdvance = true
            release.countDown()
        }
        awaitText(fixture.summary.title)
        assertTrue(skeletons.fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun workspaceRefreshFeedbackFollowsTheActiveFilter() {
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        val respond = app.fixture.commandResponse
        val failRefresh = AtomicBoolean(true)
        app.fixture.commandResponse = { request ->
            if (
                request.requestUrl?.encodedPath == "/api/artifacts/catalog" &&
                    failRefresh.getAndSet(false)
            ) {
                MockResponse().setResponseCode(400)
            } else respond(request)
        }

        resumeArtifactRoute()
        val failure = "Couldn’t refresh. Showing the last loaded artifacts."
        awaitText(failure)
        compose.onNodeWithText(fixture.summary.title).assertIsDisplayed()
        compose.onNodeWithTag("artifact_refresh_feedback").assertIsDisplayed()

        compose.mainClock.advanceTimeBy(5_500L)
        compose.onNodeWithText(failure).assertDoesNotExist()
        failRefresh.set(true)
        resumeArtifactRoute()
        awaitText(failure)

        selectArtifactFilter("Presentations")
        awaitText(fixture.slides.title)
        assertArtifactFilterSelected("Presentations")
        compose.onNodeWithText(failure).assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactCatalogAccessRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h380dp")
    fun chatResourcesResumesTheSameFailedPageAndEvictsOnConfirmedRevocation() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.pageSize = 3
        fixture.install()
        val realtime = app.realtimeService as TestRealtimeService
        val deny = AtomicBoolean(false)
        val appendRequests = AtomicInteger()
        val releaseFailure = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val url = request.requestUrl
            if (url?.encodedPath == "/api/artifacts/catalog" && deny.get()) {
                MockResponse().setResponseCode(403)
            } else if (
                url?.encodedPath == "/api/artifacts/catalog" &&
                    url.queryParameter("cursor") == "3" &&
                    appendRequests.incrementAndGet() == 1
            ) {
                check(releaseFailure.await(10, TimeUnit.SECONDS))
                MockResponse().setResponseCode(400)
            } else respond(request)
        }
        app.responseGate.countDown()
        val retained = compose.onNodeWithText(fixture.site.title)
        val before =
            try {
                openChatResources(fixture.sourceTitle)
                awaitText(fixture.summary.title)
                val chatResources = chatCatalog
                val list = compose.onNodeWithTag("chat_resources_list")
                list.performScrollToKey(fixture.site.id)
                // The related-chats skeleton also changes the list's scroll limit.
                waitUntilMainIdle("held append and confirmed related chats", 10_000) {
                    val related = chatResources.value.relatedChats.confirmed
                    appendRequests.get() == 1 &&
                        related?.created != null &&
                        related.communicating != null
                }
                list.performScrollToKey("resource-page-feedback")
                compose.waitUntil("chat resources list reaches the bottom", 10_000) {
                    val axis =
                        list
                            .fetchSemanticsNode()
                            .config[SemanticsProperties.VerticalScrollAxisRange]
                    val offset = axis.value()
                    offset > 0f && offset == axis.maxValue()
                }
                retained.assertIsDisplayed().getUnclippedBoundsInRoot()
            } finally {
                releaseFailure.countDown()
            }
        val notice = "Couldn’t load more"
        awaitText(notice)
        assertEquals(before, retained.getUnclippedBoundsInRoot())
        assertEquals(
            12.dp,
            compose.onNodeWithText(notice).getUnclippedBoundsInRoot().top - before.bottom,
        )
        assertEquals(1, appendRequests.get())
        resumeArtifactRoute()
        awaitText(fixture.slides.title)
        assertEquals(2, appendRequests.get())
        assertEquals(before, retained.getUnclippedBoundsInRoot())
        compose.onNodeWithText(notice).assertDoesNotExist()

        deny.set(true)
        realtime.invalidate(ChatChanges(artifactThreads = setOf(CHAT_PERSONAL)))
        val firstReadError = "You don’t have access to this artifact catalog"
        awaitText(firstReadError)
        assertInitialReadFeedback(firstReadError)
        compose.onNodeWithText(fixture.summary.title).assertDoesNotExist()
        val cache = ready.chats.cache
        waitUntilMainIdle(10_000) {
            runBlocking { cache.loadArtifactCatalog(CHAT_PERSONAL) == null }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h560dp")
    fun workspaceKeepsTheRetainedPageAndResumesItsFailedCursor() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.pageSize = 4
        fixture.install()
        val appendRequests = AtomicInteger()
        val releaseFailure = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val url = request.requestUrl
            if (
                url?.encodedPath == "/api/artifacts/catalog" &&
                    url.queryParameter("cursor") == "4" &&
                    appendRequests.incrementAndGet() == 1
            ) {
                check(releaseFailure.await(10, TimeUnit.SECONDS))
                MockResponse().setResponseCode(400)
            } else respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        val retained = compose.onNodeWithText(fixture.slides.title)
        val before =
            try {
                openArtifactsHub()
                awaitText(fixture.summary.title)
                val list = compose.onNodeWithTag("artifact_list")
                list.performScrollToNode(hasTestTag("artifact_row_skeleton"))
                list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 500f)) }
                retained.assertIsDisplayed().getUnclippedBoundsInRoot()
            } finally {
                releaseFailure.countDown()
            }
        val notice = "Couldn’t load more"
        awaitText(notice)
        assertEquals(before, retained.getUnclippedBoundsInRoot())
        assertEquals(
            12.dp,
            compose.onNodeWithText(notice).getUnclippedBoundsInRoot().top - before.bottom,
        )
        assertEquals(1, appendRequests.get())
        resumeArtifactRoute()
        awaitText(fixture.image.title)
        assertEquals(2, appendRequests.get())
        assertEquals(before, retained.getUnclippedBoundsInRoot())
        compose.onNodeWithText(notice).assertDoesNotExist()
    }

    @Test
    fun chatResourcesClosesAnOpenPreviewWhenConversationAccessIsLost() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitText(fixture.summary.title)
        compose.onNodeWithContentDescription("Back to chat resources").assertIsDisplayed()

        app.fixture.historyDetail = { MockResponse().setResponseCode(403) }
        compose.runOnIdle { ready.chats.history.invalidateDetail(CHAT_PERSONAL) }
        val unavailable = "This conversation was deleted or is unavailable."
        awaitText(unavailable)
        assertInitialReadFeedback(unavailable)
        compose.onNodeWithText(fixture.summary.title).assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to chat resources").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
    }

    @Test
    fun chatResourcesRechecksAnOpenCatalogAfterRealtimeResync() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val removed = AtomicBoolean(false)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog" && removed.get()) {
                jsonResponse("""{"artifacts":[],"nextCursor":null}""")
            } else respond(request)
        }
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)

        removed.set(true)
        (app.realtimeService as TestRealtimeService).invalidate()

        awaitText("No chat resources yet")
        compose.onNodeWithTag("content-empty-illustration").assertIsDisplayed()
        compose.onNodeWithText(fixture.summary.title).assertDoesNotExist()
    }

    private fun assertInitialReadFeedback(text: String) {
        val feedback =
            compose
                .onNodeWithText(text)
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
        val label = feedback.getUnclippedBoundsInRoot()
        val area = compose.onNodeWithTag("artifact_read_error_area").getUnclippedBoundsInRoot()
        assertEquals(16.dp, label.left - area.left)
        assertEquals(16.dp, area.right - label.right)
        assertEquals(24.dp, label.top - area.top)
        val layouts = mutableListOf<TextLayoutResult>()
        feedback.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val style = layouts.single().layoutInput.style
        assertEquals(14.sp, style.fontSize)
        assertEquals(20.sp, style.lineHeight)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactCatalogLinkReturnRootTest : ArtifactCatalogRootTestFixture() {
    private fun installRelatedChats(
        fixture: ArtifactApiFixture,
        communicationStatus: AtomicInteger = AtomicInteger(200),
    ) {
        fixture.install()
        val respondEvents = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                val source = chatEventWire(title = fixture.sourceTitle)
                val peer =
                    chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 23,
                        thread = CHAT_IN_PROJECT,
                        title = "Handoff conversation",
                    )
                jsonResponse("""{"events":[$source,$peer],"hasMore":false}""")
            } else respondEvents(request)
        }
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/relations/children" ->
                    jsonResponse(
                        """{"items":[{"id":"$CHAT_PERSONAL","threadId":"$CHAT_IN_PROJECT","title":"Original title","status":"idle","sourceRunId":"$CHAT_PERSONAL","createdAt":"2026-01-01T00:00:00Z"}]}""",
                    )
                "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                    if (communicationStatus.get() != 200) {
                        MockResponse().setResponseCode(communicationStatus.get())
                    } else
                        jsonResponse(
                            """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Handoff conversation","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                        )
                else -> respond(request)
            }
        }
    }

    @Test
    fun hubVideoSourceChatBackWaitsForCommitBeforeRetryingThePoster() {
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true)
        fixture.install()
        val reads = AtomicInteger()
        val details = AtomicInteger()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.video.id}" -> {
                    details.incrementAndGet()
                    val detail = JSONObject(checkNotNull(respond(request)?.getBody()).readUtf8())
                    detail.put("sourceChatThreadId", CHAT_PERSONAL)
                    detail.getJSONObject("file").put("previewImageUrl", "/artifacts/poster0001.png")
                    jsonResponse(detail.toString())
                }
                "/api/artifact-references/poster0001.png" -> {
                    reads.incrementAndGet()
                    MockResponse().setResponseCode(404)
                }
                else -> respond(request)
            }
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Files")
        awaitText(fixture.video.title)
        compose.onNodeWithText(fixture.video.title).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        waitUntilMainIdle("initial poster request", 8_000) { reads.get() > 0 }
        openArtifactActions()
        awaitText("View source conversation")
        compose.onNodeWithText("View source conversation").performClick()
        val chat = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val before = reads.get()
        val beforeDetails = details.get()
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(chat)
        compose.onNodeWithContentDescription("Play", useUnmergedTree = true).assertExists()
        back.cancel()
        chat.assertIsDisplayed()
        assertEquals(before, reads.get())

        back.assertShrinks(chat)
        assertEquals(before, reads.get())
        assertEquals(beforeDetails, details.get())
        back.commit()
        compose.onNodeWithContentDescription("Play").assertIsDisplayed()
        waitUntilMainIdle("poster request after return", 8_000) { reads.get() > before }
    }

    @Test
    fun relatedChatsDeduplicateAndReturnToTheResourcesList() {
        val fixture = ArtifactApiFixture(app.fixture)
        val communicationStatus = AtomicInteger(200)
        installRelatedChats(fixture, communicationStatus)
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText("Handoff conversation")
        compose.onNodeWithText("Original title").assertDoesNotExist()
        compose.onNodeWithText("Handoff conversation").assertHeightIsAtLeast(56.dp).performClick()
        compose.onNodeWithTag("chat_artifact_resources").assertDoesNotExist()
        val chat = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val underlay = compose.onNodeWithTag("chat_artifact_resources", useUnmergedTree = true)
        back.assertShrinks(chat)
        underlay.assertExists()
        compose.onNodeWithTag("chat_artifact_resources").assertDoesNotExist()
        back.cancel()
        underlay.assertDoesNotExist()
        chat.assertIsDisplayed()
        back.assertShrinks(chat)
        underlay.assertExists()
        back.commit()
        awaitText("Related chats")
        compose.onNodeWithText("Handoff conversation").assertIsDisplayed()

        val realtime = app.realtimeService as TestRealtimeService
        communicationStatus.set(400)
        realtime.invalidate()
        val failure = "Couldn’t load related chats"
        awaitText(failure)
        compose
            .onNode(hasText(failure) and hasAnyAncestor(hasTestTag("artifact_refresh_feedback")))
            .assertIsDisplayed()
        compose.onNodeWithText("Handoff conversation").assertIsDisplayed()

        communicationStatus.set(403)
        realtime.invalidate()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Handoff conversation").fetchSemanticsNodes().isEmpty()
        }
        awaitText("Related chats are no longer available")
        compose.onNodeWithText("Handoff conversation").assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactWorkflowResourcesRootTest : ArtifactCatalogRootTestFixture() {

    @Test
    @Config(
        qualifiers = "en-rUS-w400dp-h560dp",
        application = ArtifactWorkflowResourcesApplication::class,
    )
    fun workflowResourcesRefreshCachedAuthorityAndRestoreTheActivatedRow() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val firstRead = CountDownLatch(1)
        try {
            compose.activityRule.scenario.recreate()
            val artifacts = ArtifactApiFixture(app.fixture)
            artifacts.install()
            val workflows = WorkflowApiFixture(chats = app.fixture)
            workflows.releaseTitle = "   "
            val command = "release-review"
            val requestCount = AtomicInteger()
            val workflowVisible = AtomicBoolean(true)
            val respond = app.fixture.commandResponse
            app.fixture.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/workflows" -> {
                        if (requestCount.incrementAndGet() == 1) firstRead.await()
                        if (workflowVisible.get()) respond(request) else jsonResponse("[]")
                    }
                    "/api/chat-threads/$CHAT_PERSONAL/relations/children",
                    "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                        jsonResponse("""{"items":[]}""")
                    else -> respond(request)
                }
            }
            installAutomationHistory()
            app.responseGate.countDown()
            awaitText(artifacts.sourceTitle)
            seedAutomationResources("   ")
            assertEquals(0, requestCount.get())
            openChatResources(artifacts.sourceTitle)
            compose.waitUntil(10_000) {
                compose
                    .onAllNodes(hasContentDescription("Syncing chat resources"))
                    .fetchSemanticsNodes()
                    .isNotEmpty() && requestCount.get() == 1
            }
            awaitText(artifacts.slides.title)
            val list = compose.onNodeWithTag("chat_resources_list")
            list.performScrollToNode(hasText("Workflows"))
            compose.onNode(hasText("Workflows") and hasClickAction()).assertIsDisplayed()
            compose.onNodeWithContentDescription("Syncing chat resources").assertIsDisplayed()
            firstRead.countDown()
            awaitText(command)
            compose.onNode(hasText("Workflows") and hasClickAction()).assertDoesNotExist()
            compose.onNodeWithText("Historical workflow title").assertDoesNotExist()
            // Measure after the independent related-chats section has settled.
            val chatResources = chatCatalog
            waitUntilMainIdle(10_000) {
                val related = chatResources.value.relatedChats.confirmed
                related?.created != null && related.communicating != null
            }
            val workflowRow = hasText(command) and hasAnyAncestor(hasTestTag("chat_resources_list"))
            list.performScrollToNode(hasText(command))
            val row = compose.onNode(workflowRow)
            row.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            val bounds = row.assertIsFocused().getUnclippedBoundsInRoot()
            val listBounds = list.getUnclippedBoundsInRoot()
            assertEquals(listBounds.left + 16.dp, bounds.left)
            assertEquals(listBounds.right - 16.dp, bounds.right)
            row.performClick()
            awaitText(workflows.ruleTitle)
            compose.onNodeWithTag("workflow_tab_automations").assertIsSelected()
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntilExactlyOneExists(workflowRow and isFocused(), 10_000)
            assertEquals(bounds, row.assertIsFocused().getUnclippedBoundsInRoot())

            workflowVisible.set(false)
            (app.realtimeService as TestRealtimeService).invalidate()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText(command).fetchSemanticsNodes().isEmpty()
            }
            list.performScrollToNode(hasText("Slack"))
            compose.onNodeWithText("Slack").assertIsDisplayed()
            compose.onNodeWithText("Workflows and automations").assertDoesNotExist()
        } finally {
            firstRead.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(application = ArtifactWorkflowResourcesApplication::class)
    fun workflowResourcesRecheckAfterResyncDuringAnOlderRead() {
        val artifacts = ArtifactApiFixture(app.fixture)
        artifacts.install()
        val workflows = WorkflowApiFixture(chats = app.fixture)
        workflows.releaseTitle = "Weekly release workflow"
        val workflowVisible = AtomicBoolean(true)
        val workflowReads = AtomicInteger()
        val releaseFirstRead = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/workflows") {
                val response =
                    if (workflowVisible.get()) respond(request)
                    else
                        jsonResponse(
                                """{"error":{"code":"FORBIDDEN","message":"Workflows unavailable"}}""",
                            )
                            .setResponseCode(403)
                if (workflowReads.incrementAndGet() == 1) releaseFirstRead.await()
                response
            } else respond(request)
        }
        installAutomationHistory()
        app.responseGate.countDown()
        awaitText(artifacts.sourceTitle)
        seedAutomationResources(workflows.releaseTitle)
        try {
            openChatResources(artifacts.sourceTitle)
            compose.waitUntil(10_000) {
                compose
                    .onAllNodes(hasContentDescription("Syncing chat resources"))
                    .fetchSemanticsNodes()
                    .isNotEmpty() && workflowReads.get() == 1
            }
            awaitText(artifacts.summary.title)
            compose
                .onNodeWithTag("chat_resources_list")
                .performScrollToNode(hasText(workflows.releaseTitle))
            compose.onNodeWithText(workflows.releaseTitle).assertIsDisplayed()

            val artifactReads = artifacts.catalogScopes.size
            workflowVisible.set(false)
            (app.realtimeService as TestRealtimeService).invalidate()
            compose.waitUntil(10_000) {
                compose
                    .onAllNodes(hasTestTag("chat_resources_list"))
                    .fetchSemanticsNodes()
                    .isNotEmpty() && artifacts.catalogScopes.size > artifactReads
            }
            assertEquals(1, workflowReads.get())
            releaseFirstRead.countDown()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText(workflows.releaseTitle).fetchSemanticsNodes().isEmpty()
            }
            assertEquals(2, workflowReads.get())
            compose.onNodeWithText("Slack").assertIsDisplayed()
        } finally {
            releaseFirstRead.countDown()
        }
    }

    @Test
    @Config(application = ArtifactWorkflowResourcesApplication::class)
    fun resourcesQueuesRefreshFailuresAndRetiresDisplayedFeedbackOnPreview() {
        val releaseArtifacts = CountDownLatch(1)
        val releaseRelated = CountDownLatch(1)
        try {
            val artifacts = ArtifactApiFixture(app.fixture)
            artifacts.install()
            val workflows = WorkflowApiFixture(chats = app.fixture)
            workflows.releaseTitle = "Weekly release workflow"
            val failing = AtomicBoolean(false)
            val respond = app.fixture.commandResponse
            app.fixture.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog" ->
                        if (failing.get()) {
                            check(releaseArtifacts.await(10, TimeUnit.SECONDS))
                            MockResponse().setResponseCode(400)
                        } else respond(request)
                    "/api/workflows" ->
                        if (failing.get()) MockResponse().setResponseCode(400) else respond(request)
                    "/api/chat-threads/$CHAT_PERSONAL/relations/children" ->
                        jsonResponse("""{"items":[]}""")
                    "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                        if (failing.get()) {
                            check(releaseRelated.await(10, TimeUnit.SECONDS))
                            MockResponse().setResponseCode(400)
                        } else jsonResponse("""{"items":[]}""")
                    else -> respond(request)
                }
            }
            installAutomationHistory()
            app.responseGate.countDown()
            openChatResources(artifacts.sourceTitle)
            awaitText(artifacts.summary.title)
            val catalog = chatCatalog
            compose.waitUntil(8_000) {
                compose.runOnIdle {
                    val state = catalog.value
                    state.workflows.confirmedIds == setOf(WORKFLOW_RELEASE) &&
                        state.relatedChats.confirmed?.communicating != null &&
                        state.reading == null
                }
            }

            val host = hasAnyAncestor(hasTestTag("artifact_refresh_feedback"))
            val artifactFailure = "Couldn’t refresh. Showing the last loaded artifacts."
            val workflowFailure = "Couldn’t load related workflows"
            val relatedFailure = "Couldn’t load related chats"
            val realtime = app.realtimeService as TestRealtimeService
            failing.set(true)
            realtime.invalidate()
            compose.waitUntilExactlyOneExists(hasText(workflowFailure) and host, 8_000)
            releaseArtifacts.countDown()
            compose.waitUntil(8_000) {
                compose.runOnIdle { catalog.value.refreshFailure != null }
            }
            compose.onNodeWithText(workflowFailure).assertIsDisplayed()
            compose.onNodeWithText(artifactFailure).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(5_500)
            compose.waitUntilExactlyOneExists(hasText(artifactFailure) and host, 8_000)
            compose
                .onNodeWithTag("chat_resources_list")
                .performScrollToNode(hasText(workflows.releaseTitle))
            compose.onNodeWithText(workflows.releaseTitle).assertIsDisplayed()
            compose
                .onNodeWithTag("chat_resources_list")
                .performScrollToNode(hasText(artifacts.summary.title))
            compose.onNodeWithText(artifacts.summary.title).performClick()
            val back = compose.onNodeWithContentDescription("Back to chat resources")
            back.assertIsDisplayed()
            releaseRelated.countDown()
            compose.waitUntil(8_000) {
                compose.runOnIdle { catalog.value.relatedChats.refreshFailure != null }
            }
            back.performClick()
            compose.waitUntilExactlyOneExists(hasText(relatedFailure) and host, 8_000)
            compose.onNodeWithText(workflowFailure).assertDoesNotExist()
            compose.onNodeWithText(artifactFailure).assertDoesNotExist()

            failing.set(false)
            realtime.invalidate()
            compose.waitUntilDoesNotExist(hasText(relatedFailure), 8_000)
            compose.onNodeWithText("Related chats").assertDoesNotExist()
        } finally {
            releaseArtifacts.countDown()
            releaseRelated.countDown()
        }
    }

    private fun seedAutomationResources(workflowTitle: String) {
        runBlocking {
            val store = ready.chats.cache
            val checkpoint =
                ConversationHistorySync(app.fixture.service).synchronize(CHAT_PERSONAL, null)
            val now = System.currentTimeMillis()
            store.saveHistory(checkpoint, now)
            store.saveWorkflowResources(
                CHAT_PERSONAL,
                ConfirmedWorkflowResources(
                    listOf(WorkflowResource(WORKFLOW_RELEASE, workflowTitle)),
                    now - 11 * 60_000,
                ),
            )
        }
    }

    private fun installAutomationHistory() {
        val before = app.fixture.historyRows
        app.fixture.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        app.fixture.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) before(request)
            else {
                val launch =
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 1,
                        type = "input.automation",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"Historical workflow title"},{"type":"source","kind":"slack"}]}}""",
                    )
                val rows =
                    if ((url.queryParameter("sinceSeqId")?.toLong() ?: 0L) == 0L)
                        "$launch,${historyEventWire(type = "run.completed", payload = "null")}"
                    else ""
                jsonResponse(
                    """{"rows":[$rows],"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37},"hasMore":false}""",
                )
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactRefreshPaneRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun compactPreviewDismissesTheCatalogNoticeWithoutRepeatingItOnBack() {
        val fixture = openCatalog()
        failCatalogRefresh()
        awaitText(refreshMessage)
        val row = compose.onNodeWithText(fixture.summary.title)
        row.performClick()
        val back = compose.onNodeWithContentDescription("Back to artifacts")
        back.assertIsDisplayed()
        compose.onNodeWithText(refreshMessage).assertDoesNotExist()
        back.performClick()

        row.assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText(refreshMessage).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun splitPreviewKeepsTheNoticeInTheStillVisibleCatalog() {
        val fixture = openCatalog()
        failCatalogRefresh()
        awaitText(refreshMessage)
        compose.onNodeWithText(fixture.summary.title).performClick()

        compose.onNodeWithContentDescription("Back to artifacts").assertIsDisplayed()
        compose.onNodeWithText(refreshMessage).assertIsDisplayed()
    }

    @Test
    fun resourceListWaitsForBackToCommitBeforePaging() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.pageSize = 2
        fixture.removedCatalogIds = setOf(fixture.site.id, fixture.slides.id)
        fixture.install()
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        val preview = compose.onNodeWithContentDescription("Back to chat resources")
        awaitText("Preview only", partial = true)

        // A refresh adds a second page while the file covers the list.
        val catalog = chatCatalog
        fixture.removedCatalogIds = emptySet()
        (app.realtimeService as TestRealtimeService).invalidate()
        waitUntilMainIdle(10_000) { catalog.value.page?.nextCursor == "2" }
        val nextPage = CHAT_PERSONAL to "2"
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(preview)
        compose.onNodeWithTag("chat_resources_list", useUnmergedTree = true).assertExists()
        back.cancel()
        preview.assertIsDisplayed()
        assertTrue(nextPage !in fixture.catalogScopes)

        back.assertShrinks(preview)
        compose.runOnIdle {
            assertNull(catalog.value.reading)
            assertEquals("2", catalog.value.page?.nextCursor)
        }
        back.commit()
        awaitText(fixture.slides.title)
        assertEquals(1, fixture.catalogScopes.count { it == nextPage })
    }

    @Test
    fun resourcesFailureWhileCoveredIsAnnouncedWhenTheListReturns() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            failCatalogRefresh {
                entered.countDown()
                release.await()
            }
            waitUntilMainIdle(5_000) { entered.count == 0L }
            compose.onNodeWithText(fixture.summary.title).performClick()
            val back = compose.onNodeWithContentDescription("Back to chat resources")
            back.assertIsDisplayed()
            release.countDown()
            waitUntilMainIdle(5_000) { chatCatalog.value.refreshFailure != null }
            compose.mainClock.advanceTimeBy(5_500)
            compose.onNodeWithText(refreshMessage).assertDoesNotExist()
            back.performClick()

            compose.onNodeWithText(fixture.summary.title).assertIsDisplayed().assertIsFocused()
            awaitText(refreshMessage)
        } finally {
            release.countDown()
        }
    }

    private fun openCatalog(): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        return fixture
    }

    private fun failCatalogRefresh(beforeResponse: () -> Unit = {}) {
        val respond = app.fixture.commandResponse
        val fail = AtomicBoolean(true)
        app.fixture.commandResponse = { request ->
            if (
                request.requestUrl?.encodedPath == "/api/artifacts/catalog" && fail.getAndSet(false)
            ) {
                beforeResponse()
                MockResponse().setResponseCode(400)
            } else respond(request)
        }
        resumeArtifactRoute()
    }

    private val refreshMessage = "Couldn’t refresh. Showing the last loaded artifacts."
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactChatResourcesCatalogCacheRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun staleChatResourcesRestoreWhileSyncingAndRefreshFailureKeepsRows() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        val item = ArtifactItem(fixture.summary.id, fixture.summary.title, ArtifactKind.File, 1_000)
        seedChatCatalog(listOf(item), ageMinutes = 11)
        val cache = ready.chats.cache
        val release = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                release.await()
                MockResponse().setResponseCode(400)
            } else respond(request)
        }
        val refreshing = compose.onNodeWithContentDescription("Syncing chat resources")
        val resource = compose.onNodeWithText(item.title)
        val resourceBounds =
            try {
                openChatResources(fixture.sourceTitle)
                awaitText(item.title)
                refreshing.assertIsDisplayed()
                val progress = refreshing.getUnclippedBoundsInRoot()
                val bounds = resource.getUnclippedBoundsInRoot()
                assertTrue(progress.bottom <= bounds.top)
                bounds
            } finally {
                release.countDown()
            }
        val failure = "Couldn’t refresh. Showing the last loaded artifacts."
        awaitText(failure)
        resource.assertIsDisplayed()
        assertEquals(resourceBounds, resource.getUnclippedBoundsInRoot())
        val pane = compose.onNodeWithTag("chat_resources_list").getUnclippedBoundsInRoot()
        val snackbar = compose.onNodeWithTag("artifact_refresh_feedback").getUnclippedBoundsInRoot()
        assertEquals(8.dp, pane.bottom - snackbar.bottom)
        refreshing.assertDoesNotExist()
        assertEquals(
            item,
            runBlocking { cache.loadArtifactCatalog(CHAT_PERSONAL)?.page?.items?.single() },
        )
    }

    @Test
    fun previewContinuesFromTheCachedChatCatalogCursorWhileTheFreshReadIsPending() {
        val fixture = ArtifactApiFixture(app.fixture)
        val fresh = CountDownLatch(1)
        val continuation = CopyOnWriteArrayList<Pair<String?, String?>>()
        fixture.beforeCatalog = { request ->
            val url = checkNotNull(request.requestUrl)
            val cursor = url.queryParameter("cursor")
            val direction = url.queryParameter("direction")
            if (cursor == null) {
                assertEquals(null, direction)
                check(fresh.await(15, TimeUnit.SECONDS))
            } else continuation.add(cursor to direction)
        }
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        seedChatCatalog(
            listOf(
                ArtifactItem(
                    fixture.checklist.id,
                    fixture.checklist.title,
                    ArtifactKind.File,
                    1_000,
                ),
            ),
            ageMinutes = 1,
            cursor = "1",
        )
        try {
            openChatResources(fixture.sourceTitle)
            awaitText(fixture.checklist.title)
            compose.onNodeWithText(fixture.checklist.title).performClick()
            val next =
                SemanticsMatcher("has next item") { node ->
                    node.config.contains(SemanticsActions.CustomActions) &&
                        node.config[SemanticsActions.CustomActions].any { it.label == "Next item" }
                }
            val current = hasContentDescription(fixture.checklist.title) and next
            compose.waitUntilExactlyOneExists(current, 8_000)
            assertEquals(listOf("1" to null), continuation.toList())
            val action =
                compose
                    .onNode(current)
                    .fetchSemanticsNode()
                    .config[SemanticsActions.CustomActions]
                    .single { it.label == "Next item" }
            compose.runOnIdle { assertTrue(action.action()) }
            awaitText("Positioning:", partial = true)
            compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Chat resources")
        } finally {
            fresh.countDown()
        }
    }

    @Test
    fun recentlyConfirmedEmptyChatCatalogRemainsVisibleThroughRefreshFailure() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val release = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                release.await()
                MockResponse().setResponseCode(400)
            } else respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        seedChatCatalog(emptyList(), ageMinutes = 9)
        val empty = "No chat resources yet"
        val art = compose.onNodeWithTag("content-empty-illustration")
        try {
            openChatResources(fixture.sourceTitle)
            awaitText(empty)
            art.assertIsDisplayed()
            compose.onNodeWithContentDescription("Syncing chat resources").assertDoesNotExist()
            assertTrue(
                compose
                    .onAllNodes(hasTestTag("artifact_row_skeleton"))
                    .fetchSemanticsNodes()
                    .isEmpty(),
            )
        } finally {
            release.countDown()
        }
        val failure = "Couldn’t refresh. Showing the last loaded artifacts."
        awaitText(failure)
        compose.onNodeWithText(empty).assertIsDisplayed()
        art.assertIsDisplayed()
        compose.onNodeWithTag("artifact_refresh_feedback").assertIsDisplayed()
        app.fixture.commandResponse = respond
        resumeArtifactRoute()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(empty).assertDoesNotExist()
        art.assertDoesNotExist()
        compose.onNodeWithText(failure).assertDoesNotExist()
    }

    private fun seedChatCatalog(
        items: List<ArtifactItem>,
        ageMinutes: Int,
        cursor: String? = null,
    ) {
        waitUntilMainIdle(10_000) {
            ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready !=
                null
        }
        val cache = ready.chats.cache
        runBlocking {
            cache.saveArtifactCatalog(
                CHAT_PERSONAL,
                ConfirmedArtifactCatalog(
                    ArtifactPage(items, cursor),
                    System.currentTimeMillis() - ageMinutes * 60_000L,
                ),
                appendedTo = null,
            )
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactCatalogRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun emptyCatalogActionsRestoreFocusAndKeepTheSelectedTypeWhenClearing() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.removedCatalogIds = setOf(fixture.slides.id)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.checklist.title)

            selectArtifactFilter("Files")
            val query = compose.onNodeWithTag("chat_search_query")
            query.performTextReplacement("no matching artifact")
            awaitText("No matching artifacts")
            val title =
                compose
                    .onNodeWithText("No matching artifacts", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            val list = compose.onNodeWithTag("artifact_list").getUnclippedBoundsInRoot()
            val art =
                compose
                    .onNodeWithTag("content-empty-illustration")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            assertEquals((list.left + list.right).value, (title.left + title.right).value, 2f)
            assertEquals(16f, (title.top - art.bottom).value, 1f)
            clickCatalogEmptyAction("Clear keyword")
            awaitText(fixture.checklist.title)
            query.assertIsFocused()
            assertEquals(
                "",
                query.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
            )
            assertArtifactFilterSelected("Files")
            compose.onNodeWithText("Yesterday").assertIsDisplayed()

            selectArtifactFilter("Presentations")
            awaitText("No artifacts of this type")
            clickCatalogEmptyAction("Show all")
            awaitText(fixture.checklist.title)
            assertArtifactFilterSelected("All")
            compose.onNodeWithTag("artifact_type_filter").assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun clickCatalogEmptyAction(label: String) {
        val action = compose.onNodeWithText(label).assertHeightIsAtLeast(48.dp)
        val text = compose.onNodeWithText(label, useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val style = layouts.single().layoutInput.style
        assertEquals(14.sp, style.fontSize)
        assertEquals(20.sp, style.lineHeight)
        assertEquals(FontWeight.Medium, style.fontWeight)
        val bounds = action.getUnclippedBoundsInRoot()
        val labelBounds = text.getUnclippedBoundsInRoot()
        val startInset = labelBounds.left - bounds.left
        val endInset = bounds.right - labelBounds.right
        assertTrue(startInset >= 12.dp)
        assertTrue(endInset >= 12.dp)
        assertTrue(abs((startInset - endInset).value) <= 1f)
        action.performClick()
    }

    private fun awaitDebouncedCatalogSearch(
        query: ArtifactQuery,
        conditionDescription: String,
        condition: (ArtifactCatalogState) -> Boolean,
    ) {
        val catalog = artifactModel.observeCatalog(query)
        waitUntilMainIdle("catalog starts ${query.keyword} search", 10_000) {
            catalog.value.let { it.reading != null || condition(it) }
        }
        if (catalog.value.reading != null) {
            shadowOf(Looper.getMainLooper())
                .idleFor(ArtifactCatalogSearchDebounceMillis, TimeUnit.MILLISECONDS)
        }
        waitUntilMainIdle(conditionDescription, 10_000) { condition(catalog.value) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w840dp-h820dp")
    fun wideCatalogRevealsKeyboardFiltersAndKeepsFocusOnTheActivatedResult() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val originalScale = RuntimeEnvironment.getFontScale()
        instrumentation.setInTouchMode(false)
        try {
            RuntimeEnvironment.setFontScale(1.5f)
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture, includeVideo = true)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.checklist.title)

            selectArtifactFilter("Presentations")
            awaitText(fixture.slides.title)
            val query = compose.onNodeWithTag("chat_search_query")
            query.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            query.performTextReplacement("launch")
            query.assertTextContains("launch")
            awaitDebouncedCatalogSearch(
                ArtifactQuery(ArtifactFilter.Presentations, "launch"),
                "catalog shows the committed presentation search",
            ) {
                it.page?.items?.singleOrNull()?.id == fixture.slides.id && it.reading == null
            }

            val row = compose.onNode(hasText(fixture.slides.title) and hasClickAction())
            row.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            row.performKeyInput { pressKey(Key.Enter) }
            compose.waitUntil(10_000) { loadedWebsiteUrl() != null }
            row.assertIsFocused().assertIsSelected()

            query.performTextReplacement("")
            selectArtifactFilter("All")
            awaitText(fixture.checklist.title)
            compose.onNodeWithContentDescription(fixture.slides.title).assertExists()

            repeat(8) { index ->
                val keyword = "other query $index"
                query.performTextReplacement(keyword)
                awaitDebouncedCatalogSearch(
                    ArtifactQuery(keyword = keyword),
                    "changed search is confirmed",
                ) {
                    it.page != null && it.reading == null
                }
            }
            val refresh = CountDownLatch(1)
            fixture.beforeCatalog = { request ->
                if (request.requestUrl?.queryParameter("keyword") == "launch") refresh.await()
            }
            try {
                compose.onNodeWithContentDescription("Back to artifacts").performClick()
                assertArtifactFilterSelected("Presentations")
                query.assertTextContains("launch")
                row.assertIsFocused()
            } finally {
                refresh.countDown()
            }
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun catalogUsesTheDesignedDateSpacingAndRowAlignment() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.checklist.title)

        val first = compose.onNodeWithText(fixture.checklist.title).getUnclippedBoundsInRoot()
        val title =
            compose
                .onNodeWithText(fixture.checklist.title, useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        val today = compose.onNodeWithText("Today").assertIsDisplayed().getUnclippedBoundsInRoot()
        val filtersNode = compose.onNodeWithTag("search_type_Artifacts")
        val filters = filtersNode.getUnclippedBoundsInRoot()
        val filtersTouchBottom =
            with(compose.density) {
                filtersNode.fetchSemanticsNode().touchBoundsInRoot.bottom.toDp()
            }
        assertEquals(32.dp, filters.height)
        assertEquals(8.dp, today.top - filtersTouchBottom)
        assertEquals(16.dp, today.top - filters.bottom)
        val nextDay =
            compose.onNodeWithText("Yesterday").assertIsDisplayed().getUnclippedBoundsInRoot()
        val slidesDay =
            compose
                .onNodeWithText(olderArtifactHeading(fixture.slides))
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val imageDay =
            compose
                .onNodeWithText(olderArtifactHeading(fixture.image))
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals("Title bounds $title in row $first", 72.dp, first.height)
        assertTrue(title.top - first.top >= 10.dp)
        assertEquals(68.dp, title.left - first.left)
        assertEquals(8.dp, first.top - today.bottom)
        assertEquals(12.dp, nextDay.top - first.bottom)
        assertEquals(first.left, today.left)
        assertEquals(today.left, nextDay.left)
        assertTrue(nextDay.top < slidesDay.top && slidesDay.top < imageDay.top)
        assertEquals(today.left, slidesDay.left)
        assertEquals(today.left, imageDay.left)
    }

    @Test
    fun catalogRegroupsExistingRowsWhenTheDeviceTimeZoneChanges() {
        val original = TimeZone.getDefault()
        val utcHour = Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.HOUR_OF_DAY)
        // Put the current time near 18:00 and the fixture's 10:20 entry before the new midnight.
        val hours = 18 - utcHour
        fun zone(offset: Int) = TimeZone.getTimeZone("GMT%+03d:00".format(Locale.ROOT, offset))
        try {
            TimeZone.setDefault(zone(hours))
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.checklist.title)
            compose.onNodeWithText("Today").assertIsDisplayed()
            val requests = fixture.catalogQueries.size

            compose.runOnIdle {
                TimeZone.setDefault(zone(hours - 12))
                app.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("Today").fetchSemanticsNodes().isEmpty()
            }
            val yesterday = compose.onNodeWithText("Yesterday").getUnclippedBoundsInRoot()
            val row = compose.onNodeWithText(fixture.checklist.title).getUnclippedBoundsInRoot()
            assertTrue(row.top >= yesterday.bottom)
            assertEquals(requests, fixture.catalogQueries.size)
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstDisplayAndSourceReturnUseTheNativeCatalogAndReferenceAuthority() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val firstPage = CountDownLatch(1)
        fixture.beforeCatalog = { firstPage.await() }
        app.responseGate.countDown()
        try {
            awaitText(fixture.sourceTitle)
            assertTrue(fixture.catalogQueries.isEmpty())
            openArtifactsHub()
            compose.onNodeWithTag("artifact_catalog").assertIsDisplayed()
            compose.onNodeWithContentDescription("Search artifacts").assertIsDisplayed()
            compose.onNodeWithText(fixture.summary.title).assertDoesNotExist()
        } finally {
            firstPage.countDown()
        }
        awaitText(fixture.summary.title)
        compose.onNodeWithText("Today").assertIsDisplayed()
        compose.onNodeWithText("Yesterday").assertIsDisplayed()
        compose.onNodeWithText(olderArtifactHeading(fixture.slides)).assertIsDisplayed()
        compose.onNodeWithText(fixture.summary.title).assertHeightIsAtLeast(72.dp)
        compose.onNodeWithTag("chat_search_query").performTextReplacement("Product launch")
        compose.waitUntilDoesNotExist(hasText(fixture.checklist.title), 10_000)
        awaitText(fixture.summary.title)
        compose.onNodeWithText("Yesterday").assertIsDisplayed()
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitText("Preview only", partial = true)
        val previewTitleLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("artifact_preview_title").performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(previewTitleLayouts))
        }
        val titleStyle = previewTitleLayouts.single().layoutInput.style
        assertEquals(22.sp, titleStyle.fontSize)
        assertEquals(28.sp, titleStyle.lineHeight)
        assertEquals(FontWeight.Normal, titleStyle.fontWeight)
        compose.onNodeWithText("Save file").assertDoesNotExist()
        val sourceAction =
            compose.onNodeWithTag("artifact_source_conversation").assertHeightIsAtLeast(48.dp)
        sourceAction.assert(
            hasContentDescription("View source conversation · ${fixture.sourceTitle}"),
        )
        assertEquals(12.dp, sourceAction.getUnclippedBoundsInRoot().left)
        assertEquals(48.dp, sourceAction.getUnclippedBoundsInRoot().height)
        sourceAction.performClick()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitSource()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.checklist.title).assertDoesNotExist()
        assertTrue(fixture.catalogQueries.contains(null to "Product launch"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h360dp")
    fun compactCatalogRestoresTheScrolledSearchResultAfterPreview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.checklist.title)

            val query = compose.onNodeWithTag("chat_search_query")
            query.performTextReplacement("launch")
            compose.waitUntilDoesNotExist(hasText(fixture.checklist.title), 10_000)
            awaitText(fixture.summary.title)
            val image = compose.onNodeWithText(fixture.image.title)
            val list = compose.onNodeWithTag("artifact_list")
            compose.onNodeWithText("Yesterday").assertIsDisplayed()
            val dateHeading = olderArtifactHeading(fixture.image)
            list.performScrollToNode(hasText(dateHeading))
            compose.onNodeWithText(dateHeading).assertIsDisplayed()
            list.performScrollToNode(hasText(fixture.image.title))
            val imageClock =
                DateFormat.getTimeFormat(compose.activity)
                    .format(Date.from(Instant.parse(fixture.image.date)))
            image.assertTextContains("Image · $imageClock")
            image.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            val rowBounds = image.assertIsFocused().getUnclippedBoundsInRoot()
            image.performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription(fixture.image.title), 10_000)
            compose.onNodeWithContentDescription("Back to artifacts").performClick()

            query.assertTextContains("launch").assertIsNotFocused()
            assertEquals(rowBounds, image.assertIsFocused().getUnclippedBoundsInRoot())
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun olderArtifactHeading(item: ArtifactApiFixture.Item): String {
        val zone = ZoneId.systemDefault()
        val day = Instant.parse(item.date).atZone(zone).toLocalDate()
        val skeleton = if (day.year == LocalDate.now(zone).year) "MMMd" else "yMMMd"
        val pattern = DateFormat.getBestDateTimePattern(Locale.US, skeleton)
        return day.format(DateTimeFormatter.ofPattern(pattern, Locale.US))
    }

    @Test
    fun touchBackFromAnArtifactKeepsTheDirectorySearchUnfocused() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.summary.title)
            compose.onNodeWithText(fixture.summary.title).performClick()
            awaitText("Preview only", partial = true)

            compose.onNodeWithContentDescription("Back to artifacts").performClick()

            compose.onNodeWithTag("chat_search_query").assertIsNotFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun openingTheSourceConversationLeavesFindAndBackRestoresThePreview() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText("Native history reply")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        val find = compose.onNodeWithTag("conversation_find")
        find.assertIsDisplayed()

        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()
        compose.onNodeWithTag("artifact_source_conversation").performClick()

        find.assertDoesNotExist()
        compose.onNodeWithText("Native history reply").assertIsDisplayed()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        find.assertIsDisplayed()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        find.assertDoesNotExist()

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Chat resources").performClick()
        compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("chat_artifact_resources").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitSource()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun returningFromTheWorkspaceCatalogKeepsFindWithoutReplayingItsFocusRequests() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText("Native history reply")
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        val query = compose.onNodeWithTag("conversation_find_query")
        query.assertIsFocused().performTextReplacement("Native history")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)

        val backToWorkspace = compose.onNodeWithContentDescription("Back")
        openArtifactsHub()
        assertToolbarButtonSize("Back")
        backToWorkspace.performClick()
        query.assertTextContains("Native history").assertIsNotFocused()
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)

        val result = compose.onNodeWithText("Native history reply")
        result.performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_find_hit"), 10_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        result.assertIsFocused()

        openArtifactsHub()
        backToWorkspace.performClick()
        query.assertTextContains("Native history").assertIsNotFocused()
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        result.assertIsNotFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideFiltersKeepThePreviewAndDownloadRechecksTheGrant() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.pageSize = 2
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.image.title)
        assertTrue(fixture.catalogQueries.size >= 3)
        compose.onNodeWithText(fixture.checklist.title).performClick()
        awaitFileAction("Save file")
        closeArtifactActions()
        val previewScope = compose.onNodeWithTag("artifact_preview_scope_title")
        previewScope.assertTextEquals("Artifacts")
        selectArtifactFilter("Images")
        waitUntilMainIdle(10_000) { fixture.catalogQueries.contains("image" to null) }
        previewScope.assertTextEquals("Artifacts")
        compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
        awaitFileAction("Save file")
        compose.onNodeWithText("Save file").assertIsDisplayed()
        closeArtifactActions()
        val model = artifactModel
        fun awaitSaveResult(result: ArtifactSaveResult) {
            val expected = fixture.checklist.id to result
            // Deliver the network result before asking Compose to synchronize the UI.
            waitUntilMainIdle(10_000) { model.saveResult.value == expected }
        }

        val saved = ByteArrayOutputStream()
        compose.runOnIdle {
            model.previewStore.expectSaveConfirmation(fixture.checklist.id)
            model.save(fixture.checklist.id) { saved }
        }
        awaitSaveResult(ArtifactSaveResult.Saved)
        compose.onNodeWithText("File saved").assertIsDisplayed()
        assertEquals(fixture.checklistBody, saved.toString(Charsets.UTF_8.name()))
        fixture.downloadGranted = false
        compose.runOnIdle {
            model.save(fixture.checklist.id) { error("Denied save opened the destination") }
        }
        awaitSaveResult(ArtifactSaveResult.Denied)
        compose.onNodeWithText("Download access is unavailable.").assertIsDisplayed()
        compose.onNodeWithText("Save file").assertDoesNotExist()
        assertEquals(2, fixture.requestedDownloads.size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun reopeningTheOriginalArtifactWhileSavingDoesNotRepeatTheOldConfirmation() {
        val fixture = ArtifactApiFixture(app.fixture, summaryDownloadAllowed = true)
        val finishDownload = CountDownLatch(1)
        fixture.beforeDownload = { finishDownload.await() }
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.checklist.title)
        compose.onNodeWithText(fixture.checklist.title).performClick()
        awaitFileAction("Save file")

        val saved = ByteArrayOutputStream()
        val model = artifactModel
        try {
            compose.runOnIdle {
                model.previewStore.expectSaveConfirmation(fixture.checklist.id)
                model.save(fixture.checklist.id) { saved }
            }
            waitUntilMainIdle(10_000) { fixture.requestedDownloads.isNotEmpty() }

            compose.onNodeWithText(fixture.summary.title).performClick()
            awaitFileAction("Save file")
            compose.onNodeWithText("Save file").assertIsNotEnabled()
            closeArtifactActions()

            compose.onNodeWithText(fixture.checklist.title).performClick()
            fixture.checklistBody.lines().forEach { awaitText(it.substringAfter(". ")) }
            awaitFileAction("Save file")
            compose.onNodeWithText("Save file").assertIsNotEnabled()
        } finally {
            finishDownload.countDown()
        }
        compose.waitUntil(10_000) {
            compose
                .onAllNodes(hasText("Save file") and isEnabled())
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertEquals(fixture.checklistBody, saved.toString(Charsets.UTF_8.name()))
        compose.onNodeWithText("File saved").assertDoesNotExist()
    }

    @Test
    fun saveRetriesTheGrantButDoesNotReplayADestinationWrite() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val grantAttempts = AtomicInteger()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (
                request.requestUrl?.encodedPath ==
                    "/api/artifact-references/checklist1.md/download" &&
                    grantAttempts.incrementAndGet() <= 2
            ) {
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            } else respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.checklist.title)
        compose.onNodeWithText(fixture.checklist.title).performClick()
        awaitFileAction("Save file")
        closeArtifactActions()
        val model = artifactModel
        val saved = ByteArrayOutputStream()
        val destinationAttempts = AtomicInteger()
        compose.runOnIdle {
            model.previewStore.expectSaveConfirmation(fixture.checklist.id)
            model.save(fixture.checklist.id) {
                destinationAttempts.incrementAndGet()
                saved
            }
        }
        awaitText("File saved")
        assertEquals(3, grantAttempts.get())
        assertEquals(1, destinationAttempts.get())
        assertEquals(fixture.checklistBody, saved.toString(Charsets.UTF_8.name()))

        compose.runOnIdle {
            model.save(fixture.checklist.id) {
                destinationAttempts.incrementAndGet()
                throw IOException("Document provider failed after being invoked")
            }
        }
        awaitText("Couldn’t save the file.")
        awaitFileAction("Save file")
        compose.onNodeWithText("Save file").assertIsEnabled()
        assertEquals(4, grantAttempts.get())
        assertEquals(2, destinationAttempts.get())
    }

    @Test
    fun chatResourcesPagesItsOwnCatalogAndReturnsThroughTheSharedPreview() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.pageSize = 2
        fixture.install()
        val firstPage = CountDownLatch(1)
        fixture.beforeCatalog = { firstPage.await() }
        app.responseGate.countDown()
        try {
            awaitText(fixture.sourceTitle)
            compose.onNodeWithText(fixture.sourceTitle).performClick()
            assertTrue(fixture.catalogScopes.isEmpty())
            compose.onNodeWithContentDescription("Chat actions").performClick()
            compose.onNodeWithText("Chat resources").performClick()
            compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
            compose.onNodeWithText(fixture.checklist.title).assertDoesNotExist()
        } finally {
            firstPage.countDown()
        }
        awaitText(fixture.slides.title)
        assertTrue(fixture.catalogScopes.contains(CHAT_PERSONAL to null))
        assertTrue(fixture.catalogScopes.contains(CHAT_PERSONAL to "2"))
        assertTrue(fixture.catalogScopes.all { it.first == CHAT_PERSONAL })
        compose.onNodeWithText(fixture.image.title).assertDoesNotExist()
        val row = compose.onNodeWithText(fixture.summary.title).assertHeightIsAtLeast(72.dp)
        val title = compose.onNodeWithText(fixture.summary.title, useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val style = layouts.single().layoutInput.style
        assertEquals(16.sp, style.fontSize)
        assertEquals(24.sp, style.lineHeight)
        assertEquals(FontWeight.Normal, style.fontWeight)
        assertEquals(
            68.dp,
            title.getUnclippedBoundsInRoot().left - row.getUnclippedBoundsInRoot().left,
        )
        row.performClick()
        awaitText("Preview only", partial = true)
        compose.onNodeWithText("Save file").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to chat resources").performClick()
        compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
        awaitText(fixture.slides.title)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("conversation").assertIsDisplayed()

        val previousPageRequests = fixture.catalogScopes.size
        val reopened = CountDownLatch(1)
        fixture.beforeCatalog = { reopened.await() }
        try {
            compose.onNodeWithContentDescription("Chat actions").performClick()
            compose.onNodeWithText("Chat resources").performClick()
            compose.onNodeWithText(fixture.slides.title).assertIsDisplayed()
        } finally {
            reopened.countDown()
        }
        waitUntilMainIdle(10_000) { fixture.catalogScopes.size > previousPageRequests }
        compose.onNodeWithText(fixture.slides.title).assertIsDisplayed()
    }

    @Test
    fun conversationCardOpensAnAuthorizedPreviewWithoutReadingTheCatalog() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture, imageDownloadAllowed = true)
            fixture.install()
            fixture.installInlineHistory()
            app.fixture.historyReply +=
                "\n\n[${fixture.checklist.title}](/artifacts/checklist1.md) " +
                    "[${fixture.image.title}](/artifacts/thumbnail1.png)"
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            compose.onNodeWithText(fixture.sourceTitle).performClick()
            awaitText(fixture.image.title)

            val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
            val summary = compose.onNode(hasText(fixture.summary.title) and button)
            val checklist = compose.onNode(hasText(fixture.checklist.title) and button)
            val image = compose.onNode(hasText(fixture.image.title) and button)
            val intro = compose.onNodeWithText("The release summary is ready.")
            val summaryBounds = summary.assertHeightIsAtLeast(60.dp).getUnclippedBoundsInRoot()
            val checklistBounds = checklist.getUnclippedBoundsInRoot()
            assertEquals(12.dp, summaryBounds.top - intro.getUnclippedBoundsInRoot().bottom)
            assertEquals(8.dp, checklistBounds.top - summaryBounds.bottom)
            assertEquals(8.dp, image.getUnclippedBoundsInRoot().top - checklistBounds.bottom)
            assertTrue(fixture.requestedReferences.isEmpty())
            summary.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            summary.assertIsFocused().performKeyInput { pressKey(Key.Enter) }

            awaitText("Preview only", partial = true)
            compose.onNodeWithTag("artifact_preview").assertIsDisplayed()
            compose.onNodeWithText("Save file").assertDoesNotExist()
            assertEquals(
                listOf("/api/artifact-references/artifacts2.md"),
                fixture.requestedReferences,
            )
            assertTrue(fixture.catalogScopes.isEmpty())
            compose.onNodeWithContentDescription("Back").performClick()
            awaitText(fixture.image.title)
            summary.assertIsFocused()

            image.performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_image_toolbar"), 10_000)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilExactlyOneExists(hasText(fixture.image.title) and isFocused(), 10_000)
            assertTrue(fixture.catalogScopes.isEmpty())
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun adjacentArtifactCardsUseEightDpThroughMarkdownListsAndEarlierReplies() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        fixture.installInlineHistory()
        val note = "Additional material for the handoff."
        val handoff = "Release handoff notes"
        val latest =
            app.fixture.historyReply +
                "\n\n- [${fixture.checklist.title}](/artifacts/checklist1.md)" +
                "\n- [${fixture.image.title}](/artifacts/thumbnail1.png)" +
                "\n- $note\n- [$handoff](/artifacts/part000001.md)"
        val earlier =
            "[${fixture.site.title}](https://fixture.okou.app/)" +
                "\n\n[${fixture.slides.title}](/artifacts/launchdeck.pptx)"
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    "input",
                    17,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Review the release files"}]}}""",
                ),
                historyEventWire(
                    "earlier-output",
                    19,
                    payload = """{"content":${JsonPrimitive(earlier)}}""",
                ),
                historyEventWire(
                    "output",
                    23,
                    payload = """{"content":${JsonPrimitive(latest)}}""",
                ),
                historyEventWire(type = "run.completed", payload = "null"),
            ),
        )
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(fixture.slides.title)

        val labels =
            listOf(
                fixture.summary.title,
                fixture.checklist.title,
                fixture.image.title,
                note,
                handoff,
                fixture.site.title,
                fixture.slides.title,
            )
        val bounds = labels.map { label ->
            compose.onNodeWithText(label).getUnclippedBoundsInRoot()
        }
        assertEquals(
            listOf(8.dp, 8.dp, 12.dp, 12.dp, 8.dp, 8.dp),
            bounds.zipWithNext { above, below -> below.top - above.bottom },
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun inlineArtifactPreviewReturnsToTheFindHit() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        fixture.installInlineHistory()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(fixture.summary.title)

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Find messages").performClick()
        val query = compose.onNodeWithTag("conversation_find_query")
        query.performTextReplacement("artifacts2.md")
        awaitText("No matching messages")
        query.performTextReplacement("launch summary")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        val cardLabel = hasText(fixture.summary.title) and hasClickAction()
        compose.onNode(cardLabel).performClick()
        val hit = hasTestTag("conversation_find_hit") and isFocused()
        compose.waitUntil(10_000) { compose.onAllNodes(hit).fetchSemanticsNodes().isNotEmpty() }
        val card = compose.onNode(cardLabel)
        card.assertIsDisplayed().performClick()

        awaitText("Preview only", partial = true)
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(10_000) {
            compose.onAllNodes(cardLabel and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
        card.assertIsDisplayed().assertIsFocused()

        compose.onNodeWithContentDescription("Back").performClick()
        query.assertTextContains("launch summary")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        assertTrue(fixture.catalogScopes.isEmpty())
    }

    @Test
    fun chatResourcesReturnsToTheReadingPositionAndFindQuery() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val target = "Find the launch checklist"
        val earlier = "Earlier reading marker 4"
        val history = app.fixture
        history.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        history.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            val after = url.queryParameter("sinceSeqId")?.toLong() ?: 0
            val rows =
                (1L..20L)
                    .filter { it > after }
                    .joinToString(",") { seq ->
                        val id =
                            if (seq == 20L) HISTORY_LAST_EVENT
                            else "aaaaaaaa-aaaa-4aaa-8aaa-${seq.toString().padStart(12, '0')}"
                        val text = if (seq == 20L) target else "Earlier reading marker $seq"
                        historyEventWire(
                            id,
                            seq,
                            url.pathSegments[2],
                            payload = """{"content":"$text"}""",
                            run = null,
                        )
                    }
            jsonResponse(
                """{"rows":[$rows],"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":20},"hasMore":false}""",
            )
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(target)
        val actions = compose.onNodeWithContentDescription("Chat actions")
        actions.performClick()
        val find = compose.onNodeWithText("Find messages")
        val resources = compose.onNodeWithText("Chat resources")
        assertTrue(find.getUnclippedBoundsInRoot().top < resources.getUnclippedBoundsInRoot().top)
        find.performClick()
        val query = compose.onNodeWithTag("conversation_find_query")
        query.performTextReplacement("launch checklist")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
        compose.onNodeWithText(target).performClick()
        val focusedHit = hasTestTag("conversation_find_hit") and isFocused()
        compose.waitUntil(10_000) {
            compose.onAllNodes(focusedHit).fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithTag("conversation").performScrollToNode(hasText(earlier))
        val marker = compose.onNodeWithText(earlier)
        val readingTop = marker.assertIsDisplayed().getUnclippedBoundsInRoot().top
        val jump = hasTestTag("conversation_jump")
        compose.waitUntil(10_000) { compose.onAllNodes(jump).fetchSemanticsNodes().isNotEmpty() }

        actions.performClick()
        resources.performClick()
        compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("chat_artifact_resources").assertDoesNotExist()
        compose.waitUntil(10_000) {
            compose.onAllNodes(jump or focusedHit).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(readingTop, marker.assertIsDisplayed().getUnclippedBoundsInRoot().top)

        compose.onNodeWithContentDescription("Back").performClick()
        query.assertTextContains("launch checklist")
        compose.waitUntilExactlyOneExists(hasFindMatchCount(1), 10_000)
    }

    @Test
    fun workspaceCatalogHandlesPickerCancellationAfterLeavingThePreview() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()

        cancelSaveAfterLeavingPreview(fixture.checklist.title, "Back to artifacts")
        assertTrue(fixture.requestedDownloads.isEmpty())
    }

    @Test
    fun chatResourcesHandlesPickerCancellationAfterLeavingThePreview() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Chat resources").performClick()

        cancelSaveAfterLeavingPreview(fixture.checklist.title, "Back to chat resources")
        assertTrue(fixture.requestedDownloads.isEmpty())
    }

    @Test
    fun workspaceSearchKeepsArtifactScopeThroughPreviewAndSourceBack() {
        val fixture =
            ArtifactApiFixture(app.fixture).apply {
                pageSize = 1
                install()
            }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithContentDescription("Search workspace").performClick()
        val scope = compose.onNodeWithTag("search_type_Artifacts")
        val query = compose.onNodeWithTag("chat_search_query")
        query.performTextReplacement("Product launch")
        scope.performClick()
        awaitText(fixture.site.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        compose.onNodeWithTag("artifact_preview").assertIsDisplayed()
        awaitSource()
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitSource()
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        query.assertTextContains("Product launch")
        scope.assertIsSelected()
        compose.onNodeWithText(fixture.summary.title).assertIsDisplayed()
        assertTrue(fixture.catalogQueries.all { it.second == "Product launch" })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactPreviewRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun signedFile401LeavesTheWorkspaceOpenAndCanonicalCatalog401RetiresIt() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val rejectCatalog = AtomicBoolean()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/artifact-bytes/summary" -> MockResponse().setResponseCode(401)
                "/api/artifacts/catalog" ->
                    if (rejectCatalog.get()) MockResponse().setResponseCode(401)
                    else respond(request)
                else -> respond(request)
            }
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
        val original = ready
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        waitUntilMainIdle(10_000) {
            original.artifacts.observePreview(fixture.summary.id).value?.problem ==
                ArtifactProblem.Unavailable
        }
        assertSame(original, session.uiState.value.ready)

        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        rejectCatalog.set(true)
        selectArtifactFilter("Files")
        waitUntilMainIdle(10_000) { session.uiState.value.stage == SessionStage.Unavailable }
        assertNull(session.uiState.value.ready)
    }

    @Test
    fun uncachedDocumentKeepsTheSharedDelayBeforeShowingItsPlaceholder() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val releaseDocument = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                check(releaseDocument.await(10, TimeUnit.SECONDS))
            }
            respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText(fixture.summary.title).performClick()
            val placeholder = compose.onNodeWithTag("artifact_preview_loading")
            compose.mainClock.advanceTimeBy(160)
            placeholder.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(160)
            placeholder.assertIsDisplayed()
        } finally {
            releaseDocument.countDown()
            compose.mainClock.autoAdvance = true
        }
        awaitText("Positioning: help teams move ongoing work forward", partial = true)
        compose.onNodeWithTag("artifact_preview_loading").assertDoesNotExist()
        assertTrue(fixture.requestedReferences.isNotEmpty())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unreadableImageShowsAPreviewFailureAndKeepsAuthorizedSave() {
        val fixture =
            ArtifactApiFixture(
                app.fixture,
                imageBody = "Invalid raster".encodeToByteArray(),
                imageDownloadAllowed = true,
            )
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.image.title)
        compose.onNodeWithText(fixture.image.title).performClick()
        awaitText("Couldn’t load image")
        compose.onNodeWithContentDescription("Image actions").performClick()
        compose.onNodeWithText("Save image").assertIsEnabled()
        val frame = compose.onNodeWithTag("artifact_preview_surface").getUnclippedBoundsInRoot()
        val status = compose.onNodeWithText("Couldn’t load image").getUnclippedBoundsInRoot()
        assertTrue(status.top >= frame.top && status.bottom <= frame.bottom)
    }

    @Test
    fun imagePreviewReservesItsFrameBeforeShowingLoadingAndAccessLoss() {
        val fixture =
            ArtifactApiFixture(app.fixture, imageDownloadAllowed = true).apply {
                imageThumbnailUrl = null
            }
        val originalRequested = CountDownLatch(1)
        val releaseImage = CountDownLatch(1)
        fixture.imageResponse = {
            originalRequested.countDown()
            check(releaseImage.await(10, TimeUnit.SECONDS))
            MockResponse().setResponseCode(403)
        }
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.image.title)

        val surface = compose.onNodeWithTag("artifact_preview_surface")
        val loading = compose.onNodeWithContentDescription("Loading image…")
        val toolbar = compose.onNodeWithTag("artifact_image_toolbar")
        compose.mainClock.autoAdvance = false
        val pendingFrame =
            try {
                compose.onNodeWithText(fixture.image.title).performClick()
                compose.mainClock.advanceTimeBy(160)
                val pending = surface.assertIsDisplayed().getUnclippedBoundsInRoot()
                loading.assertDoesNotExist()
                assertEquals(64.dp, toolbar.getUnclippedBoundsInRoot().height)
                assertEquals(
                    toolbar.getUnclippedBoundsInRoot().bottom.value,
                    pending.top.value,
                    0.5f,
                )

                // The read mark precedes the bytes request. Let Compose observe it before
                // advancing the loading delay, then render the frame after the delay.
                waitUntilMainIdle("original image request", 5_000) { originalRequested.count == 0L }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis)
                compose.mainClock.advanceTimeByFrame()
                loading.assertIsDisplayed()
                compose.onNodeWithText("Loading image…").assertDoesNotExist()
                val loadingFrame = surface.getUnclippedBoundsInRoot()
                val skeleton = loading.getUnclippedBoundsInRoot()
                assertEquals(260.dp, skeleton.width)
                assertEquals(195.dp, skeleton.height)
                assertEquals(
                    loadingFrame.left.value + loadingFrame.right.value,
                    skeleton.left.value + skeleton.right.value,
                    1f,
                )
                assertEquals(
                    pending.top.value + pending.bottom.value,
                    skeleton.top.value + skeleton.bottom.value,
                    1f,
                )
                assertEquals(pending.height, loadingFrame.height)
                assertEquals(pending.width.value, loadingFrame.width.value, 1f)
                assertEquals(
                    pending.left.value + pending.right.value,
                    loadingFrame.left.value + loadingFrame.right.value,
                    1f,
                )
                compose.mainClock.autoAdvance = true
                compose.waitUntilExactlyOneExists(hasContentDescription("Image actions"), 10_000)
                assertToolbarButtonSize("Back to artifacts")
                assertToolbarButtonSize("Image actions")
                compose.onNodeWithContentDescription("Image actions").performClick()
                compose.onNodeWithText("Save image").assertIsEnabled()
                loadingFrame
            } finally {
                releaseImage.countDown()
                compose.mainClock.autoAdvance = true
            }
        awaitText("Image unavailable")
        assertEquals(pendingFrame, surface.getUnclippedBoundsInRoot())
        loading.assertDoesNotExist()
        compose.onNodeWithText("Save image").assertDoesNotExist()
        compose.onNodeWithContentDescription("Image actions").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideImageKeepsItsZoomWhenExpandedAndCollapsed() {
        val fixture = ArtifactApiFixture(app.fixture, imageDownloadAllowed = true)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.image.title)
        compose.onNodeWithText(fixture.image.title).performClick()
        // Exercise the wide-layout controls after the original has replaced the list thumbnail.
        compose.waitUntil(8_000) {
            compose.runOnIdle {
                (artifactModel.observePreview(fixture.image.id).value?.content
                        as? ArtifactContent.OriginalImage)
                    ?.fallback != null
            }
        }
        val image = awaitZoomableImage(fixture.image.title)

        val viewport = compose.onNodeWithTag("artifact_preview_surface")
        val pane = viewport.getUnclippedBoundsInRoot()
        val paneWidth = pane.width
        val toolbar = compose.onNodeWithTag("artifact_image_toolbar").getUnclippedBoundsInRoot()
        val back = compose.onNodeWithContentDescription("Back to artifacts").fetchSemanticsNode()
        assertEquals(
            12.dp,
            with(compose.density) { back.touchBoundsInRoot.left.toDp() } - pane.left,
        )
        assertEquals(64.dp, toolbar.height)
        assertToolbarButtonSize("Back to artifacts")
        val heading =
            compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Artifacts")
        val headingBounds = heading.getUnclippedBoundsInRoot()
        assertEquals(
            ((pane.left + pane.right) / 2).value,
            ((headingBounds.left + headingBounds.right) / 2).value,
            1f,
        )
        val layouts = mutableListOf<TextLayoutResult>()
        heading.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val headingLayout = layouts.single().layoutInput
        assertEquals(14.sp, headingLayout.style.fontSize)
        assertEquals(20.sp, headingLayout.style.lineHeight)
        assertEquals(FontWeight.Medium, headingLayout.style.fontWeight)
        assertEquals(1, headingLayout.maxLines)
        assertEquals(TextOverflow.Ellipsis, headingLayout.overflow)
        val expand = compose.onNodeWithContentDescription("Expand image viewer")
        val menu = compose.onNodeWithContentDescription("Image actions")
        compose.waitUntilExactlyOneExists(hasContentDescription("Image actions"), 10_000)
        assertToolbarButtonSize("Expand image viewer")
        val expandTouch = expand.fetchSemanticsNode().touchBoundsInRoot
        val menuTouch = menu.fetchSemanticsNode().touchBoundsInRoot
        val touchGap = with(compose.density) { (menuTouch.left - expandTouch.right).toDp() }
        assertEquals(4.dp, touchGap)
        fun actions() = image.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        fun scale() = image.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertEquals("Fitted to screen", scale())
        assertTrue(actions().none { it.label.startsWith("Pan ") })
        val zoom = actions().single { it.label == "Zoom in" }
        compose.runOnIdle { assertTrue(zoom.action()) }
        compose.waitUntil(5_000) { actions().any { it.label == "Fit image" } }
        compose.waitUntil(5_000) { actions().any { it.label == "Pan right" } }
        assertTrue(scale().endsWith("%"))

        expand.performClick()
        assertTrue(viewport.getUnclippedBoundsInRoot().width > paneWidth)
        assertTrue(actions().any { it.label == "Fit image" })
        compose.onNodeWithContentDescription("Collapse image viewer").performClick()
        assertEquals(paneWidth, viewport.getUnclippedBoundsInRoot().width)
        assertTrue(actions().any { it.label == "Fit image" })
        image.performKeyInput { pressKey(Key.Zero) }
        compose.waitUntil(5_000) { actions().none { it.label == "Fit image" } }
        assertEquals("Fitted to screen", scale())
        image.performTouchInput { doubleClick() }
        compose.waitUntil(5_000) { actions().any { it.label == "Fit image" } }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun decodedOriginalKeepsZoomAndUsesTheFullViewportUntilFit() {
        val fixture = ArtifactApiFixture(app.fixture, imageDownloadAllowed = true)
        val original = Bitmap.createBitmap(512, 256, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream()
        try {
            original.eraseColor(Color.rgb(20, 70, 220))
            assertTrue(original.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        } finally {
            original.recycle()
        }
        val releaseOriginal = CountDownLatch(1)
        fixture.imageResponse = {
            releaseOriginal.await()
            MockResponse().setBody(Buffer().write(bytes.toByteArray()))
        }
        fixture.install()
        try {
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.image.title)
            compose.onNodeWithText(fixture.image.title).performClick()
            val image = awaitZoomableImage(fixture.image.title)
            fun actions() = image.fetchSemanticsNode().config[SemanticsActions.CustomActions]
            fun blueAt(x: (Int) -> Int): Boolean {
                val frame = image.captureToImage()
                val pixel = frame.toPixelMap()[x(frame.width), frame.height / 2]
                return pixel.blue > 0.75f && pixel.red < 0.2f
            }
            assertTrue(!blueAt { it / 2 })
            image.performTouchInput { doubleClick() }
            compose.waitUntil(5_000) { actions().any { it.label == "Fit image" } }
            releaseOriginal.countDown()

            compose.waitUntil(10_000) {
                actions().any { it.label == "Fit image" } && blueAt { 2 }
            }
            image.performKeyInput { pressKey(Key.Zero) }
            compose.waitUntil(5_000) { actions().none { it.label == "Fit image" } }
            assertTrue(blueAt { 2 })
            assertTrue(fixture.requestedDownloads.isEmpty())
        } finally {
            releaseOriginal.countDown()
        }
    }

    private fun awaitZoomableImage(title: String): SemanticsNodeInteraction {
        val zoomIn =
            SemanticsMatcher("zoom is ready") { node ->
                node.config.contains(SemanticsActions.CustomActions) &&
                    node.config[SemanticsActions.CustomActions].any { it.label == "Zoom in" }
            }
        val image = hasTestTag("artifact_image_transform") and hasContentDescription(title)
        compose.waitUntilExactlyOneExists(image and zoomIn, 10_000)
        return compose.onNode(image)
    }

    @Test
    fun missingOriginalKeepsAnAuthorizedThumbnailAndRemovesOriginalActions() {
        val cover = InlineImageFixture(app.fixture)
        cover.install(earlier = false)
        val fixture =
            ArtifactApiFixture(
                app.fixture,
                imageDownloadAllowed = true,
                imageThumbnailUrl =
                    app.fixture.server.url("/artifacts/${cover.readyReference}").toString(),
            )
        val releaseOriginal = CountDownLatch(1)
        val authorityRead = CountDownLatch(1)
        val releaseAuthority = CountDownLatch(1)
        val originalMissing = AtomicBoolean()
        fixture.imageResponse = {
            releaseOriginal.await()
            originalMissing.set(true)
            MockResponse().setResponseCode(404)
        }
        fixture.install()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (
                request.requestUrl?.encodedPath == "/api/artifacts/catalog/${fixture.image.id}" &&
                    originalMissing.get()
            ) {
                authorityRead.countDown()
                releaseAuthority.await()
            }
            respond(request)
        }
        try {
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.image.title)
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    val item =
                        artifactModel.observeCatalog(ArtifactQuery()).value.page?.items?.find {
                            it.id == fixture.image.id
                        }
                    item?.thumbnail?.let { artifactModel.cachedThumbnail(it, item) } != null
                }
            }
            compose.onNodeWithText(fixture.image.title).performClick()
            val actions = compose.onNodeWithContentDescription("Image actions")
            compose.waitUntilExactlyOneExists(hasContentDescription("Image actions"), 10_000)
            val thumbnail =
                hasTestTag("artifact_image_transform") and
                    hasContentDescription(fixture.image.title)
            compose.waitUntilExactlyOneExists(thumbnail, 10_000)

            releaseOriginal.countDown()
            compose.waitUntilDoesNotExist(hasContentDescription("Image actions"), 10_000)
            waitUntilMainIdle(10_000) { authorityRead.count == 0L }
            compose.onNode(thumbnail).assertIsDisplayed()
            releaseAuthority.countDown()
            awaitText("Original image unavailable")
            compose.onNodeWithContentDescription(fixture.image.title).assertIsDisplayed()
            actions.assertDoesNotExist()
            compose.onNodeWithText("Image unavailable").assertDoesNotExist()
            assertEquals(listOf(cover.readyReference), cover.originals.toList())
            assertTrue(cover.thumbnails.isEmpty())
            assertTrue(fixture.requestedDownloads.isEmpty())
        } finally {
            releaseOriginal.countDown()
            releaseAuthority.countDown()
        }
    }

    @Test
    fun showsIndependentThumbnailBeforeOriginalGrantAndAfterReauthorization() {
        val fixture = ArtifactApiFixture(app.fixture, imageDownloadAllowed = true)
        fixture.install()
        val requestedGrant = CountDownLatch(1)
        val releaseGrant = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifact-references/thumbnail1.png") {
                requestedGrant.countDown()
                check(releaseGrant.await(10, TimeUnit.SECONDS))
                jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Artifact unavailable"}}""")
                    .setResponseCode(404)
            } else respond(request)
        }

        try {
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.image.title)
            compose.onNodeWithText(fixture.image.title).performClick()
            compose.onNodeWithTag("artifact_image_toolbar").assertIsDisplayed()
            compose.waitUntil(5_000) { compose.runOnIdle { requestedGrant.count == 0L } }
            val thumbnail =
                hasTestTag("artifact_image_transform") and
                    hasContentDescription(fixture.image.title)
            compose.waitUntilExactlyOneExists(thumbnail, 5_000)
            compose.onNode(thumbnail).assertIsDisplayed()
            compose.onNodeWithContentDescription("Loading image…").assertDoesNotExist()
            compose.onNodeWithContentDescription("Image actions").assertDoesNotExist()
        } finally {
            releaseGrant.countDown()
        }
        awaitText("Original image unavailable")
        compose.onNodeWithContentDescription(fixture.image.title).assertIsDisplayed()
        compose.onNodeWithContentDescription("Image actions").assertDoesNotExist()
    }

    @Test
    fun openingAnImageFromSearchReadsAnOriginalUsedAsItsOwnThumbnailOnce() {
        val fixture =
            ArtifactApiFixture(
                app.fixture,
                imageDownloadAllowed = true,
                imageThumbnailUrl = "/artifacts/thumbnail1.png",
            )
        fixture.install()
        val imageReads = AtomicInteger()
        val release = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/image-preview") {
                imageReads.incrementAndGet()
                check(release.await(10, TimeUnit.SECONDS))
            }
            respond(request)
        }

        try {
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            compose.onNodeWithContentDescription("Search workspace").performClick()
            compose.onNodeWithTag("chat_search_query").performTextReplacement("avatar")
            compose.onNodeWithTag("search_type_Artifacts").performClick()
            val row = hasText(fixture.image.title) and hasClickAction()
            compose.waitUntilExactlyOneExists(row, 10_000)
            compose.waitUntil(10_000) { imageReads.get() == 1 }
            compose.onNode(row).performClick()
            compose.waitUntilExactlyOneExists(hasContentDescription("Loading image…"), 10_000)
            release.countDown()
            compose.waitUntilExactlyOneExists(hasContentDescription(fixture.image.title), 10_000)
            assertEquals(1, imageReads.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun mediaStartsOnlyAfterPlayAndKeepsItsFrameWhenPlaybackFails() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val server = app.fixture.server
        val initialUrl = server.url("/artifact-bytes/video?grant=1").toString()
        val refreshedUrl = server.url("/artifact-bytes/video?grant=2").toString()
        val grant = AtomicReference(initialUrl)
        val video = openVideoPreview(installVideoGrantFixture(grant::get))

        val surface = compose.onNodeWithTag("artifact_preview_surface")
        val frame = surface.getUnclippedBoundsInRoot()
        assertTrue(frame.height > 200.dp)
        assertNull(players.current)
        assertToolbarButtonSize("Play")
        compose.onNodeWithContentDescription("Play").performClick()
        val player = compose.runOnIdle {
            checkNotNull(players.current).also {
                assertEquals(initialUrl, it.currentUriString)
                assertTrue(it.isPlaying)
            }
        }
        assertEquals(frame, surface.getUnclippedBoundsInRoot())

        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertTrue(compose.runOnUiThread { !player.isPlaying })
        grant.set(refreshedUrl)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertTrue(compose.runOnIdle { !player.isPlaying })

        // A refresh can clear a failure reported against the previous grant.
        compose.waitUntil("player loaded the refreshed video grant", 10_000) {
            compose.runOnIdle { players.current?.currentUriString == refreshedUrl }
        }
        compose.runOnIdle {
            val current = checkNotNull(players.current)
            assertEquals(refreshedUrl, current.currentUriString)
            assertTrue(!current.isPlaying && !current.playWhenReady)
            current.emitGenericError()
        }
        awaitText("Couldn’t load preview")
        assertEquals(frame, surface.getUnclippedBoundsInRoot())
        assertNull(compose.runOnIdle { players.current })
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        compose.onNodeWithText(video.title).assertIsDisplayed()
        assertArtifactFilterSelected("Files")
    }

    @Test
    fun failedVideoShowsOneStatusWhenTheGrantRefreshAlsoFails() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val api = app.fixture
        val fixture = ArtifactApiFixture(api, includeVideo = true).apply { install() }
        val failRefresh = AtomicBoolean()
        val respond = api.commandResponse
        api.commandResponse = { request ->
            if (
                failRefresh.get() &&
                    request.requestUrl?.encodedPath == "/api/artifacts/catalog/${fixture.video.id}"
            )
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            else respond(request)
        }
        openVideoPreview(fixture)
        compose.onNodeWithContentDescription("Play").performClick()
        compose.runOnIdle { checkNotNull(players.current).emitGenericError() }
        val failure = "Couldn’t load preview"
        awaitText(failure)

        failRefresh.set(true)
        resumeArtifactRoute()
        awaitPreviewRefreshFailure(fixture.video.id)

        compose.onNodeWithText(failure).assertIsDisplayed()
    }

    @Test
    fun mediaDoesNotStartWhenThePlayFrameArrivesAfterPause() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        openVideoPreview()
        val scenario = compose.activityRule.scenario
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Play").performClick()
            assertNull(players.current)
            scenario.moveToState(Lifecycle.State.STARTED)
            compose.mainClock.advanceTimeByFrame()
            val player = compose.runOnUiThread {
                checkNotNull(players.current).also {
                    assertTrue(!it.isPlaying && !it.playWhenReady)
                }
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.runOnIdle { assertTrue(!player.isPlaying && !player.playWhenReady) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun refreshingTheVideoGrantKeepsItsPositionAndDoesNotStartPlayback() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val server = app.fixture.server
        val grant = AtomicInteger(1)
        val fixture = installVideoGrantFixture {
            server.url("/artifact-bytes/video?grant=${grant.get()}").toString()
        }
        openVideoPreview(fixture)
        compose.onNodeWithContentDescription("Play").performClick()
        val position = 1_500L
        compose.runOnIdle { checkNotNull(players.current).seekTo(position) }

        grant.set(2)
        resumeArtifactRoute()
        val refreshedUrl = server.url("/artifact-bytes/video?grant=2").toString()
        compose.waitUntil(10_000) {
            compose.runOnIdle { players.current?.currentUriString == refreshedUrl }
        }
        compose.runOnIdle {
            val player = checkNotNull(players.current)
            assertEquals(position, player.currentPosition)
            assertTrue(!player.isPlaying && !player.playWhenReady)
        }
    }

    @Test
    fun failedVideoRecoversAfterSuccessfulRefreshWithTheSameUrl() {
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val url = app.fixture.server.url("/artifact-bytes/video").toString()
        val grants = AtomicInteger()
        val releaseGrant = CountDownLatch(1)
        val fixture = installVideoGrantFixture {
            if (grants.incrementAndGet() == 2) check(releaseGrant.await(10, TimeUnit.SECONDS))
            url
        }
        try {
            openVideoPreview(fixture)
            val surface = compose.onNodeWithTag("artifact_preview_surface")
            val frame = surface.getUnclippedBoundsInRoot()
            compose.onNodeWithContentDescription("Play").performClick()
            compose.runOnIdle {
                val player = checkNotNull(players.current)
                assertEquals(url, player.currentUriString)
                player.emitGenericError()
            }
            val failure = "Couldn’t load preview"
            awaitText(failure)
            assertEquals(1, grants.get())

            resumeArtifactRoute()
            waitUntilMainIdle(10_000) { grants.get() == 2 }
            compose.onNodeWithText(failure).assertIsDisplayed()
            assertNull(compose.runOnIdle { players.current })

            releaseGrant.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle { players.current?.currentUriString == url }
            }
            val recovered = compose.runOnIdle {
                val player = checkNotNull(players.current)
                assertTrue(!player.isPlaying && !player.playWhenReady)
                player.seekTo(1_500L)
                player
            }
            compose.onNodeWithText(failure).assertDoesNotExist()
            assertEquals(frame, surface.getUnclippedBoundsInRoot())

            val preview = artifactModel.observePreview(fixture.video.id)
            val content = preview.value?.content
            resumeArtifactRoute()
            waitUntilMainIdle(10_000) {
                grants.get() == 3 && preview.value?.content !== content
            }
            compose.runOnIdle {
                assertTrue(players.current === recovered)
                assertEquals(1_500L, recovered.currentPosition)
                assertTrue(!recovered.isPlaying && !recovered.playWhenReady)
            }
        } finally {
            releaseGrant.countDown()
        }
    }

    private fun installVideoGrantFixture(grantUrl: () -> String): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        val respond = app.fixture.commandResponse
        val reference = "walk000001.mp4"
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.video.id}" -> {
                    val response = respond(request)
                    val body = JSONObject(checkNotNull(response?.getBody()).readUtf8())
                    body.getJSONObject("file").put("url", "/artifacts/$reference")
                    jsonResponse(body.toString())
                }
                "/api/artifact-references/$reference" -> {
                    val url = grantUrl()
                    jsonResponse(
                        """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"walkthrough.mp4","contentType":"video/mp4","downloadAllowed":true,"target":{"kind":"file","id":"${fixture.video.id}"}}""",
                    )
                }
                else -> respond(request)
            }
        }
        return fixture
    }

    private fun openVideoPreview(
        fixture: ArtifactApiFixture =
            ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() },
    ): ArtifactApiFixture.Item {
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Files")
        awaitText(fixture.video.title)
        compose.onNodeWithText(fixture.video.title).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 10_000)
        return fixture.video
    }

    @Test
    fun sentAudioWithAGenericMimeTypeUsesTheAudioTitleAndPlayer() {
        val api = app.fixture
        val fixture = ArtifactApiFixture(api).apply { install() }
        val attachment = "launch-recording"
        val filename = "Release recording.mp3"
        api.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 17,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"file","fileId":"$attachment","filenameSnapshot":"$filename","contentType":"application/octet-stream"}]}}""",
                ),
                historyEventWire(type = "run.completed", payload = "null"),
            ),
        )
        val playback = api.server.url("/artifact-bytes/recording.mp3")
        val respond = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/web/file-url") {
                assertEquals(attachment, request.requestUrl?.queryParameter("file_id"))
                jsonResponse(
                    """{"url":"$playback","downloadUrl":"$playback","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}""",
                )
            } else respond(request)
        }

        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(filename)
        compose.onNodeWithText(filename).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_audio_player"), 10_000)
        compose.onNodeWithText("Audio").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cachedDocumentAndImageStayReadableWhileTheirRefreshIsPending() {
        // Viewing a thumbnail alone does not populate the decoded preview cache.
        val fixture = ArtifactApiFixture(app.fixture).apply { imageThumbnailUrl = null }
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        val backToCatalog = compose.onNodeWithContentDescription("Back to artifacts")

        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        val documentText = "Positioning: help teams move ongoing work forward"
        awaitText(documentText, partial = true)
        backToCatalog.performClick()

        awaitText(fixture.image.title)
        compose.onNodeWithText(fixture.image.title).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription(fixture.image.title), 10_000)
        backToCatalog.performClick()

        val release = CountDownLatch(1)
        val imageRefresh = CountDownLatch(1)
        val documentRefresh = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val refresh =
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/${fixture.image.id}" -> imageRefresh
                    "/api/artifacts/catalog/${fixture.summary.id}" -> documentRefresh
                    else -> null
                }
            if (refresh != null) {
                refresh.countDown()
                release.await()
            }
            respond(request)
        }
        try {
            compose.onNodeWithText(fixture.image.title).performClick()
            waitUntilMainIdle("image refresh requested", 10_000) { imageRefresh.count == 0L }
            compose.onNodeWithContentDescription(fixture.image.title).assertIsDisplayed()
            backToCatalog.performClick()

            compose.onNodeWithText(fixture.summary.title).performClick()
            waitUntilMainIdle("document refresh requested", 10_000) { documentRefresh.count == 0L }
            compose.onNodeWithText(documentText, substring = true).assertIsDisplayed()
        } finally {
            release.countDown()
        }
    }

    @Test
    fun exhaustedPreviewRetriesKeepTheCachedDocumentAndShowTheFailure() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()

        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        awaitText(body, partial = true)
        val surface = compose.onNodeWithTag("artifact_preview_surface")
        val originalBounds = surface.getUnclippedBoundsInRoot()
        val failures = CopyOnWriteArrayList<Long>()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                failures.add(SystemClock.uptimeMillis())
                MockResponse().setResponseCode(503)
            } else respond(request)
        }
        resumeArtifactRoute()
        compose.waitForRetryError("Couldn’t load preview")

        compose.onNodeWithText(body, substring = true).assertIsDisplayed()
        compose.onNodeWithTag("artifact_source_conversation").assertIsEnabled()
        assertEquals(originalBounds, surface.getUnclippedBoundsInRoot())
        assertEquals(3, failures.size)
        assertTrue(failures.zipWithNext().all { (first, next) -> next - first >= 3_000 })
        shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.SECONDS)
        assertEquals(3, failures.size)

        val rejectedReferences = AtomicInteger()
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md") {
                rejectedReferences.incrementAndGet()
                MockResponse().setResponseCode(403)
            } else respond(request)
        }
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitText("You don’t have access to this artifact")
        compose.onNodeWithText(body, substring = true).assertDoesNotExist()
        compose.onNodeWithTag("artifact_source_conversation").assertIsEnabled()
        assertEquals(1, rejectedReferences.get())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactPresentationRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun presentationRefreshShowsFeedbackOnlyWhileTheDocumentIsUsable() {
        val api = app.fixture
        val fixture = ArtifactApiFixture(api).apply { install() }
        val failRefresh = AtomicBoolean()
        val respond = api.commandResponse
        api.commandResponse = { request ->
            if (
                failRefresh.get() &&
                    request.requestUrl?.encodedPath == "/api/artifacts/catalog/${fixture.slides.id}"
            )
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            else respond(request)
        }
        openPresentation(fixture)
        val view = checkNotNull(websiteView())
        val address = checkNotNull(loadedWebsiteUrl())
        compose.runOnIdle { view.webViewClient.onPageCommitVisible(view, address) }
        failRefresh.set(true)
        resumeArtifactRoute()
        awaitPreviewRefreshFailure(fixture.slides.id)

        val refresh = "Couldn’t load preview"
        compose.onNodeWithText(refresh).assertIsDisplayed()
        assertTrue(websiteView() === view)

        failWebsiteDocument(view, 404)
        awaitText("Source unavailable")
        compose.onNodeWithText(refresh).assertDoesNotExist()
    }

    @Test
    fun missingPresentationGrantKeepsTheFrameAndSourceAcrossForegrounding() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/host/sites/fixture/preview") {
                MockResponse().setResponseCode(404)
            } else respond(request)
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Presentations")
        awaitText(fixture.slides.title)
        compose.onNodeWithText(fixture.slides.title).performClick()
        awaitText("Source unavailable")
        val frame = compose.onNodeWithTag("artifact_preview_surface")
        val frameBounds = frame.getUnclippedBoundsInRoot()
        openArtifactActions()
        compose.onNodeWithText("View source conversation").assertIsEnabled()
        closeArtifactActions()

        resumeArtifactRoute()
        awaitText("Source unavailable")
        compose.onNodeWithText("Couldn’t load preview").assertDoesNotExist()
        openArtifactActions()
        compose.onNodeWithText("View source conversation").assertIsEnabled()
        closeArtifactActions()
        assertEquals(frameBounds, frame.getUnclippedBoundsInRoot())
    }

    @Test
    fun missingPresentationDocumentRecoversWhenForegroundRefreshReturnsTheSameUrl() {
        val api = app.fixture
        val fixture = ArtifactApiFixture(api)
        fixture.install()
        val document = api.server.url("/artifact-bytes/site").toString()
        val grants = AtomicInteger()
        val releaseRefresh = CountDownLatch(1)
        val respond = api.commandResponse
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/host/sites/fixture/preview") {
                if (grants.incrementAndGet() > 1) check(releaseRefresh.await(10, TimeUnit.SECONDS))
                jsonResponse("""{"url":"$document","expiresAt":null}""")
            } else respond(request)
        }
        try {
            openPresentation(fixture)
            val view = checkNotNull(websiteView())
            assertEquals(document, loadedWebsiteUrl())
            val frame = compose.onNodeWithTag("artifact_preview_surface")
            val frameBounds = frame.getUnclippedBoundsInRoot()
            failWebsiteDocument(view, 404)
            awaitText("Source unavailable")
            compose.mainClock.advanceTimeBy(6_000)
            assertNull(websiteView())
            assertEquals(1, grants.get())
            openArtifactActions()
            compose.onNodeWithText("Open in browser").assertIsEnabled()
            closeArtifactActions()

            resumeArtifactRoute()
            waitUntilMainIdle(10_000) { grants.get() == 2 }
            compose.onNodeWithText("Source unavailable").assertIsDisplayed()
            assertNull(websiteView())

            releaseRefresh.countDown()
            compose.waitUntil(10_000) { loadedWebsiteUrl() == document }
            compose.onNodeWithText("Source unavailable").assertDoesNotExist()
            openArtifactActions()
            compose.onNodeWithText("Open in browser").assertIsEnabled()
            closeArtifactActions()
            assertEquals(frameBounds, frame.getUnclippedBoundsInRoot())

            val recovered = checkNotNull(websiteView())
            compose.runOnIdle {
                recovered.webViewClient.onPageCommitVisible(recovered, document)
                recovered.webViewClient.onPageFinished(recovered, document)
                recovered.scrollTo(0, 48)
            }
            val preview = artifactModel.observePreview(fixture.slides.id)
            val content = preview.value?.content
            resumeArtifactRoute()
            waitUntilMainIdle(10_000) {
                grants.get() == 3 && preview.value?.content !== content
            }
            assertTrue(websiteView() === recovered)
            compose.runOnIdle { assertEquals(48, recovered.scrollY) }
        } finally {
            releaseRefresh.countDown()
        }
    }

    @Test
    fun presentationDocumentDenialKeepsTheFrameAndSourceAction() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        openPresentation(fixture)
        val view = checkNotNull(websiteView())
        val frame = compose.onNodeWithTag("artifact_preview_surface")
        val frameBounds = frame.getUnclippedBoundsInRoot()
        failWebsiteDocument(view, 403)
        awaitText("You don’t have access to this artifact")
        assertNull(websiteView())

        openArtifactActions()
        compose.onNodeWithText("View source conversation").assertIsEnabled()
        closeArtifactActions()
        assertEquals(frameBounds, frame.getUnclippedBoundsInRoot())
    }

    @Test
    fun presentationGrantAndInitialDocumentShareTheRetryBudget() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val grantAttempts = AtomicInteger()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (
                request.requestUrl?.encodedPath == "/api/host/sites/fixture/preview" &&
                    grantAttempts.incrementAndGet() == 1
            ) {
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            } else respond(request)
        }
        openPresentation(fixture)
        val first = checkNotNull(websiteView())
        val frame = compose.onNodeWithTag("artifact_preview_surface")
        val originalBounds = frame.getUnclippedBoundsInRoot()
        compose.mainClock.autoAdvance = false
        val retry =
            try {
                failWebsiteDocument(first, retryAfter = "1")
                compose.mainClock.advanceTimeBy(750)
                val waiting = websiteView()
                assertTrue(waiting == null || waiting === first)
                compose.mainClock.advanceTimeUntil(1_250) {
                    websiteView()?.let { it !== first } == true
                }
                checkNotNull(websiteView())
            } finally {
                compose.mainClock.autoAdvance = true
            }
        assertEquals(fixture.requestedSiteGrants.single(), loadedWebsiteUrl())
        assertEquals(originalBounds, frame.getUnclippedBoundsInRoot())

        failWebsiteDocument(retry)
        awaitText("Couldn’t load preview")
        compose.mainClock.advanceTimeBy(6_000)
        assertNull(websiteView())
        assertEquals(2, grantAttempts.get())
        assertEquals(originalBounds, frame.getUnclippedBoundsInRoot())
        openArtifactActions()
        compose.onNodeWithText("View source conversation").assertIsEnabled()
        compose.onNodeWithText("Open in browser").assertIsEnabled()
        closeArtifactActions()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun presentationFrameStaysBlankWhenAnEarlyGrantIsStillLoadingItsDocument() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.slides.title)

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText(fixture.slides.title).performClick()
            compose.mainClock.advanceTimeByFrame()
            waitUntilMainIdle(10_000) {
                artifactModel.observePreview(fixture.slides.id).value?.content is
                    ArtifactContent.HostedPresentation
            }
            compose.mainClock.advanceTimeByFrame()
            checkNotNull(websiteView())

            val loading = compose.onNodeWithTag("artifact_preview_loading")
            loading.assertDoesNotExist()
            val preview = compose.onNodeWithTag("artifact_preview")
            val frame = compose.onNodeWithTag("artifact_preview_surface").getUnclippedBoundsInRoot()
            val viewport = preview.getUnclippedBoundsInRoot()
            assertEquals(viewport.left, frame.left)
            assertEquals(viewport.right, frame.right)
            assertEquals(viewport.bottom, frame.bottom)
            val theme = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            val (centerX, centerY) =
                with(compose.density) {
                    ((frame.left + frame.right) / 2 - viewport.left).roundToPx() to
                        ((frame.top + frame.bottom) / 2 - viewport.top).roundToPx()
                }
            val pixels = preview.captureToImage().toPixelMap()
            assertEquals(theme.surface, pixels[centerX, centerY])

            compose.mainClock.advanceTimeBy(280)
            loading.assertIsDisplayed()
            val skeletonBounds = loading.getUnclippedBoundsInRoot()
            val (skeletonX, skeletonY) =
                with(compose.density) {
                    ((skeletonBounds.left + skeletonBounds.right) / 2 - viewport.left)
                        .roundToPx() to
                        ((skeletonBounds.top + skeletonBounds.bottom) / 2 - viewport.top)
                            .roundToPx()
                }
            assertEquals(
                theme.surfaceContainerHigh,
                preview.captureToImage().toPixelMap()[skeletonX, skeletonY],
            )
            val settledFrame =
                compose.onNodeWithTag("artifact_preview_surface").getUnclippedBoundsInRoot()
            val settledViewport = preview.getUnclippedBoundsInRoot()
            assertEquals(frame.width, settledFrame.width)
            assertEquals(frame.height, settledFrame.height)
            assertEquals(frame.left - viewport.left, settledFrame.left - settledViewport.left)
            assertEquals(frame.top - viewport.top, settledFrame.top - settledViewport.top)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun presentationKeepsLoadingAcrossTheGrantAndStopsRetryingAfterTheFirstDocumentIsVisible() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val releaseGrant = CountDownLatch(1)
        fixture.beforeSitePreview = { check(releaseGrant.await(10, TimeUnit.SECONDS)) }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.slides.title)
        val placeholder = compose.onNodeWithTag("artifact_preview_loading")
        val frame = compose.onNodeWithTag("artifact_preview_surface")
        val actionsControl =
            hasContentDescription("More actions") and
                hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
        val view =
            try {
                compose.mainClock.autoAdvance = false
                compose.onNodeWithText(fixture.slides.title).performClick()
                compose.mainClock.advanceTimeBy(160)
                placeholder.assertDoesNotExist()
                compose.mainClock.advanceTimeBy(160)
                placeholder.assertIsDisplayed()
                compose.waitUntil(10_000) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.onAllNodes(actionsControl).fetchSemanticsNodes().isNotEmpty()
                }
                val bounds = frame.getUnclippedBoundsInRoot()
                assertNull(websiteView())

                releaseGrant.countDown()
                compose.waitUntil(10_000) {
                    compose.mainClock.advanceTimeByFrame()
                    loadedWebsiteUrl() != null
                }
                val web = checkNotNull(websiteView())
                placeholder.assertIsDisplayed()
                assertEquals(bounds, frame.getUnclippedBoundsInRoot())
                compose.runOnIdle {
                    assertEquals(0f, web.alpha, 0f)
                    val url = checkNotNull(shadowOf(web).lastLoadedUrl)
                    web.webViewClient.onPageCommitVisible(web, url)
                    web.scrollTo(0, 48)
                    web.webViewClient.onPageFinished(web, url)
                    assertEquals(1f, web.alpha, 0f)
                    assertEquals(48, web.scrollY)
                    web.scrollTo(0, 72)
                    web.webViewClient.onPageFinished(web, url)
                    assertEquals(72, web.scrollY)
                }
                compose.mainClock.autoAdvance = true
                compose.waitUntilDoesNotExist(hasTestTag("artifact_preview_loading"), 5_000)
                assertEquals(bounds, frame.getUnclippedBoundsInRoot())
                web
            } finally {
                releaseGrant.countDown()
                compose.mainClock.autoAdvance = true
            }
        val bounds = frame.getUnclippedBoundsInRoot()
        failWebsiteDocument(view)
        awaitText("Couldn’t load preview")
        assertEquals(bounds, frame.getUnclippedBoundsInRoot())
        openArtifactActions()
        compose.onNodeWithText("View source conversation").assertIsEnabled()
        closeArtifactActions()
        compose.mainClock.advanceTimeBy(6_000)
        assertNull(websiteView())
        assertEquals(1, fixture.requestedSiteGrants.size)
    }

    @Test
    fun presentationRefreshKeepsItsFrameAndSourceWhileCheckingAccess() {
        val releaseGrant = CountDownLatch(1)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.install()
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            awaitText(fixture.slides.title)
            compose.onNodeWithText(fixture.slides.title).performClick()
            val actionsControl =
                hasContentDescription("More actions") and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
            compose.waitUntilExactlyOneExists(actionsControl, 10_000)
            waitUntilMainIdle(10_000) {
                val grant = fixture.requestedSiteGrants.firstOrNull()
                grant != null && loadedWebsiteUrl() == grant
            }

            val actions = compose.onNode(actionsControl)
            val toolbar = compose.onNodeWithTag("artifact_image_toolbar")
            val preview = compose.onNodeWithTag("artifact_preview")
            val surface = compose.onNodeWithTag("artifact_preview_surface")
            val actionsBounds = actions.getUnclippedBoundsInRoot()
            val toolbarBounds = toolbar.getUnclippedBoundsInRoot()
            val previewBounds = preview.getUnclippedBoundsInRoot()
            val surfaceBounds = surface.getUnclippedBoundsInRoot()
            assertEquals(previewBounds.left, surfaceBounds.left)
            assertEquals(previewBounds.right, surfaceBounds.right)
            assertEquals(toolbarBounds.bottom, surfaceBounds.top)
            assertEquals(previewBounds.bottom, surfaceBounds.bottom)

            val initialUrl = loadedWebsiteUrl()
            val initialView = checkNotNull(websiteView())
            compose.runOnIdle {
                initialView.webViewClient.onPageCommitVisible(initialView, checkNotNull(initialUrl))
                initialView.scrollTo(0, 48)
            }
            actions.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            actions.assertIsFocused()

            fixture.beforeSitePreview = { releaseGrant.await() }
            val model = artifactModel
            compose.runOnIdle {
                model.setActive(false)
                model.setActive(true)
            }
            // Let the detail response reach the main owner before the grant request begins.
            waitUntilMainIdle(10_000) { fixture.requestedSiteGrants.size == 2 }
            assertEquals(initialUrl, loadedWebsiteUrl())
            assertEquals(surfaceBounds, surface.getUnclippedBoundsInRoot())
            assertEquals(actionsBounds, actions.assertIsFocused().getUnclippedBoundsInRoot())

            releaseGrant.countDown()
            compose.waitUntil(10_000) { loadedWebsiteUrl() == fixture.requestedSiteGrants.last() }
            val refreshedView = checkNotNull(websiteView())
            compose.runOnIdle {
                val url = fixture.requestedSiteGrants.last()
                refreshedView.webViewClient.onPageCommitVisible(refreshedView, url)
                refreshedView.webViewClient.onPageFinished(refreshedView, url)
                assertEquals(48, refreshedView.scrollY)
            }
            assertEquals(surfaceBounds, surface.getUnclippedBoundsInRoot())
            assertEquals(actionsBounds, actions.assertIsFocused().getUnclippedBoundsInRoot())
            openArtifactActions()
            compose.onNodeWithText("Open in browser").assertIsEnabled()
            compose.onNodeWithText("View source conversation").assertIsEnabled()
            closeArtifactActions()
        } finally {
            releaseGrant.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h360dp")
    fun presentationPreviewKeepsTheReadingPositionInAShortWindow() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.checklist.title)
        selectArtifactFilter("Presentations")
        awaitText(fixture.slides.title)
        compose.onNodeWithText(fixture.slides.title).performClick()

        val toolbar = compose.onNodeWithTag("artifact_image_toolbar")
        val preview = compose.onNodeWithTag("artifact_preview")
        val surface = compose.onNodeWithTag("artifact_preview_surface")
        compose.waitUntil(10_000) { loadedWebsiteUrl() != null }
        val toolbarBounds = toolbar.getUnclippedBoundsInRoot()
        val previewBounds = preview.getUnclippedBoundsInRoot()
        val initialBounds = surface.getUnclippedBoundsInRoot()
        assertEquals(previewBounds.left, initialBounds.left)
        assertEquals(previewBounds.right, initialBounds.right)
        assertEquals(toolbarBounds.bottom, initialBounds.top)
        assertEquals(previewBounds.bottom, initialBounds.bottom)

        val initialView = checkNotNull(websiteView())
        val initialUrl = checkNotNull(loadedWebsiteUrl())
        compose.runOnIdle {
            initialView.webViewClient.onPageCommitVisible(initialView, initialUrl)
            initialView.webViewClient.onPageFinished(initialView, initialUrl)
            initialView.scrollTo(0, 48)
            assertEquals(48, initialView.scrollY)
        }

        failWebsiteDocument(initialView, 404)
        awaitText("Source unavailable")
        assertEquals(initialBounds, surface.getUnclippedBoundsInRoot())

        resumeArtifactRoute()
        compose.waitUntil(10_000) { loadedWebsiteUrl() != null }
        val recoveredView = checkNotNull(websiteView())
        val recoveredUrl = checkNotNull(loadedWebsiteUrl())
        compose.runOnIdle {
            recoveredView.webViewClient.onPageCommitVisible(recoveredView, recoveredUrl)
            recoveredView.webViewClient.onPageFinished(recoveredView, recoveredUrl)
            assertEquals(48, recoveredView.scrollY)
        }
        assertEquals(initialBounds, surface.getUnclippedBoundsInRoot())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactWebsiteRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun browserReturnShowsDeniedStateWhenWebsiteAccessIsLost() =
        verifyBrowserReturnAfterAccessLoss(moveFocus = false)

    @Test
    fun browserReturnKeepsManualFocusWhenWebsiteAccessIsLost() =
        verifyBrowserReturnAfterAccessLoss(moveFocus = true)

    @Test
    fun browserReturnKeepsLinkedWebsiteFocusUntilAccessIsLost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val recheckStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture, websiteCover = linkedWebsiteCover())
            val websiteUrl = "https://fixture.okou.app/"
            openLinkedWebsite(fixture)
            val cover = hasTestTag("artifact_website_cover")
            compose.waitUntilExactlyOneExists(cover, 10_000)
            val bounds = compose.onNode(cover).getUnclippedBoundsInRoot()
            assertEquals(20.dp, bounds.left)
            assertEquals(bounds.width.value * 4f / 3f, bounds.height.value, 1f)
            val browser = compose.onNodeWithText("Open in browser")
            browser.performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, launch.action)
            assertEquals(websiteUrl, launch.dataString)

            val respond = app.fixture.commandResponse
            app.fixture.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/host/sites/fixture/preview") {
                    recheckStarted.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(404)
                } else respond(request)
            }
            resumeArtifactRoute()
            waitUntilMainIdle(10_000) { recheckStarted.count == 0L }
            browser.assertIsFocused()
            assertEquals(bounds, compose.onNode(cover).getUnclippedBoundsInRoot())

            release.countDown()
            awaitText("Source unavailable")
            browser.assertDoesNotExist()
            compose.onNode(cover).assertDoesNotExist()
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            val back = compose.onNodeWithContentDescription("Back")
            back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            back.assertIsFocused()
        } finally {
            release.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun linkedWebsiteWithoutCoverKeepsItsActionWhenNoBrowserIsAvailable() {
        val fixture = ArtifactApiFixture(app.fixture)
        openLinkedWebsite(fixture)
        compose.onNodeWithTag("artifact_website_cover").assertDoesNotExist()
        assertTrue(fixture.requestedSiteCovers.isEmpty())

        val application = shadowOf(compose.activity.application)
        compose.runOnIdle { application.checkActivities(true) }
        try {
            val browser = compose.onNodeWithText("Open in browser")
            browser.performClick()
            compose
                .onNode(
                    hasText("Couldn’t open a browser.") and
                        hasAnyAncestor(hasTestTag("artifact_action_feedback")),
                )
                .assertIsDisplayed()
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            browser.assertIsEnabled()
        } finally {
            compose.runOnIdle { application.checkActivities(false) }
        }
    }

    @Test
    fun linkedWebsiteWithFailedCoverKeepsItsBrowserAction() {
        val fixture = ArtifactApiFixture(app.fixture, websiteCover = linkedWebsiteCover())
        val release = CountDownLatch(1)
        fixture.siteCoverResponse = {
            check(release.await(10, TimeUnit.SECONDS))
            MockResponse().setResponseCode(404)
        }
        val loading = hasTestTag("artifact_preview_surface")
        try {
            openLinkedWebsite(fixture)
            waitUntilMainIdle(10_000) { fixture.requestedSiteCovers.isNotEmpty() }
            compose.waitUntilExactlyOneExists(loading, 10_000)
        } finally {
            release.countDown()
        }
        compose.waitUntilDoesNotExist(loading, 10_000)
        compose.onNodeWithTag("artifact_website_cover").assertDoesNotExist()
        compose.onNodeWithText("Open in browser").assertIsEnabled()
    }

    private fun openLinkedWebsite(fixture: ArtifactApiFixture) {
        fixture.install()
        app.fixture.historyReply = "[${fixture.site.title}](https://fixture.okou.app/)"
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(fixture.site.title)
        compose.onNodeWithText(fixture.site.title).performClick()
        awaitText("Open in browser")
    }

    private fun linkedWebsiteCover(): ByteArray {
        val bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
            it.toByteArray()
        }
    }

    private fun verifyBrowserReturnAfterAccessLoss(moveFocus: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val release = CountDownLatch(1)
        try {
            compose.activityRule.scenario.recreate()
            val fixture = ArtifactApiFixture(app.fixture, includeCoverlessSite = true)
            fixture.install()
            openWebsite(fixture)
            val browser = compose.onNodeWithText("Open in browser")
            browser.performClick()
            val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, launch.action)

            val respond = app.fixture.commandResponse
            app.fixture.commandResponse = { request ->
                if (
                    request.requestUrl?.encodedPath == "/api/artifacts/catalog/${fixture.site.id}"
                ) {
                    check(release.await(10, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(403)
                } else respond(request)
            }
            resumeArtifactRoute()
            browser.assertIsFocused()
            val back = compose.onNodeWithContentDescription("Back to artifacts")
            if (moveFocus) {
                back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                back.assertIsFocused()
            }

            release.countDown()
            compose.waitUntilDoesNotExist(hasText("Open in browser"), 10_000)
            awaitText("You don’t have access to this artifact")
            val title = compose.onNodeWithTag("artifact_preview_title")
            title.assertTextContains(fixture.site.title)
            if (moveFocus) {
                back.assertIsFocused()
            } else {
                back.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                back.assertIsFocused()
            }
        } finally {
            release.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun chatResourceSourceReturnsToTheSameWebsiteReadingPosition() {
        val bitmap = Bitmap.createBitmap(240, 680, Bitmap.Config.ARGB_8888)
        val cover =
            ByteArrayOutputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                bitmap.recycle()
                it.toByteArray()
            }
        val fixture = ArtifactApiFixture(app.fixture, websiteCover = cover)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        awaitText("Chat resources")
        compose.onNodeWithText("Chat resources").performClick()
        awaitText(fixture.site.title)
        compose.onNodeWithText(fixture.site.title).performClick()
        val website = hasTestTag("artifact_website_cover")
        compose.waitUntilExactlyOneExists(website, 10_000)
        val scroll =
            compose.onNode(
                hasAnyDescendant(website) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
            )
        val source = compose.onNodeWithTag("artifact_source_conversation")
        val initial = source.getUnclippedBoundsInRoot()
        scroll.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 56f)) }
        val start = source.getUnclippedBoundsInRoot()
        assertTrue(start.top < initial.top)
        source.performClick()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        compose.waitUntilExactlyOneExists(website, 10_000)
        assertEquals(start, source.assertIsFocused().getUnclippedBoundsInRoot())
        compose.onNodeWithTag("artifact_preview_scope_title").assertTextEquals("Chat resources")
    }

    @Test
    fun websiteDeniedOnSourceReturnKeepsKeyboardPagingAvailable() {
        val fixture = ArtifactApiFixture(app.fixture, includeCoverlessSite = true)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Websites")
        awaitText(fixture.site.title)
        compose.onNodeWithText(fixture.site.title).performClick()
        val source = compose.onNodeWithTag("artifact_source_conversation")
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_source_conversation"), 8_000)
        source.performClick()
        val back = compose.onNodeWithContentDescription("Back to artifact preview")
        back.assertIsDisplayed()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/${fixture.site.id}")
                MockResponse().setResponseCode(403)
            else respond(request)
        }
        back.performClick()

        awaitText("You don’t have access to this artifact")
        source.assertDoesNotExist()
        compose.onNodeWithText("Open in browser").assertDoesNotExist()
        compose.onNodeWithContentDescription(fixture.site.title).assertIsFocused()
        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionRight) }
        val next = hasContentDescription(fixture.coverlessSite.title)
        compose.waitUntilExactlyOneExists(next, 8_000)
        compose.onNode(next).assertIsFocused()
    }

    @Test
    fun hiddenSourceKeepsTheAuthorizedWebsiteAndKeyboardPagingAvailable() {
        val fixture = ArtifactApiFixture(app.fixture, includeCoverlessSite = true)
        fixture.install()
        val remote = app.fixture.rowEventTail()
        fun setSourceHidden(sequence: Long, hidden: Boolean) {
            remote.add(
                sequence to
                    chatEventWire(
                        UUID.randomUUID().toString(),
                        sequence,
                        kind = "sort_touched",
                        extra = ",\"hidden\":$hidden",
                    ),
            )
            compose.runOnIdle { ready.chats.refresh() }
        }
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Websites")
        awaitText(fixture.site.title)
        compose.onNodeWithText(fixture.site.title).performClick()
        val source = hasTestTag("artifact_source_conversation")
        compose.waitUntilExactlyOneExists(source, 8_000)
        compose.onNode(source).performClick()
        compose.onNodeWithContentDescription("Back to artifact preview").assertIsDisplayed()

        setSourceHidden(24, true)
        awaitText("Open in browser")
        compose.onNode(source).assertDoesNotExist()
        val viewport = compose.onNodeWithContentDescription(fixture.site.title).assertIsFocused()
        val browser = compose.onNodeWithText("Open in browser")
        browser.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        setSourceHidden(25, false)
        compose.waitUntilExactlyOneExists(source, 8_000)
        browser.assertIsFocused()

        setSourceHidden(26, true)
        compose.waitUntilDoesNotExist(source, 8_000)
        browser.assertIsFocused()

        viewport.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        compose.onNodeWithTag("image_viewer_pager").performKeyInput { pressKey(Key.DirectionRight) }
        compose.waitUntilExactlyOneExists(hasContentDescription(fixture.coverlessSite.title), 8_000)
    }

    @Test
    fun websiteCoverUsesItsOriginalRatioAndOpensTheCanonicalAddressExternally() {
        val bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        val cover =
            ByteArrayOutputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                bitmap.recycle()
                it.toByteArray()
            }
        val fixture =
            ArtifactApiFixture(
                app.fixture,
                websiteCover = cover,
                siteTitle =
                    "A deliberately long website title that keeps its full accessible name in the preview",
            )
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        selectArtifactFilter("Websites")
        awaitText(fixture.site.title)
        compose.onNodeWithText(fixture.site.title).performClick()

        compose.waitUntilExactlyOneExists(hasTestTag("artifact_website_cover"), 10_000)
        val title =
            compose.onNodeWithTag("artifact_preview_title").assertTextContains(fixture.site.title)
        val layouts = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        assertEquals(1, layouts.single().lineCount)
        assertEquals(TextOverflow.Ellipsis, layouts.single().layoutInput.overflow)
        val bounds = compose.onNodeWithTag("artifact_website_cover").getUnclippedBoundsInRoot()
        val toolbar = compose.onNodeWithTag("artifact_image_toolbar").getUnclippedBoundsInRoot()
        assertEquals(64.dp, toolbar.height)
        assertEquals(20.dp, bounds.left)
        assertEquals(bounds.width.value * 4f / 3f, bounds.height.value, 1f)
        assertNull(websiteView())
        assertTrue(fixture.requestedSiteGrants.isEmpty())
        val open = compose.onNodeWithText("Open in browser").assertHeightIsAtLeast(48.dp)
        open.performClick()
        val browser = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, browser.action)
        assertEquals("https://fixture.okou.app/", browser.dataString)
        resumeArtifactRoute()
        open.assertIsFocused()
    }

    @Test
    fun unavailableWebsiteCoverLeavesMetadataAndBrowserActionInPlace() {
        val fixture = ArtifactApiFixture(app.fixture, websiteCover = byteArrayOf(1))
        val release = CountDownLatch(1)
        fixture.siteCoverResponse = {
            check(release.await(10, TimeUnit.SECONDS))
            MockResponse().setResponseCode(404)
        }
        fixture.install()
        val loading = hasTestTag("artifact_preview_surface")
        try {
            openWebsite(fixture)
            waitUntilMainIdle(10_000) { fixture.requestedSiteCovers.isNotEmpty() }
            compose.waitUntilExactlyOneExists(loading, 10_000)
        } finally {
            release.countDown()
        }

        compose.waitUntilDoesNotExist(loading, 10_000)
        compose.onNodeWithTag("artifact_website_cover").assertDoesNotExist()
        compose
            .onNodeWithTag("artifact_preview_title")
            .assertTextContains(fixture.site.title)
            .assertIsDisplayed()
        awaitSource()
        compose.onNodeWithTag("artifact_source_conversation").assertIsDisplayed()
        assertNull(websiteView())

        compose.onNodeWithText("Open in browser").assertIsEnabled().performClick()
        val browser = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, browser.action)
        assertEquals("https://fixture.okou.app/", browser.dataString)
        assertTrue(fixture.requestedSiteGrants.isEmpty())
    }

    @Test
    fun failedWebsiteRefreshKeepsTheCoverAndReadingPosition() {
        val bitmap = Bitmap.createBitmap(240, 680, Bitmap.Config.ARGB_8888)
        val cover =
            ByteArrayOutputStream().use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                bitmap.recycle()
                it.toByteArray()
            }
        val fixture = ArtifactApiFixture(app.fixture, websiteCover = cover)
        fixture.install()
        openWebsite(fixture)
        val website = hasTestTag("artifact_website_cover")
        compose.waitUntilExactlyOneExists(website, 10_000)
        val displayedCover = compose.onNode(website)
        val topBounds = displayedCover.getUnclippedBoundsInRoot()
        compose
            .onNode(
                hasAnyDescendant(website) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
            )
            .performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 180f)) }
        val readingBounds = displayedCover.getUnclippedBoundsInRoot()
        assertTrue(readingBounds.top < topBounds.top)

        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog/${fixture.site.id}")
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            else respond(request)
        }
        resumeArtifactRoute()

        // The read has exhausted its retries when the preview reports the failure.
        compose.waitUntilExactlyOneExists(hasText("Couldn’t load preview"), 10_000)
        displayedCover.assertIsDisplayed()
        assertEquals(readingBounds, displayedCover.getUnclippedBoundsInRoot())
    }
}
