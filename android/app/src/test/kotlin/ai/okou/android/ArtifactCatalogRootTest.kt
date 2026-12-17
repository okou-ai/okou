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
import ai.okou.android.core.ui.R as UiR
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
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.TextUnit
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
import okhttp3.mockwebserver.RecordedRequest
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
        compose.activityRule.scenario.apply {
            moveToState(Lifecycle.State.CREATED)
            moveToState(Lifecycle.State.RESUMED)
        }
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
        waitUntilMainIdle(10_000) { preview.value?.problem == ArtifactProblem.Temporary }
    }

    protected fun assertToolbarButtonSize(label: String) {
        val control = desc(label)
        val visibleBounds = control.bounds()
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
        tag("workspace_search_entry").performClick()
        selectTab("Artifacts")
    }

    protected fun selectArtifactFilter(label: String) {
        tag("artifact_type_filter").performClick()
        compose.onNode(hasText(label) and hasAnyAncestor(isPopup())).performClick()
    }

    protected fun assertArtifactFilterSelected(label: String) {
        tag("artifact_type_filter")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label))
    }

    protected fun openWebsite(fixture: ArtifactApiFixture) {
        openFilteredItem(fixture, "Websites", fixture.site.title)
        awaitText("Open in browser")
    }

    protected fun openPresentation(fixture: ArtifactApiFixture) {
        openFilteredItem(fixture, "Presentations", fixture.slides.title)
        compose.waitUntil(10_000) { loadedWebsiteUrl() != null }
    }

    protected fun awaitFileAction(label: String) {
        if (compose.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty()) openArtifactActions()
        awaitText(label)
    }

    protected fun openArtifactActions() {
        val control = toolbarMore()
        waitExists(control)
        compose.onNode(control).performClick()
    }

    protected fun closeArtifactActions() {
        tag("workspace_popup").press(Key.Escape)
    }

    protected fun awaitSource() {
        waitExists(hasTestTag("artifact_source_conversation"))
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
            val headers = retryAfter?.let { mapOf("retry-after" to it) }.orEmpty()
            val response =
                WebResourceResponse("text/plain", "UTF-8", status, "Unavailable", headers, null)
            view.webViewClient.onReceivedHttpError(view, request, response)
        }
    }

    private fun View.website(): WebView? =
        when (this) {
            is WebView -> this
            is ViewGroup -> children.firstNotNullOfOrNull { it.website() }
            else -> null
        }

    protected fun awaitText(value: String, partial: Boolean = false) = waitText(value, partial)

    protected fun openChatResources(chat: String) {
        clickAfter(chat)
        openChatAction("Chat resources")
    }

    protected fun cancelSaveAfterLeavingPreview(title: String, backDescription: String) {
        clickAfter(title)
        awaitFileAction("Save file")
        text("Save file").performClick()
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        awaitFileAction("Save file")
        text("Save file").assertIsNotEnabled()
        closeArtifactActions()
        desc(backDescription).performClick()
        tag("artifact_preview").assertDoesNotExist()
        compose.activityRule.scenario.onActivity {
            assertTrue(
                it.activityResultRegistry.dispatchResult(
                    launch.requestCode,
                    Activity.RESULT_CANCELED,
                    null,
                ),
            )
        }
        text(title).performClick()
        awaitFileAction("Save file")
        text("Save file").assertIsEnabled()
    }
}

private const val REFRESH_FAILURE = "Couldn’t refresh. Showing the last loaded artifacts."

private fun ChatListApplication.closeArtifactCatalogFixture(closeActivity: () -> Unit) {
    responseGate.countDown()
    Closeable { cacheSnapshot.restore() }.use { fixture.use { closeActivity() } }
}

private val ArtifactCatalogRootTestFixture.listApp
    get() = compose.activity.application as ChatListApplication

private val ArtifactCatalogRootTestFixture.realtime
    get() = listApp.realtimeService as TestRealtimeService

private fun ArtifactCatalogRootTestFixture.node(matcher: SemanticsMatcher) = compose.onNode(matcher)

private fun ArtifactCatalogRootTestFixture.tag(tag: String, useUnmergedTree: Boolean = false) =
    compose.onNodeWithTag(tag, useUnmergedTree = useUnmergedTree)

private fun ArtifactCatalogRootTestFixture.text(
    label: String,
    substring: Boolean = false,
    useUnmergedTree: Boolean = false,
) = compose.onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

private fun ArtifactCatalogRootTestFixture.desc(label: String, useUnmergedTree: Boolean = false) =
    compose.onNodeWithContentDescription(label, useUnmergedTree = useUnmergedTree)

private fun ArtifactCatalogRootTestFixture.row(title: String) =
    hasText(title) and hasTestTag("artifact_row")

private fun ArtifactCatalogRootTestFixture.toolbarMore() =
    hasContentDescription("More actions") and hasAnyAncestor(hasTestTag("artifact_image_toolbar"))

private fun ArtifactCatalogRootTestFixture.selectTab(name: String) =
    tag("search_type_$name").performScrollTo().performClick()

private fun ArtifactCatalogRootTestFixture.backToArtifacts() =
    desc("Back to artifacts").performClick()

private fun ArtifactCatalogRootTestFixture.backToPreview() =
    desc("Back to artifact preview").performClick()

private fun ArtifactCatalogRootTestFixture.search(keyword: String) =
    tag("chat_search_query").apply { performTextReplacement(keyword) }

private fun ArtifactCatalogRootTestFixture.recreate() = compose.activityRule.scenario.recreate()

private fun ArtifactCatalogRootTestFixture.advance(ms: Long) = compose.mainClock.advanceTimeBy(ms)

private fun ArtifactCatalogRootTestFixture.advanceFrame() = compose.mainClock.advanceTimeByFrame()

private fun ArtifactCatalogRootTestFixture.awaitUrl(loaded: () -> String?) =
    compose.waitUntil(10_000) { loaded() != null }

private fun ArtifactCatalogRootTestFixture.hasAny(matcher: SemanticsMatcher) =
    compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

private fun ArtifactCatalogRootTestFixture.hasSkeletons() =
    hasAny(hasTestTag("artifact_row_skeleton"))

private fun ArtifactCatalogRootTestFixture.assertShown(vararg labels: String) = labels.forEach {
    text(it).assertIsDisplayed()
}

private fun ArtifactCatalogRootTestFixture.assertMissing(vararg labels: String) = labels.forEach {
    text(it).assertDoesNotExist()
}

private fun ArtifactCatalogRootTestFixture.openChatAction(label: String) {
    desc("Chat actions").performClick()
    text(label).performClick()
}

private val DpRect.cx
    get() = (left.value + right.value) / 2f

private val DpRect.cy
    get() = (top.value + bottom.value) / 2f

private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

private fun SemanticsNodeInteraction.focus() =
    performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }

private fun SemanticsNodeInteraction.press(key: Key) = performKeyInput { pressKey(key) }

private fun SemanticsNodeInteraction.scrollBy(dy: Float) =
    performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, dy)) }

private fun SemanticsNodeInteraction.customActions() =
    fetchSemanticsNode().config[SemanticsActions.CustomActions]

private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    return layouts.single()
}

private fun SemanticsNodeInteraction.assertTypography(
    fontSize: TextUnit,
    lineHeight: TextUnit,
    fontWeight: FontWeight? = null,
): TextLayoutResult =
    textLayout().also { layout ->
        val style = layout.layoutInput.style
        assertEquals(fontSize, style.fontSize)
        assertEquals(lineHeight, style.lineHeight)
        if (fontWeight != null) assertEquals(fontWeight, style.fontWeight)
    }

private fun SemanticsNodeInteraction.assertPoliteLiveRegion() =
    assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))

private fun hasCustomAction(label: String) =
    SemanticsMatcher("has $label") { node ->
        node.config.contains(SemanticsActions.CustomActions) &&
            node.config[SemanticsActions.CustomActions].any { it.label == label }
    }

private fun verticalScrollParent(child: SemanticsMatcher) =
    hasAnyDescendant(child) and
        SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)

private fun ArtifactCatalogRootTestFixture.waitExists(
    matcher: SemanticsMatcher,
    timeoutMillis: Long = 10_000,
) = compose.waitUntilExactlyOneExists(matcher, timeoutMillis)

private fun ArtifactCatalogRootTestFixture.waitTag(tag: String, timeoutMillis: Long = 10_000) =
    waitExists(hasTestTag(tag), timeoutMillis)

private fun ArtifactCatalogRootTestFixture.waitDesc(label: String, timeoutMillis: Long = 10_000) =
    waitExists(hasContentDescription(label), timeoutMillis)

private fun ArtifactCatalogRootTestFixture.waitGone(
    matcher: SemanticsMatcher,
    timeoutMillis: Long = 10_000,
) = compose.waitUntilDoesNotExist(matcher, timeoutMillis)

private fun ArtifactCatalogRootTestFixture.waitText(label: String, partial: Boolean = false) =
    compose.waitUntil(10_000) {
        compose.onAllNodesWithText(label, substring = partial).fetchSemanticsNodes().isNotEmpty()
    }

private fun ArtifactCatalogRootTestFixture.clickAfter(label: String) {
    waitText(label)
    text(label).performClick()
}

private fun ArtifactCatalogRootTestFixture.waitTextGone(label: String) =
    compose.waitUntil(10_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty() }

private fun ArtifactCatalogRootTestFixture.waitAny(
    matcher: SemanticsMatcher,
    timeoutMillis: Long = 10_000,
) = compose.waitUntil(timeoutMillis) { hasAny(matcher) }

private fun ArtifactCatalogRootTestFixture.waitIdle(
    timeoutMillis: Long = 10_000,
    condition: () -> Boolean,
) = compose.waitUntil(timeoutMillis) { compose.runOnIdle(condition) }

private fun ArtifactCatalogRootTestFixture.catalogItems(query: ArtifactQuery = ArtifactQuery()) =
    checkNotNull(ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready)
        .artifacts
        .observeCatalog(query)
        .value
        .page
        ?.items

private fun ArtifactCatalogRootTestFixture.awaitRemovedFromCatalog(
    id: String,
    query: ArtifactQuery = ArtifactQuery(),
) =
    compose.waitUntil("refreshed catalog omits the original row", 10_000) {
        shadowOf(Looper.getMainLooper()).idle()
        catalogItems(query)?.none { it.id == id } == true
    }

private fun ArtifactCatalogRootTestFixture.back() = compose.runOnIdle {
    compose.activity.onBackPressedDispatcher.onBackPressed()
}

private fun CountDownLatch.waitOrFail(seconds: Long = 10) = check(await(seconds, TimeUnit.SECONDS))

private fun <T> withLatch(vararg latches: CountDownLatch, block: () -> T): T =
    try {
        block()
    } finally {
        latches.forEach(CountDownLatch::countDown)
    }

private fun <T> ArtifactCatalogRootTestFixture.manualClock(
    vararg latches: CountDownLatch,
    block: () -> T,
): T =
    withLatch(*latches) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

private fun ArtifactCatalogRootTestFixture.withInputMode(
    vararg latches: CountDownLatch,
    touchMode: Boolean = false,
    fontScale: Float? = null,
    restoreQualifiers: Boolean = false,
    block: () -> Unit,
) =
    withLatch(*latches) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val originalScale = RuntimeEnvironment.getFontScale()
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        instrumentation.setInTouchMode(touchMode)
        try {
            if (fontScale != null) RuntimeEnvironment.setFontScale(fontScale)
            compose.activityRule.scenario.recreate()
            block()
        } finally {
            if (restoreQualifiers) RuntimeEnvironment.setQualifiers(originalQualifiers)
            if (fontScale != null) RuntimeEnvironment.setFontScale(originalScale)
            instrumentation.resetInTouchMode()
        }
    }

private fun statusResponse(code: Int, retryAfter: String? = null) =
    MockResponse().setResponseCode(code).apply {
        if (retryAfter != null) setHeader("Retry-After", retryAfter)
    }

private fun ArtifactCatalogRootTestFixture.interceptCommands(
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
): (RecordedRequest) -> MockResponse? {
    val previous = listApp.fixture.commandResponse
    listApp.fixture.commandResponse = { request -> handler(request, previous) }
    return previous
}

private fun ArtifactCatalogRootTestFixture.interceptPath(
    path: String,
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
) = interceptCommands { request, respond ->
    if (request.requestUrl?.encodedPath == path) handler(request, respond) else respond(request)
}

private fun ArtifactCatalogRootTestFixture.failPath(
    path: String,
    code: Int,
    retryAfter: String? = null,
    whenFlag: AtomicBoolean? = null,
    latch: CountDownLatch? = null,
    onHit: (() -> Unit)? = null,
) =
    interceptPath(path) { request, respond ->
        if (whenFlag == null || whenFlag.get()) {
            onHit?.invoke()
            latch?.waitOrFail()
            statusResponse(code, retryAfter)
        } else respond(request)
    }

private fun ArtifactCatalogRootTestFixture.holdPath(
    path: String,
    latch: CountDownLatch,
    onHit: (() -> Unit)? = null,
) =
    interceptPath(path) { request, respond ->
        onHit?.invoke()
        latch.waitOrFail()
        respond(request)
    }

private fun ArtifactCatalogRootTestFixture.installSecondChat(
    sourceTitle: String,
    secondTitle: String,
) {
    val previous = listApp.fixture.events
    listApp.fixture.events = { request ->
        if (request.requestUrl?.queryParameter("sinceSeqId") != null) previous(request)
        else {
            val second =
                chatEventWire(
                    "77777777-7777-4777-8777-777777777777",
                    23,
                    CHAT_IN_PROJECT,
                    title = secondTitle,
                )
            jsonResponse(
                """{"events":[${chatEventWire(title = sourceTitle)},$second],"hasMore":false}""",
            )
        }
    }
}

private fun ArtifactCatalogRootTestFixture.installFixture(
    block: ArtifactApiFixture.() -> Unit = {},
) =
    ArtifactApiFixture(listApp.fixture).apply {
        install()
        block()
    }

private fun ArtifactCatalogRootTestFixture.startChat(
    fixture: ArtifactApiFixture = installFixture(),
    awaitItem: String? = null,
): ArtifactApiFixture {
    listApp.responseGate.countDown()
    clickAfter(fixture.sourceTitle)
    if (awaitItem != null) waitText(awaitItem)
    return fixture
}

private fun ArtifactCatalogRootTestFixture.openFilteredItem(
    fixture: ArtifactApiFixture,
    filter: String?,
    clickTitle: String? = null,
) {
    listApp.responseGate.countDown()
    waitText(fixture.sourceTitle)
    tag("workspace_search_entry").performClick()
    selectTab("Artifacts")
    if (filter != null) {
        tag("artifact_type_filter").performClick()
        node(hasText(filter) and hasAnyAncestor(isPopup())).performClick()
    }
    if (clickTitle != null) clickAfter(clickTitle)
}

private fun ArtifactCatalogRootTestFixture.installAndOpen(
    fixture: ArtifactApiFixture? = null,
    openHub: Boolean = false,
    openResources: Boolean = false,
    openChat: Boolean = false,
    filter: String? = null,
    extraFiles: Int = 0,
    includeVideo: Boolean = false,
    awaitItem: ((ArtifactApiFixture) -> String)? = null,
    clickItem: ((ArtifactApiFixture) -> String)? = null,
    setup: ArtifactApiFixture.() -> Unit = {},
): ArtifactApiFixture {
    val api =
        (fixture
                ?: ArtifactApiFixture(
                    listApp.fixture,
                    includeVideo = includeVideo,
                    extraFiles = extraFiles,
                ))
            .apply(setup)
    api.install()
    if (openHub) openFilteredItem(api, filter)
    else {
        listApp.responseGate.countDown()
        waitText(api.sourceTitle)
        if (openResources) {
            text(api.sourceTitle).performClick()
            openChatAction("Chat resources")
        } else if (openChat) text(api.sourceTitle).performClick()
    }
    awaitItem?.invoke(api)?.let { waitText(it) }
    clickItem?.invoke(api)?.let { clickAfter(it) }
    return api
}

private fun pngBytes(width: Int, height: Int, color: Int? = null): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    return ByteArrayOutputStream().use {
        try {
            if (color != null) bitmap.eraseColor(color)
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            it.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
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
        get() = tag("search_type_Artifacts")

    private fun findSummary(): ArtifactApiFixture {
        val fixture = installAndOpen()
        tag("workspace_search_entry").performClick()
        tag("chat_search_query").performTextReplacement("summary")
        awaitText(fixture.summary.title)
        artifactsTab.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Results: 1"),
        )
        return fixture
    }

    private fun denyCatalog() = failPath("/api/artifacts/catalog", 403)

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
        selectTab("Artifacts")
        awaitText("No matching artifacts")
        assertNoArtifactCount()
        selectTab("All")
        waitExists(
            hasTestTag("search_type_Artifacts") and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Results: 0"),
        )
        text(fixture.summary.title).assertDoesNotExist()
    }

    @Test
    fun directoryDenialWithdrawsTheAllCountBeforeReturningAndAllowsRecovery() {
        val fixture = findSummary()
        val respond = denyCatalog()
        selectTab("Artifacts")
        awaitText("You don’t have access to this artifact catalog")
        assertNoArtifactCount()
        assertEquals(SearchRead.AccessLost, ready.search.results.value.artifacts)
        assertEquals(ArtifactCatalogFailure.Denied, chatCatalog.value.failedRead)
        app.fixture.commandResponse = respond
        selectTab("All")
        awaitText(fixture.summary.title)
    }

    @Test
    fun allDenialWithdrawsTheRetainedDirectoryAndChatCatalogs() {
        val fixture = findSummary()
        selectTab("Artifacts")
        waitExists(row(fixture.summary.title))
        denyCatalog()
        selectTab("All")
        waitExists(
            hasText(app.getString(UiR.string.chat_list_first_load_failed)) and
                hasAnyAncestor(hasTestTag("chat_search_results")),
        )
        assertEquals(SearchRead.AccessLost, ready.search.results.value.artifacts)
        assertNoArtifactCount()
        val searchCatalog = artifactModel.observeCatalog(ArtifactQuery(keyword = "summary")).value
        assertNull(searchCatalog.page)
        assertEquals(ArtifactCatalogFailure.Denied, searchCatalog.failedRead)
        assertEquals(ArtifactCatalogFailure.Denied, chatCatalog.value.failedRead)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h820dp", application = ChatListApplication::class)
internal class ArtifactCatalogReturnRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun recreatedArtifactHubReturnsKeyboardFocusToWorkspaceSearch() = withInputMode {
        installAndOpen()
        val entry = tag("workspace_search_entry")
        entry.focus().assertIsFocused().press(Key.Enter)
        val category = selectTab("Artifacts").assertIsSelected()
        recreate()
        category.assertIsDisplayed().assertIsSelected()
        node(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("chat_search")))
            .performClick()
        entry.assertIsDisplayed().assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun closingFromAnotherSearchRevealsTheNeighborOfARemovedOpeningRow() {
        val releaseRefresh = CountDownLatch(1)
        withInputMode(releaseRefresh) {
            val fixture = installAndOpen(openHub = true, extraFiles = 20)
            val query = search("launch")
            waitGone(hasText(fixture.checklist.title))
            awaitText(fixture.summary.title)
            val openingItem = fixture.allItems.first { it.title == "Launch reference 12" }
            val openingRow = row(openingItem.title)
            tag("artifact_list").performScrollToNode(openingRow)
            node(openingRow).focus().press(Key.Enter)
            tag("artifact_preview_title").assertTextContains(openingItem.title)
            fixture.removedCatalogIds = setOf(openingItem.id)
            resumeArtifactRoute()
            waitGone(openingRow)
            query.performTextReplacement("checklist")
            awaitText(fixture.checklist.title)
            val cachedNeighbor = fixture.allItems.single { it.title == "Launch reference 13" }
            fixture.removedCatalogIds = setOf(openingItem.id, cachedNeighbor.id)
            fixture.beforeCatalog = { req ->
                if (req.requestUrl?.queryParameter("keyword") == "launch")
                    releaseRefresh.waitOrFail()
            }
            backToArtifacts()
            query.assertTextContains("launch")
            text(cachedNeighbor.title).assertIsDisplayed().assertIsFocused()
            releaseRefresh.countDown()
            waitGone(hasText(cachedNeighbor.title))
            text("Launch reference 14").assertIsDisplayed().assertIsFocused()
        }
    }

    @Test
    fun returningToTheOpeningSearchRefocusesWhenRefreshRemovesTheCachedRow() =
        verifyFocusAfterOpeningSearchRefresh(moveFocusToSearch = false)

    @Test
    fun returningToTheOpeningSearchKeepsManualFocusWhenRefreshRemovesTheCachedRow() =
        verifyFocusAfterOpeningSearchRefresh(moveFocusToSearch = true)

    @Test
    fun catalogDenialClosesThePreviewWithoutRereadingItsOpeningSearch() = withInputMode {
        openImageFromLaunchSearch()
        val openingReads = AtomicInteger()
        interceptPath("/api/artifacts/catalog") { req, _ ->
            if (req.requestUrl?.queryParameter("keyword") == "launch")
                openingReads.incrementAndGet()
            statusResponse(403)
        }
        resumeArtifactRoute()
        waitGone(hasTestTag("artifact_image_toolbar"))
        tag("chat_search_query").assertTextContains("checklist")
        assertEquals(
            ArtifactCatalogFailure.Denied,
            artifactModel.observeCatalog(ArtifactQuery(keyword = "checklist")).value.failedRead,
        )
        assertEquals(0, openingReads.get())
    }

    @Test
    fun wideAllSearchArtifactPreviewLoadsCatalogWhenSwitchingToArtifactsTab() {
        val previewReads = AtomicInteger()
        val fixture = installAndOpen()
        interceptPath("/api/artifacts/catalog/${fixture.summary.id}") { req, respond ->
            previewReads.incrementAndGet()
            respond(req)
        }
        tag("workspace_search_entry").performClick()
        tag("chat_search_query").performTextReplacement("launch")
        clickAfter(fixture.summary.title)
        awaitSource()
        val previewTitle = tag("artifact_preview_title").assertTextContains(fixture.summary.title)
        val readsBeforeSwitching = previewReads.get()
        assertTrue(readsBeforeSwitching > 0)
        tag("search_type_All").performClick()
        previewTitle.assertTextContains(fixture.summary.title)
        selectTab("Artifacts")
        waitAny(hasTestTag("artifact_row"))
        previewTitle.assertTextContains(fixture.summary.title)
        assertEquals(readsBeforeSwitching, previewReads.get())
        backToArtifacts()
        tag("artifact_preview").assertDoesNotExist()
        node(row(fixture.summary.title)).assertIsDisplayed()
    }

    @Test
    fun oversizedSearchQueryKeepsSavedInstanceStateWithinBudgetAndPreservesTab() {
        val fixture = installAndOpen()
        tag("workspace_search_entry").performClick()
        val query = search("launch")
        clickAfter(fixture.summary.title)
        tag("artifact_preview_title").assertTextContains(fixture.summary.title)
        query.performTextReplacement("launch " + "x".repeat(5_000))
        selectTab("Artifacts").assertIsSelected()
        compose.runOnIdle {
            val saved = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, saved)
            SavedStatePolicy.verify(saved)
        }
        recreate()
        tag("search_type_Artifacts").assertIsSelected()
        waitExists(hasTestTag("artifact_preview_title") and hasText(fixture.summary.title))
        back()
        tag("artifact_preview_title").assertDoesNotExist()
        tag("search_type_Artifacts").assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun reopeningHubAndChangingSearchKeywordResetDirectoryScrollPosition() {
        recreate()
        val fixture =
            installAndOpen(openHub = true, extraFiles = 20, awaitItem = { it.checklist.title })
        val deepRow = row("Launch reference 18")
        tag("artifact_list").performScrollToNode(deepRow)
        node(deepRow).assertIsDisplayed()
        text(fixture.checklist.title).assertDoesNotExist()
        selectTab("All")
        tag("chat_search_query").performTextReplacement("launch")
        selectTab("Artifacts")
        awaitText(fixture.summary.title)
        node(row(fixture.summary.title)).assertIsDisplayed()
        tag("artifact_list").performScrollToNode(deepRow)
        node(deepRow).assertIsDisplayed()
        desc("Back").performClick()
        tag("chat_search").assertDoesNotExist()
        openArtifactsHub()
        awaitText(fixture.checklist.title)
        node(row(fixture.checklist.title)).assertIsDisplayed()
    }

    private fun verifyFocusAfterOpeningSearchRefresh(moveFocusToSearch: Boolean) {
        val releaseRefresh = CountDownLatch(1)
        withInputMode(releaseRefresh) {
            val fixture = openImageFromLaunchSearch()
            val query = tag("chat_search_query")
            val opened = node(row(fixture.image.title))
            fixture.removedCatalogIds = setOf(fixture.image.id)
            fixture.beforeCatalog = { req ->
                if (req.requestUrl?.queryParameter("keyword") == "launch")
                    releaseRefresh.waitOrFail()
            }
            backToArtifacts()
            query.assertTextContains("launch")
            opened.assertIsFocused()
            val expected =
                if (moveFocusToSearch) query.focus().assertIsFocused()
                else text(fixture.slides.title)
            releaseRefresh.countDown()
            awaitRemovedFromCatalog(fixture.image.id, ArtifactQuery(keyword = "launch"))
            opened.assertDoesNotExist()
            expected.assertIsFocused()
        }
    }

    private fun openImageFromLaunchSearch(): ArtifactApiFixture {
        val fixture = installAndOpen(openHub = true)
        val query = search("launch")
        awaitText(fixture.image.title)
        text(fixture.image.title).focus().press(Key.Enter)
        waitTag("artifact_image_toolbar")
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
    fun closingAWidePreviewRestoresTheOpeningRowAndViewport() =
        withInputMode(restoreQualifiers = true) {
            val fixture =
                installAndOpen(openHub = true, extraFiles = 12, awaitItem = { it.checklist.title })
            val list = tag("artifact_list")
            val openingItem = fixture.allItems.first { it.title == "Launch reference 6" }
            val openingRow = row(openingItem.title)
            list.performScrollToNode(openingRow)
            val opened = node(openingRow)
            opened.focus()
            val openingBounds = opened.bounds()
            opened.press(Key.Enter)
            tag("artifact_preview_title").assertTextContains(openingItem.title)
            list.performScrollToNode(hasText(fixture.checklist.title))
            opened.assertDoesNotExist()
            backToArtifacts()
            opened.assertIsDisplayed().assertIsFocused()
            assertEquals(openingBounds, opened.bounds())
            opened.press(Key.Enter)
            fixture.removedCatalogIds =
                fixture.allItems.drop(1).takeWhile { it != openingItem }.map { it.id }.toSet()
            resumeArtifactRoute()
            waitUntilMainIdle("catalog refreshed without the removed rows", 10_000) {
                catalogItems().orEmpty().let { items ->
                    items.any { it.id == openingItem.id } &&
                        items.none { it.id in fixture.removedCatalogIds }
                }
            }
            list.performScrollToNode(hasText("Launch reference 12"))
            opened.assertDoesNotExist()
            RuntimeEnvironment.setQualifiers("en-rUS-w1180dp-h300dp")
            recreate()
            backToArtifacts()
            opened.assertIsDisplayed().assertIsFocused()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h520dp")
    fun returningToAPartlyVisibleNeighborKeepsTheCatalogPosition() = withInputMode {
        val fixture =
            installAndOpen(openHub = true, includeVideo = true, awaitItem = { it.checklist.title })
        val list = tag("artifact_list")
        val opened = text(fixture.image.title)
        list.performScrollToNode(hasText(fixture.image.title))
        opened.focus().press(Key.Enter)
        waitTag("artifact_image_toolbar")
        fixture.removedCatalogIds = setOf(fixture.image.id)
        resumeArtifactRoute()
        awaitRemovedFromCatalog(fixture.image.id)
        val neighbor = text(fixture.video.title)
        list.performScrollToNode(hasText(fixture.video.title))
        val viewportBottom = list.bounds().bottom
        val neighborBounds = neighbor.bounds()
        val visibleHeight = viewportBottom - neighborBounds.top
        list.scrollBy(with(compose.density) { (neighborBounds.height / 2 - visibleHeight).toPx() })
        val before = neighbor.assertIsDisplayed().bounds()
        assertTrue(before.top < viewportBottom && before.bottom > viewportBottom)
        backToArtifacts()
        neighbor.assertIsFocused()
        assertEquals(before, neighbor.bounds())
        opened.assertDoesNotExist()
        neighbor.press(Key.DirectionUp)
        text(fixture.slides.title).assertIsFocused().press(Key.DirectionDown)
        assertTrue(neighbor.assertIsFocused().bounds().bottom <= viewportBottom)
    }

    private fun verifyReturnAfterImageRemoval(
        recreateActivity: Boolean = false,
        removeAll: Boolean = false,
    ) = withInputMode {
        val fixture = installAndOpen(openHub = true)
        val query = search("launch")
        awaitText(fixture.image.title)
        val opened = text(fixture.image.title)
        opened.focus()
        fun openImage() {
            opened.press(Key.Enter)
            waitTag("artifact_image_toolbar")
        }
        openImage()
        backToArtifacts()
        opened.assertIsFocused()
        openImage()
        fixture.removedCatalogIds =
            if (removeAll) fixture.allItems.map { it.id }.toSet() else setOf(fixture.image.id)
        if (recreateActivity) {
            recreate()
            waitTag("artifact_image_toolbar")
        } else resumeArtifactRoute()
        awaitRemovedFromCatalog(fixture.image.id, ArtifactQuery(keyword = "launch"))
        backToArtifacts()
        query.assertTextContains("launch").assertIsNotFocused()
        opened.assertDoesNotExist()
        val target =
            (if (removeAll) hasTestTag("search_type_Artifacts")
            else hasText(fixture.slides.title)) and isFocused()
        waitExists(target)
        node(target).assertIsDisplayed().apply { if (!removeAll) assertHeightIsAtLeast(72.dp) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactCatalogReadRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun refreshedCatalogReplacesTheThumbnailWithoutMovingTheRow() {
        val fixture = ArtifactApiFixture(app.fixture)
        val original = Color.rgb(220, 190, 164)
        val replacement = Color.BLUE
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.imageResponse = {
            requested.countDown()
            release.waitOrFail()
            MockResponse().setBody(Buffer().write(fixture.sampleImage(replacement)))
        }
        installAndOpen(fixture, openHub = true, awaitItem = { it.image.title })
        val row = node(row(fixture.image.title))
        val bounds = row.bounds()
        fun thumbnailColor(): Int {
            val image = row.captureToImage().toPixelMap()
            return with(compose.density) { image[36.dp.roundToPx(), 36.dp.roundToPx()].toArgb() }
        }
        withLatch(release) {
            compose.waitUntil(5_000) { thumbnailColor() == original }
            val replacementUrl = app.fixture.server.url("/artifact-bytes/image-preview").toString()
            fixture.imageThumbnailUrl = replacementUrl
            resumeArtifactRoute()
            waitUntilMainIdle("replacement thumbnail in refreshed catalog", 5_000) {
                catalogItems()?.firstOrNull { it.id == fixture.image.id }?.thumbnail ==
                    replacementUrl
            }
            waitUntilMainIdle("replacement thumbnail request", 5_000) { requested.count == 0L }
            val fallback = thumbnailColor()
            assertTrue(fallback != original && fallback != replacement)
            assertEquals(bounds, row.bounds())
            release.countDown()
            compose.waitUntil(5_000) { thumbnailColor() == replacement }
            assertEquals(bounds, row.bounds())
            fixture.imageThumbnailUrl = null
            resumeArtifactRoute()
            compose.waitUntil(5_000) { thumbnailColor() == fallback }
            assertEquals(bounds, row.bounds())
        }
    }

    @Test
    fun uncachedFiltersStartTheirOwnSkeletonDelay() {
        val release = CountDownLatch(1)
        installAndOpen { removedCatalogIds = setOf(slides.id) }
        holdPath("/api/artifacts/catalog", release)
        val skeletons = compose.onAllNodes(hasTestTag("artifact_row_skeleton"))
        tag("workspace_search_entry").performClick()
        val artifacts = tag("search_type_Artifacts").performScrollTo()
        manualClock(release) {
            artifacts.performClick()
            advanceFrame()
            advance(144)
            assertFalse(hasSkeletons())
            fun pickFilter(label: String) {
                tag("artifact_type_filter").performClick()
                advanceFrame()
                node(hasText(label) and hasAnyAncestor(isPopup())).performClick()
                advanceFrame()
            }
            pickFilter("Images")
            advance(144)
            assertFalse(hasSkeletons())
            advance(144)
            assertTrue(hasSkeletons())
            val search = tag("chat_search_bar").bounds()
            val placeholder = skeletons[0].bounds()
            assertEquals(16.dp, placeholder.left)
            assertEquals(search.right, placeholder.right)
            pickFilter("Presentations")
            assertFalse(hasSkeletons())
            advance(288)
            assertTrue(hasSkeletons())
        }
        awaitText("No artifacts of this type")
        assertFalse(hasSkeletons())
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun catalogSkeletonReservesRoomForLargeText() {
        val scale = RuntimeEnvironment.getFontScale()
        val releaseCatalog = CountDownLatch(1)
        val fixture = installFixture { beforeCatalog = { releaseCatalog.waitOrFail() } }
        try {
            RuntimeEnvironment.setFontScale(2f)
            recreate()
            compose.activityRule.scenario.onActivity {
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            compose.waitUntil(5_000) { hasSkeletons() }
            val first =
                compose
                    .onAllNodes(hasTestTag("artifact_row_skeleton"))[0]
                    .assertIsDisplayed()
                    .bounds()
            assertTrue("Large-font skeleton height was ${first.height}", first.height > 80.dp)
            releaseCatalog.countDown()
            awaitText(fixture.checklist.title)
            assertFalse(hasSkeletons())
        } finally {
            releaseCatalog.countDown()
            RuntimeEnvironment.setFontScale(scale)
        }
    }

    @Test
    fun firstCatalogReadRespectsRetryAfterAndReportsExhaustedRetries() {
        val release = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        val attempts = CopyOnWriteArrayList<Long>()
        val fixture = installAndOpen()
        val respond =
            interceptPath("/api/artifacts/catalog") { _, _ ->
                attempts.add(SystemClock.uptimeMillis())
                when (attempts.size) {
                    1 -> statusResponse(503, "4").also { release.await() }
                    2 -> statusResponse(503).also { releaseRetry.await() }
                    else -> statusResponse(503)
                }
            }
        val failureText = "Couldn’t load"
        withLatch(release, releaseRetry) {
            openArtifactsHub()
            waitUntilMainIdle(10_000) { attempts.size == 1 && hasSkeletons() }
            text(failureText).assertDoesNotExist()
            release.countDown()
            compose.waitThroughRetries {
                assertTrue(hasSkeletons())
                attempts.size == 2
            }
        }
        compose.waitForRetryError(failureText)
        desc("Search artifacts").assertIsDisplayed()
        assertFalse(hasSkeletons())
        assertEquals(3, attempts.size)
        assertTrue(attempts[1] - attempts[0] >= 4_000)
        assertTrue(attempts[2] - attempts[1] >= 3_000)
        val bounds = tag("artifact_read_failure").assertIsDisplayed().bounds()
        val label = text(failureText).assertIsDisplayed().assertPoliteLiveRegion().bounds()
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
        val fixture = installFixture { removedCatalogIds = allItems.map { it.id }.toSet() }
        installSecondChat(fixture.sourceTitle, "Related conversation")
        val communication = CountDownLatch(1)
        val related = AtomicBoolean()
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/relations/children" ->
                    jsonResponse("""{"items":[]}""")
                "/api/chat-threads/$CHAT_PERSONAL/relations/communications" -> {
                    communication.await()
                    val items =
                        if (related.get())
                            """{"threadId":"$CHAT_IN_PROJECT","title":"Related conversation","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}"""
                        else ""
                    jsonResponse("""{"items":[$items]}""")
                }
                else -> respond(request)
            }
        }
        val art = tag("content-empty-illustration")
        withLatch(communication) {
            app.responseGate.countDown()
            openChatResources(fixture.sourceTitle)
            awaitText("No artifacts yet")
            art.assertDoesNotExist()
        }
        awaitText("No chat resources yet")
        art.assertIsDisplayed()
        related.set(true)
        realtime.invalidate()
        awaitText("Related chats")
        assertShown("Related conversation", "No artifacts yet")
        art.assertDoesNotExist()
    }

    @Test
    fun chatResourcesRestartsItsSkeletonDelayWhenTheReadIsReplaced() {
        val release = CountDownLatch(1)
        val fixture = installAndOpen()
        holdPath("/api/artifacts/catalog", release)
        withLatch(release) {
            openChatResources(fixture.sourceTitle)
            val catalog = chatCatalog
            waitUntilMainIdle(5_000) { catalog.value.initialReadRound != null }
            manualClock {
                advance(320)
                assertTrue(hasSkeletons())
                val firstRound = catalog.value.initialReadRound
                realtime.invalidate(ChatChanges(artifactThreads = setOf(CHAT_PERSONAL)))
                waitUntilMainIdle(5_000) {
                    catalog.value.initialReadRound?.let { it !== firstRound } == true
                }
                advanceFrame()
                assertFalse(hasSkeletons())
            }
        }
        awaitText(fixture.summary.title)
        assertFalse(hasSkeletons())
    }

    @Test
    fun workspaceRefreshFeedbackFollowsTheActiveFilter() {
        val fixture =
            installAndOpen(openHub = true, includeVideo = true, awaitItem = { it.summary.title })
        val failRefresh = AtomicBoolean(true)
        interceptPath("/api/artifacts/catalog") { request, respond ->
            if (failRefresh.getAndSet(false)) statusResponse(400) else respond(request)
        }
        resumeArtifactRoute()
        awaitText(REFRESH_FAILURE)
        text(fixture.summary.title).assertIsDisplayed()
        tag("artifact_refresh_feedback").assertIsDisplayed()
        advance(5_500L)
        text(REFRESH_FAILURE).assertDoesNotExist()
        failRefresh.set(true)
        resumeArtifactRoute()
        awaitText(REFRESH_FAILURE)
        selectArtifactFilter("Presentations")
        awaitText(fixture.slides.title)
        assertArtifactFilterSelected("Presentations")
        text(REFRESH_FAILURE).assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactCatalogAccessRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h380dp")
    fun chatResourcesResumesTheSameFailedPageAndEvictsOnConfirmedRevocation() {
        val fixture = installFixture { pageSize = 3 }
        val deny = AtomicBoolean(false)
        val releaseFailure = CountDownLatch(1)
        val appendRequests = interceptFirstAppendFailure("3", releaseFailure, deny)
        app.responseGate.countDown()
        val retained = text(fixture.site.title)
        val before =
            withLatch(releaseFailure) {
                openChatResources(fixture.sourceTitle)
                awaitText(fixture.summary.title)
                val chatResources = chatCatalog
                val list = tag("chat_resources_list")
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
                    axis.value().let { it > 0f && it == axis.maxValue() }
                }
                retained.assertIsDisplayed().bounds()
            }
        assertAppendFailureResumes(before, retained, appendRequests, fixture.slides.title)
        deny.set(true)
        realtime.invalidate(ChatChanges(artifactThreads = setOf(CHAT_PERSONAL)))
        val firstReadError = "You don’t have access to this artifact catalog"
        awaitText(firstReadError)
        assertInitialReadFeedback(firstReadError)
        text(fixture.summary.title).assertDoesNotExist()
        val cache = ready.chats.cache
        waitUntilMainIdle(10_000) {
            runBlocking { cache.loadArtifactCatalog(CHAT_PERSONAL) == null }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h560dp")
    fun workspaceKeepsTheRetainedPageAndResumesItsFailedCursor() {
        val releaseFailure = CountDownLatch(1)
        val fixture = installAndOpen { pageSize = 4 }
        val appendRequests = interceptFirstAppendFailure("4", releaseFailure)
        val retained = text(fixture.slides.title)
        val before =
            withLatch(releaseFailure) {
                openArtifactsHub()
                awaitText(fixture.summary.title)
                val list = tag("artifact_list")
                list.performScrollToNode(hasTestTag("artifact_row_skeleton"))
                list.scrollBy(500f)
                retained.assertIsDisplayed().bounds()
            }
        assertAppendFailureResumes(before, retained, appendRequests, fixture.image.title)
    }

    private fun interceptFirstAppendFailure(
        cursor: String,
        release: CountDownLatch,
        deny: AtomicBoolean? = null,
    ): AtomicInteger {
        val requests = AtomicInteger()
        interceptPath("/api/artifacts/catalog") { request, respond ->
            when {
                deny?.get() == true -> statusResponse(403)
                request.requestUrl?.queryParameter("cursor") == cursor &&
                    requests.incrementAndGet() == 1 -> {
                    release.waitOrFail()
                    statusResponse(400)
                }
                else -> respond(request)
            }
        }
        return requests
    }

    private fun assertAppendFailureResumes(
        before: DpRect,
        retained: SemanticsNodeInteraction,
        appendRequests: AtomicInteger,
        resumedTitle: String,
    ) {
        val notice = "Couldn’t load more"
        awaitText(notice)
        assertEquals(before, retained.bounds())
        assertEquals(12.dp, text(notice).bounds().top - before.bottom)
        assertEquals(1, appendRequests.get())
        resumeArtifactRoute()
        awaitText(resumedTitle)
        assertEquals(2, appendRequests.get())
        assertEquals(before, retained.bounds())
        text(notice).assertDoesNotExist()
    }

    @Test
    fun chatResourcesClosesAnOpenPreviewWhenConversationAccessIsLost() {
        val fixture = installAndOpen(openResources = true, clickItem = { it.summary.title })
        awaitText(fixture.summary.title)
        desc("Back to chat resources").assertIsDisplayed()
        app.fixture.historyDetail = { statusResponse(403) }
        compose.runOnIdle { ready.chats.history.invalidateDetail(CHAT_PERSONAL) }
        val unavailable = "This conversation was deleted or is unavailable."
        awaitText(unavailable)
        assertInitialReadFeedback(unavailable)
        text(fixture.summary.title).assertDoesNotExist()
        desc("Back to chat resources").assertDoesNotExist()
        desc("Back").assertIsDisplayed()
    }

    @Test
    fun chatResourcesRechecksAnOpenCatalogAfterRealtimeResync() {
        val removed = AtomicBoolean(false)
        val fixture = installAndOpen(openResources = true, awaitItem = { it.summary.title })
        interceptPath("/api/artifacts/catalog") { request, respond ->
            if (removed.get()) jsonResponse("""{"artifacts":[],"nextCursor":null}""")
            else respond(request)
        }
        removed.set(true)
        realtime.invalidate()
        awaitText("No chat resources yet")
        tag("content-empty-illustration").assertIsDisplayed()
        text(fixture.summary.title).assertDoesNotExist()
    }

    private fun assertInitialReadFeedback(text: String) {
        val feedback = text(text).assertIsDisplayed().assertPoliteLiveRegion()
        val label = feedback.bounds()
        val area = tag("artifact_read_error_area").bounds()
        assertEquals(16.dp, label.left - area.left)
        assertEquals(16.dp, area.right - label.right)
        assertEquals(24.dp, label.top - area.top)
        feedback.assertTypography(14.sp, 20.sp)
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
        installSecondChat(fixture.sourceTitle, "Handoff conversation")
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/relations/children" ->
                    jsonResponse(
                        """{"items":[{"id":"$CHAT_PERSONAL","threadId":"$CHAT_IN_PROJECT","title":"Original title","status":"idle","sourceRunId":"$CHAT_PERSONAL","createdAt":"2026-01-01T00:00:00Z"}]}""",
                    )
                "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                    if (communicationStatus.get() != 200) statusResponse(communicationStatus.get())
                    else
                        jsonResponse(
                            """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Handoff conversation","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                        )
                else -> respond(request)
            }
        }
    }

    @Test
    fun hubVideoSourceChatBackWaitsForCommitBeforeRetryingThePoster() {
        val reads = AtomicInteger()
        val details = AtomicInteger()
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.video.id}" -> {
                    details.incrementAndGet()
                    val detail = JSONObject(checkNotNull(respond(request)?.getBody()).readUtf8())
                    detail.put("sourceChatThreadId", CHAT_PERSONAL)
                    detail.getJSONObject("file").put("previewImageUrl", "/artifacts/poster0001.png")
                    jsonResponse(detail.toString())
                }
                "/api/artifact-references/poster0001.png" ->
                    statusResponse(404).also { reads.incrementAndGet() }
                else -> respond(request)
            }
        }
        openFilteredItem(fixture, "Files", fixture.video.title)
        waitExists(hasContentDescription("Play"))
        waitUntilMainIdle("initial poster request", 8_000) { reads.get() > 0 }
        openArtifactActions()
        clickAfter("View source conversation")
        val chat = tag("conversation").assertIsDisplayed()
        val before = reads.get()
        val beforeDetails = details.get()
        PredictiveBackGesture(compose).apply {
            assertSlides(chat)
            desc("Play", useUnmergedTree = true).assertExists()
            cancel()
            chat.assertIsDisplayed()
            assertEquals(before, reads.get())
            assertSlides(chat)
            assertEquals(before, reads.get())
            assertEquals(beforeDetails, details.get())
            commit()
        }
        desc("Play").assertIsDisplayed()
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
        text("Original title").assertDoesNotExist()
        text("Handoff conversation").assertHeightIsAtLeast(56.dp).performClick()
        tag("chat_artifact_resources").assertDoesNotExist()
        val chat = tag("conversation").assertIsDisplayed()
        val underlay = tag("chat_artifact_resources", useUnmergedTree = true)
        PredictiveBackGesture(compose).apply {
            assertSlides(chat)
            underlay.assertExists()
            tag("chat_artifact_resources").assertDoesNotExist()
            cancel()
            underlay.assertDoesNotExist()
            chat.assertIsDisplayed()
            assertSlides(chat)
            underlay.assertExists()
            commit()
        }
        awaitText("Related chats")
        text("Handoff conversation").assertIsDisplayed()
        communicationStatus.set(400)
        realtime.invalidate()
        val failure = "Couldn’t load related chats"
        awaitText(failure)
        node(hasText(failure) and hasAnyAncestor(hasTestTag("artifact_refresh_feedback")))
            .assertIsDisplayed()
        text("Handoff conversation").assertIsDisplayed()
        communicationStatus.set(403)
        realtime.invalidate()
        waitTextGone("Handoff conversation")
        awaitText("Related chats are no longer available")
        text("Handoff conversation").assertDoesNotExist()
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
        val firstRead = CountDownLatch(1)
        withInputMode(firstRead) {
            val command = "release-review"
            val requestCount = AtomicInteger()
            val workflowVisible = AtomicBoolean(true)
            val (artifacts, workflows) =
                setupWorkflowResources("   ", seedTitle = "   ") { request, respond ->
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
            assertEquals(0, requestCount.get())
            openChatResources(artifacts.sourceTitle)
            awaitSyncing { requestCount.get() == 1 }
            awaitText(artifacts.slides.title)
            val list = tag("chat_resources_list")
            list.performScrollToNode(hasText("Workflows"))
            node(hasText("Workflows") and hasClickAction()).assertIsDisplayed()
            desc("Syncing chat resources").assertIsDisplayed()
            firstRead.countDown()
            awaitText(command)
            node(hasText("Workflows") and hasClickAction()).assertDoesNotExist()
            text("Historical workflow title").assertDoesNotExist()
            // Measure after the independent related-chats section has settled.
            val chatResources = chatCatalog
            waitUntilMainIdle(10_000) {
                val related = chatResources.value.relatedChats.confirmed
                related?.created != null && related.communicating != null
            }
            val workflowRow = hasText(command) and hasAnyAncestor(hasTestTag("chat_resources_list"))
            list.performScrollToNode(hasText(command))
            val row = node(workflowRow)
            val bounds = row.focus().assertIsFocused().bounds()
            val listBounds = list.bounds()
            assertEquals(listBounds.left + 16.dp, bounds.left)
            assertEquals(listBounds.right - 16.dp, bounds.right)
            row.performClick()
            awaitText(workflows.ruleTitle)
            tag("workflow_tab_automations").assertIsSelected()
            back()
            waitExists(workflowRow and isFocused())
            assertEquals(bounds, row.assertIsFocused().bounds())
            workflowVisible.set(false)
            realtime.invalidate()
            waitTextGone(command)
            list.performScrollToNode(hasText("Slack"))
            text("Slack").assertIsDisplayed()
            text("Workflows and automations").assertDoesNotExist()
        }
    }

    @Test
    @Config(application = ArtifactWorkflowResourcesApplication::class)
    fun workflowResourcesRecheckAfterResyncDuringAnOlderRead() {
        val workflowVisible = AtomicBoolean(true)
        val workflowReads = AtomicInteger()
        val releaseFirstRead = CountDownLatch(1)
        val forbidden = """{"error":{"code":"FORBIDDEN","message":"Workflows unavailable"}}"""
        val (artifacts, workflows) =
            setupWorkflowResources("Weekly release workflow", "Weekly release workflow") { req, resp
                ->
                if (req.requestUrl?.encodedPath == "/api/workflows") {
                    val res =
                        if (workflowVisible.get()) resp(req)
                        else jsonResponse(forbidden).setResponseCode(403)
                    if (workflowReads.incrementAndGet() == 1) releaseFirstRead.await()
                    res
                } else resp(req)
            }
        withLatch(releaseFirstRead) {
            openChatResources(artifacts.sourceTitle)
            awaitSyncing { workflowReads.get() == 1 }
            awaitText(artifacts.summary.title)
            tag("chat_resources_list").performScrollToNode(hasText(workflows.releaseTitle))
            text(workflows.releaseTitle).assertIsDisplayed()
            val artifactReads = artifacts.catalogScopes.size
            workflowVisible.set(false)
            realtime.invalidate()
            compose.waitUntil(10_000) {
                hasAny(hasTestTag("chat_resources_list")) &&
                    artifacts.catalogScopes.size > artifactReads
            }
            assertEquals(1, workflowReads.get())
            releaseFirstRead.countDown()
            waitTextGone(workflows.releaseTitle)
            assertEquals(2, workflowReads.get())
            text("Slack").assertIsDisplayed()
        }
    }

    @Test
    @Config(application = ArtifactWorkflowResourcesApplication::class)
    fun resourcesQueuesRefreshFailuresAndRetiresDisplayedFeedbackOnPreview() {
        val releaseArtifacts = CountDownLatch(1)
        val releaseRelated = CountDownLatch(1)
        withLatch(releaseArtifacts, releaseRelated) {
            val failing = AtomicBoolean(false)
            val (artifacts, workflows) =
                setupWorkflowResources("Weekly release workflow") { request, respond ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog" ->
                            if (failing.get())
                                statusResponse(400).also { releaseArtifacts.waitOrFail() }
                            else respond(request)
                        "/api/workflows" ->
                            if (failing.get()) statusResponse(400) else respond(request)
                        "/api/chat-threads/$CHAT_PERSONAL/relations/children" ->
                            jsonResponse("""{"items":[]}""")
                        "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                            if (failing.get())
                                statusResponse(400).also { releaseRelated.waitOrFail() }
                            else jsonResponse("""{"items":[]}""")
                        else -> respond(request)
                    }
                }
            openChatResources(artifacts.sourceTitle)
            awaitText(artifacts.summary.title)
            val catalog = chatCatalog
            waitIdle(8_000) {
                val state = catalog.value
                state.workflows.confirmedIds == setOf(WORKFLOW_RELEASE) &&
                    state.relatedChats.confirmed?.communicating != null &&
                    state.reading == null
            }
            val host = hasAnyAncestor(hasTestTag("artifact_refresh_feedback"))
            val workflowFailure = "Couldn’t load related workflows"
            val relatedFailure = "Couldn’t load related chats"
            failing.set(true)
            realtime.invalidate()
            waitExists(hasText(workflowFailure) and host, 8_000)
            releaseArtifacts.countDown()
            waitIdle(8_000) { catalog.value.refreshFailure != null }
            text(workflowFailure).assertIsDisplayed()
            text(REFRESH_FAILURE).assertDoesNotExist()
            advance(5_500)
            waitExists(hasText(REFRESH_FAILURE) and host, 8_000)
            tag("chat_resources_list").performScrollToNode(hasText(workflows.releaseTitle))
            text(workflows.releaseTitle).assertIsDisplayed()
            tag("chat_resources_list").performScrollToNode(hasText(artifacts.summary.title))
            text(artifacts.summary.title).performClick()
            val back = desc("Back to chat resources").assertIsDisplayed()
            releaseRelated.countDown()
            waitIdle(8_000) { catalog.value.relatedChats.refreshFailure != null }
            back.performClick()
            waitExists(hasText(relatedFailure) and host, 8_000)
            assertMissing(workflowFailure, REFRESH_FAILURE)
            failing.set(false)
            realtime.invalidate()
            waitGone(hasText(relatedFailure), 8_000)
            text("Related chats").assertDoesNotExist()
        }
    }

    private fun setupWorkflowResources(
        releaseTitle: String,
        seedTitle: String? = null,
        onCommand: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
    ): Pair<ArtifactApiFixture, WorkflowApiFixture> {
        val artifacts = installFixture()
        val workflows =
            WorkflowApiFixture(chats = app.fixture).apply { this.releaseTitle = releaseTitle }
        interceptCommands(onCommand)
        installAutomationHistory()
        app.responseGate.countDown()
        if (seedTitle != null) {
            awaitText(artifacts.sourceTitle)
            seedAutomationResources(seedTitle)
        }
        return artifacts to workflows
    }

    private fun awaitSyncing(condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            hasAny(hasContentDescription("Syncing chat resources")) && condition()
        }

    private fun seedAutomationResources(workflowTitle: String) = runBlocking {
        val store = ready.chats.cache
        val checkpoint =
            ConversationHistorySync(app.fixture.service).synchronize(CHAT_PERSONAL, null)
        val now = System.currentTimeMillis()
        store.saveHistory(checkpoint, now)
        val resources =
            ConfirmedWorkflowResources(
                listOf(WorkflowResource(WORKFLOW_RELEASE, workflowTitle)),
                now - 11 * 60_000,
            )
        store.saveWorkflowResources(CHAT_PERSONAL, resources)
    }

    private fun installAutomationHistory() {
        val before = app.fixture.historyRows
        app.fixture.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"Historical workflow title"},{"type":"source","kind":"slack"}]}}"""
        val launch = historyEventWire(HISTORY_RUN, 1, type = "input.automation", payload = payload)
        val completed = historyEventWire(type = "run.completed", payload = "null")
        app.fixture.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) before(request)
            else {
                val rows =
                    if ((url.queryParameter("sinceSeqId")?.toLong() ?: 0L) == 0L)
                        "$launch,$completed"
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
        awaitText(REFRESH_FAILURE)
        val row = text(fixture.summary.title)
        row.performClick()
        val back = desc("Back to artifacts").assertIsDisplayed()
        text(REFRESH_FAILURE).assertDoesNotExist()
        back.performClick()
        row.assertIsDisplayed().assertIsFocused()
        text(REFRESH_FAILURE).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun splitPreviewKeepsTheNoticeInTheStillVisibleCatalog() {
        val fixture = openCatalog()
        failCatalogRefresh()
        awaitText(REFRESH_FAILURE)
        text(fixture.summary.title).performClick()
        desc("Back to artifacts").assertIsDisplayed()
        text(REFRESH_FAILURE).assertIsDisplayed()
    }

    @Test
    fun resourceListWaitsForBackToCommitBeforePaging() {
        val fixture =
            installAndOpen(openResources = true, clickItem = { it.summary.title }) {
                pageSize = 2
                removedCatalogIds = setOf(site.id, slides.id)
            }
        val preview = desc("Back to chat resources")
        awaitText("Preview only", partial = true)
        // A refresh adds a second page while the file covers the list.
        val catalog = chatCatalog
        fixture.removedCatalogIds = emptySet()
        realtime.invalidate()
        waitUntilMainIdle(10_000) { catalog.value.page?.nextCursor == "2" }
        val nextPage = CHAT_PERSONAL to "2"
        PredictiveBackGesture(compose).apply {
            assertSlides(preview)
            tag("chat_resources_list", useUnmergedTree = true).assertExists()
            cancel()
            preview.assertIsDisplayed()
            assertTrue(nextPage !in fixture.catalogScopes)
            assertSlides(preview)
            compose.runOnIdle {
                assertNull(catalog.value.reading)
                assertEquals("2", catalog.value.page?.nextCursor)
            }
            commit()
        }
        awaitText(fixture.slides.title)
        assertEquals(1, fixture.catalogScopes.count { it == nextPage })
    }

    @Test
    fun resourcesFailureWhileCoveredIsAnnouncedWhenTheListReturns() {
        val fixture = installAndOpen(openResources = true, awaitItem = { it.summary.title })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        withLatch(release) {
            failCatalogRefresh {
                entered.countDown()
                release.await()
            }
            waitUntilMainIdle(5_000) { entered.count == 0L }
            text(fixture.summary.title).performClick()
            val back = desc("Back to chat resources").assertIsDisplayed()
            release.countDown()
            waitUntilMainIdle(5_000) { chatCatalog.value.refreshFailure != null }
            advance(5_500)
            text(REFRESH_FAILURE).assertDoesNotExist()
            back.performClick()
            text(fixture.summary.title).assertIsDisplayed().assertIsFocused()
            awaitText(REFRESH_FAILURE)
        }
    }

    private fun openCatalog() = installAndOpen(openHub = true, awaitItem = { it.summary.title })

    private fun failCatalogRefresh(beforeResponse: () -> Unit = {}) {
        val fail = AtomicBoolean(true)
        interceptPath("/api/artifacts/catalog") { request, respond ->
            if (fail.getAndSet(false)) {
                beforeResponse()
                statusResponse(400)
            } else respond(request)
        }
        resumeArtifactRoute()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactChatResourcesCatalogCacheRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun staleChatResourcesRestoreWhileSyncingAndRefreshFailureKeepsRows() {
        val fixture = installAndOpen()
        val item = ArtifactItem(fixture.summary.id, fixture.summary.title, ArtifactKind.File, 1_000)
        val cache = ready.chats.cache
        val refreshing = desc("Syncing chat resources")
        val resource = text(item.title)
        val (resourceBounds, _) =
            openSeededWithFailedRefresh(fixture, listOf(item), ageMinutes = 11) {
                awaitText(item.title)
                refreshing.assertIsDisplayed()
                val progress = refreshing.bounds()
                val bounds = resource.bounds()
                assertTrue(progress.bottom <= bounds.top)
                bounds
            }
        awaitText(REFRESH_FAILURE)
        resource.assertIsDisplayed()
        assertEquals(resourceBounds, resource.bounds())
        val pane = tag("chat_resources_list").bounds()
        val snackbar = tag("artifact_refresh_feedback").bounds()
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
                fresh.waitOrFail(15)
            } else continuation.add(cursor to direction)
        }
        installAndOpen(fixture)
        val cached =
            ArtifactItem(fixture.checklist.id, fixture.checklist.title, ArtifactKind.File, 1_000)
        seedChatCatalog(listOf(cached), ageMinutes = 1, cursor = "1")
        withLatch(fresh) {
            openChatResources(fixture.sourceTitle)
            clickAfter(fixture.checklist.title)
            val current =
                hasContentDescription(fixture.checklist.title) and hasCustomAction("Next item")
            waitExists(current, 8_000)
            assertEquals(listOf("1" to null), continuation.toList())
            val action = node(current).customActions().single { it.label == "Next item" }
            compose.runOnIdle { assertTrue(action.action()) }
            awaitText("Positioning:", partial = true)
            tag("artifact_preview_scope_title").assertTextEquals("Chat resources")
        }
    }

    @Test
    fun recentlyConfirmedEmptyChatCatalogRemainsVisibleThroughRefreshFailure() {
        val fixture = installAndOpen()
        val empty = "No chat resources yet"
        val art = tag("content-empty-illustration")
        val (_, respond) =
            openSeededWithFailedRefresh(fixture, emptyList(), ageMinutes = 9) {
                awaitText(empty)
                art.assertIsDisplayed()
                desc("Syncing chat resources").assertDoesNotExist()
                assertFalse(hasSkeletons())
            }
        awaitText(REFRESH_FAILURE)
        text(empty).assertIsDisplayed()
        art.assertIsDisplayed()
        tag("artifact_refresh_feedback").assertIsDisplayed()
        app.fixture.commandResponse = respond
        resumeArtifactRoute()
        awaitText(fixture.summary.title)
        assertMissing(empty, REFRESH_FAILURE)
        art.assertDoesNotExist()
    }

    private fun <T> openSeededWithFailedRefresh(
        fixture: ArtifactApiFixture,
        items: List<ArtifactItem>,
        ageMinutes: Int,
        whilePending: () -> T,
    ): Pair<T, (RecordedRequest) -> MockResponse?> {
        seedChatCatalog(items, ageMinutes = ageMinutes)
        val release = CountDownLatch(1)
        val respond = failPath("/api/artifacts/catalog", 400, latch = release)
        return withLatch(release) {
            openChatResources(fixture.sourceTitle)
            whilePending()
        } to respond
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
        val confirmed =
            ConfirmedArtifactCatalog(
                ArtifactPage(items, cursor),
                System.currentTimeMillis() - ageMinutes * 60_000L,
            )
        runBlocking {
            ready.chats.cache.saveArtifactCatalog(CHAT_PERSONAL, confirmed, appendedTo = null)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactCatalogRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun emptyCatalogActionsRestoreFocusAndKeepTheSelectedTypeWhenClearing() = withInputMode {
        val fixture =
            installAndOpen(openHub = true, awaitItem = { it.checklist.title }) {
                removedCatalogIds = setOf(slides.id)
            }
        selectArtifactFilter("Files")
        val query = search("no matching artifact")
        awaitText("No matching artifacts")
        val title = text("No matching artifacts", useUnmergedTree = true).bounds()
        val list = tag("artifact_list").bounds()
        val art = tag("content-empty-illustration").assertIsDisplayed().bounds()
        assertEquals(list.cx, title.cx, 1f)
        assertEquals(16f, (title.top - art.bottom).value, 1f)
        clickCatalogEmptyAction("Clear keyword")
        awaitText(fixture.checklist.title)
        query.assertIsFocused()
        assertEquals("", query.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertArtifactFilterSelected("Files")
        text("Yesterday").assertIsDisplayed()
        selectArtifactFilter("Presentations")
        awaitText("No artifacts of this type")
        clickCatalogEmptyAction("Show all")
        awaitText(fixture.checklist.title)
        assertArtifactFilterSelected("All")
        tag("artifact_type_filter").assertIsFocused()
    }

    private fun clickCatalogEmptyAction(label: String) {
        val action = text(label).assertHeightIsAtLeast(48.dp)
        val text = text(label, useUnmergedTree = true)
        text.assertTypography(14.sp, 20.sp, FontWeight.Medium)
        val bounds = action.bounds()
        val labelBounds = text.bounds()
        val startInset = labelBounds.left - bounds.left
        val endInset = bounds.right - labelBounds.right
        assertTrue(startInset >= 12.dp && endInset >= 12.dp)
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
    fun wideCatalogRevealsKeyboardFiltersAndKeepsFocusOnTheActivatedResult() =
        withInputMode(fontScale = 1.5f) {
            val fixture =
                installAndOpen(
                    openHub = true,
                    includeVideo = true,
                    awaitItem = { it.checklist.title },
                )
            selectArtifactFilter("Presentations")
            awaitText(fixture.slides.title)
            val query = tag("chat_search_query")
            query.focus().performTextReplacement("launch")
            query.assertTextContains("launch")
            awaitDebouncedCatalogSearch(
                ArtifactQuery(ArtifactFilter.Presentations, "launch"),
                "catalog shows the committed presentation search",
            ) {
                it.page?.items?.singleOrNull()?.id == fixture.slides.id && it.reading == null
            }
            val row = node(hasText(fixture.slides.title) and hasClickAction())
            row.focus().press(Key.Enter)
            awaitUrl(::loadedWebsiteUrl)
            row.assertIsFocused().assertIsSelected()
            query.performTextReplacement("")
            selectArtifactFilter("All")
            awaitText(fixture.checklist.title)
            desc(fixture.slides.title).assertExists()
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
            withLatch(refresh) {
                backToArtifacts()
                assertArtifactFilterSelected("Presentations")
                query.assertTextContains("launch")
                row.assertIsFocused()
            }
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun catalogUsesTheDesignedDateSpacingAndRowAlignment() {
        val fixture = installAndOpen(openHub = true, awaitItem = { it.checklist.title })
        val first = text(fixture.checklist.title).bounds()
        val title = text(fixture.checklist.title, useUnmergedTree = true).bounds()
        val today = text("Today").assertIsDisplayed().bounds()
        val filtersNode = tag("search_type_Artifacts")
        val filters = filtersNode.bounds()
        val filtersTouchBottom =
            with(compose.density) {
                filtersNode.fetchSemanticsNode().touchBoundsInRoot.bottom.toDp()
            }
        assertEquals(32.dp, filters.height)
        assertEquals(8.dp, today.top - filtersTouchBottom)
        assertEquals(16.dp, today.top - filters.bottom)
        val nextDay = text("Yesterday").assertIsDisplayed().bounds()
        val slidesDay = text(olderArtifactHeading(fixture.slides)).assertIsDisplayed().bounds()
        val imageDay = text(olderArtifactHeading(fixture.image)).assertIsDisplayed().bounds()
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
            val fixture = installAndOpen(openHub = true, awaitItem = { it.checklist.title })
            text("Today").assertIsDisplayed()
            val requests = fixture.catalogQueries.size
            compose.runOnIdle {
                TimeZone.setDefault(zone(hours - 12))
                app.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            waitTextGone("Today")
            val yesterday = text("Yesterday").bounds()
            val row = text(fixture.checklist.title).bounds()
            assertTrue(row.top >= yesterday.bottom)
            assertEquals(requests, fixture.catalogQueries.size)
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstDisplayAndSourceReturnUseTheNativeCatalogAndReferenceAuthority() {
        val firstPage = CountDownLatch(1)
        val fixture = installFixture { beforeCatalog = { firstPage.await() } }
        app.responseGate.countDown()
        withLatch(firstPage) {
            awaitText(fixture.sourceTitle)
            assertTrue(fixture.catalogQueries.isEmpty())
            openArtifactsHub()
            tag("artifact_catalog").assertIsDisplayed()
            desc("Search artifacts").assertIsDisplayed()
            text(fixture.summary.title).assertDoesNotExist()
        }
        awaitText(fixture.summary.title)
        assertShown("Today", "Yesterday", olderArtifactHeading(fixture.slides))
        text(fixture.summary.title).assertHeightIsAtLeast(72.dp)
        tag("chat_search_query").performTextReplacement("Product launch")
        waitGone(hasText(fixture.checklist.title))
        awaitText(fixture.summary.title)
        text("Yesterday").assertIsDisplayed()
        text(fixture.summary.title).performClick()
        awaitText("Preview only", partial = true)
        tag("artifact_preview_title").assertTypography(22.sp, 28.sp, FontWeight.Normal)
        text("Save file").assertDoesNotExist()
        val sourceAction =
            tag("artifact_source_conversation")
                .assertHeightIsAtLeast(48.dp)
                .assert(hasContentDescription("View source conversation · ${fixture.sourceTitle}"))
        assertEquals(12.dp, sourceAction.bounds().left)
        assertEquals(48.dp, sourceAction.bounds().height)
        sourceAction.performClick()
        tag("conversation").assertIsDisplayed()
        backToPreview()
        awaitSource()
        backToArtifacts()
        awaitText(fixture.summary.title)
        text(fixture.checklist.title).assertDoesNotExist()
        assertTrue(fixture.catalogQueries.contains(null to "Product launch"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h360dp")
    fun compactCatalogRestoresTheScrolledSearchResultAfterPreview() = withInputMode {
        val fixture = installAndOpen(openHub = true, awaitItem = { it.checklist.title })
        val query = search("launch")
        waitGone(hasText(fixture.checklist.title))
        awaitText(fixture.summary.title)
        val image = text(fixture.image.title)
        val list = tag("artifact_list")
        text("Yesterday").assertIsDisplayed()
        val dateHeading = olderArtifactHeading(fixture.image)
        list.performScrollToNode(hasText(dateHeading))
        text(dateHeading).assertIsDisplayed()
        list.performScrollToNode(hasText(fixture.image.title))
        val imageClock =
            DateFormat.getTimeFormat(compose.activity)
                .format(Date.from(Instant.parse(fixture.image.date)))
        image.assertTextContains("Image · $imageClock")
        val rowBounds = image.focus().assertIsFocused().bounds()
        image.performClick()
        waitDesc(fixture.image.title)
        backToArtifacts()
        query.assertTextContains("launch").assertIsNotFocused()
        assertEquals(rowBounds, image.assertIsFocused().bounds())
    }

    private fun olderArtifactHeading(item: ArtifactApiFixture.Item): String {
        val zone = ZoneId.systemDefault()
        val day = Instant.parse(item.date).atZone(zone).toLocalDate()
        val skeleton = if (day.year == LocalDate.now(zone).year) "MMMd" else "yMMMd"
        val pattern = DateFormat.getBestDateTimePattern(Locale.US, skeleton)
        return day.format(DateTimeFormatter.ofPattern(pattern, Locale.US))
    }

    @Test
    fun touchBackFromAnArtifactKeepsTheDirectorySearchUnfocused() =
        withInputMode(touchMode = true) {
            val fixture = installAndOpen(openHub = true, awaitItem = { it.summary.title })
            text(fixture.summary.title).performClick()
            awaitText("Preview only", partial = true)
            backToArtifacts()
            tag("chat_search_query").assertIsNotFocused()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun openingTheSourceConversationLeavesFindAndBackRestoresThePreview() {
        val fixture = installAndOpen(openChat = true, awaitItem = { "Native history reply" })
        openChatAction("Find messages")
        val find = tag("conversation_find").assertIsDisplayed()
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        awaitSource()
        tag("artifact_source_conversation").performClick()
        find.assertDoesNotExist()
        text("Native history reply").assertIsDisplayed()
        openChatAction("Find messages")
        find.assertIsDisplayed()
        back()
        find.assertDoesNotExist()
        openChatAction("Chat resources")
        tag("chat_artifact_resources").assertIsDisplayed()
        back()
        tag("chat_artifact_resources").assertDoesNotExist()
        backToPreview()
        awaitSource()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun returningFromTheWorkspaceCatalogKeepsFindWithoutReplayingItsFocusRequests() {
        installAndOpen(openChat = true, awaitItem = { "Native history reply" })
        openChatAction("Find messages")
        val query = tag("conversation_find_query")
        query.assertIsFocused().performTextReplacement("Native history")
        waitExists(hasFindMatchCount(1))
        val backToWorkspace = desc("Back")
        openArtifactsHub()
        assertToolbarButtonSize("Back")
        backToWorkspace.performClick()
        query.assertTextContains("Native history").assertIsNotFocused()
        waitExists(hasFindMatchCount(1))
        val result = text("Native history reply")
        result.performClick()
        waitTag("conversation_find_hit")
        desc("Back").performClick()
        waitExists(hasFindMatchCount(1))
        result.assertIsFocused()
        openArtifactsHub()
        backToWorkspace.performClick()
        query.assertTextContains("Native history").assertIsNotFocused()
        waitExists(hasFindMatchCount(1))
        result.assertIsNotFocused()
    }

    private fun checkSaveFileAction(enabled: Boolean? = null, close: Boolean = false) {
        awaitFileAction("Save file")
        when (enabled) {
            true -> text("Save file").assertIsEnabled()
            false -> text("Save file").assertIsNotEnabled()
            null -> text("Save file").assertIsDisplayed()
        }
        if (close) closeArtifactActions()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideFiltersKeepThePreviewAndDownloadRechecksTheGrant() {
        val fixture =
            installAndOpen(openHub = true, awaitItem = { it.image.title }) { pageSize = 2 }
        assertTrue(fixture.catalogQueries.size >= 3)
        text(fixture.checklist.title).performClick()
        awaitFileAction("Save file")
        closeArtifactActions()
        val previewScope = tag("artifact_preview_scope_title").assertTextEquals("Artifacts")
        selectArtifactFilter("Images")
        waitUntilMainIdle(10_000) { fixture.catalogQueries.contains("image" to null) }
        previewScope.assertTextEquals("Artifacts")
        tag("artifact_preview_title").assertIsDisplayed()
        checkSaveFileAction(close = true)
        val model = artifactModel
        fun awaitSaveResult(result: ArtifactSaveResult) {
            val expected = fixture.checklist.id to result
            // Deliver the network result before asking Compose to synchronize the UI.
            waitUntilMainIdle(10_000) { model.saveResult.value == expected }
        }
        val saved = ByteArrayOutputStream()
        compose.runOnIdle { model.save(fixture.checklist.id) { saved } }
        awaitSaveResult(ArtifactSaveResult.Saved)
        text("File saved").assertIsDisplayed()
        assertEquals(fixture.checklistBody, saved.toString(Charsets.UTF_8.name()))
        fixture.downloadGranted = false
        compose.runOnIdle {
            model.save(fixture.checklist.id) { error("Denied save opened the destination") }
        }
        awaitSaveResult(ArtifactSaveResult.Denied)
        text("Download access is unavailable.").assertIsDisplayed()
        text("Save file").assertDoesNotExist()
        assertEquals(2, fixture.requestedDownloads.size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun reopeningTheOriginalArtifactWhileSavingDoesNotRepeatTheOldConfirmation() {
        val finishDownload = CountDownLatch(1)
        val fixture =
            ArtifactApiFixture(app.fixture, summaryDownloadAllowed = true).apply {
                beforeDownload = { finishDownload.await() }
            }
        installAndOpen(fixture, openHub = true, clickItem = { it.checklist.title })
        awaitFileAction("Save file")
        val saved = ByteArrayOutputStream()
        val model = artifactModel
        withLatch(finishDownload) {
            compose.runOnIdle { model.save(fixture.checklist.id) { saved } }
            waitUntilMainIdle(10_000) { fixture.requestedDownloads.isNotEmpty() }
            text(fixture.summary.title).performClick()
            checkSaveFileAction(enabled = false, close = true)
            finishDownload.countDown()
            waitUntilMainIdle(10_000) { model.saveResult.value == null }
            text("File saved").assertDoesNotExist()
            text(fixture.checklist.title).performClick()
            fixture.checklistBody.lines().forEach { awaitText(it.substringAfter(". ")) }
            checkSaveFileAction(enabled = true)
        }
        assertEquals(fixture.checklistBody, saved.toString(Charsets.UTF_8.name()))
        text("File saved").assertDoesNotExist()
    }

    @Test
    fun saveRetriesTheGrantButDoesNotReplayADestinationWrite() {
        val grantAttempts = AtomicInteger()
        val fixture = installAndOpen(openHub = true, clickItem = { it.checklist.title })
        interceptPath("/api/artifact-references/checklist1.md/download") { req, respond ->
            if (grantAttempts.incrementAndGet() <= 2) statusResponse(503, "0") else respond(req)
        }
        awaitFileAction("Save file")
        closeArtifactActions()
        val model = artifactModel
        val saved = ByteArrayOutputStream()
        val destinationAttempts = AtomicInteger()
        compose.runOnIdle {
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
        checkSaveFileAction(enabled = true)
        assertEquals(4, grantAttempts.get())
        assertEquals(2, destinationAttempts.get())
    }

    @Test
    fun chatResourcesPagesItsOwnCatalogAndReturnsThroughTheSharedPreview() {
        val firstPage = CountDownLatch(1)
        val fixture = installFixture {
            pageSize = 2
            beforeCatalog = { firstPage.await() }
        }
        app.responseGate.countDown()
        withLatch(firstPage) {
            clickAfter(fixture.sourceTitle)
            assertTrue(fixture.catalogScopes.isEmpty())
            openChatAction("Chat resources")
            tag("chat_artifact_resources").assertIsDisplayed()
            text(fixture.checklist.title).assertDoesNotExist()
        }
        awaitText(fixture.slides.title)
        assertTrue(fixture.catalogScopes.contains(CHAT_PERSONAL to null))
        assertTrue(fixture.catalogScopes.contains(CHAT_PERSONAL to "2"))
        assertTrue(fixture.catalogScopes.all { it.first == CHAT_PERSONAL })
        text(fixture.image.title).assertDoesNotExist()
        val row = text(fixture.summary.title).assertHeightIsAtLeast(72.dp)
        val title = text(fixture.summary.title, useUnmergedTree = true)
        title.assertTypography(16.sp, 24.sp, FontWeight.Normal)
        assertEquals(68.dp, title.bounds().left - row.bounds().left)
        row.performClick()
        awaitText("Preview only", partial = true)
        text("Save file").assertDoesNotExist()
        desc("Back to chat resources").performClick()
        tag("chat_artifact_resources").assertIsDisplayed()
        awaitText(fixture.slides.title)
        desc("Back").performClick()
        tag("conversation").assertIsDisplayed()
        val previousPageRequests = fixture.catalogScopes.size
        val reopened = CountDownLatch(1)
        fixture.beforeCatalog = { reopened.await() }
        withLatch(reopened) {
            openChatAction("Chat resources")
            text(fixture.slides.title).assertIsDisplayed()
        }
        waitUntilMainIdle(10_000) { fixture.catalogScopes.size > previousPageRequests }
        text(fixture.slides.title).assertIsDisplayed()
    }

    @Test
    fun conversationCardOpensAnAuthorizedPreviewWithoutReadingTheCatalog() = withInputMode {
        val fixture =
            ArtifactApiFixture(app.fixture, imageDownloadAllowed = true).apply {
                install()
                installInlineHistory()
                app.fixture.historyReply +=
                    "\n\n[${checklist.title}](/artifacts/checklist1.md) [${image.title}](/artifacts/thumbnail1.png)"
            }
        startChat(fixture, fixture.image.title)
        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        val summary = node(hasText(fixture.summary.title) and button)
        val checklist = node(hasText(fixture.checklist.title) and button)
        val image = node(hasText(fixture.image.title) and button)
        val intro = text("The release summary is ready.")
        val summaryBounds = summary.assertHeightIsAtLeast(60.dp).bounds()
        val checklistBounds = checklist.bounds()
        assertEquals(12.dp, summaryBounds.top - intro.bounds().bottom)
        assertEquals(8.dp, checklistBounds.top - summaryBounds.bottom)
        assertEquals(8.dp, image.bounds().top - checklistBounds.bottom)
        assertTrue(fixture.requestedReferences.isEmpty())
        summary.focus().assertIsFocused().press(Key.Enter)
        awaitText("Preview only", partial = true)
        tag("artifact_preview").assertIsDisplayed()
        text("Save file").assertDoesNotExist()
        assertEquals(listOf("/api/artifact-references/artifacts2.md"), fixture.requestedReferences)
        assertTrue(fixture.catalogScopes.isEmpty())
        desc("Back").performClick()
        awaitText(fixture.image.title)
        summary.assertIsFocused()
        image.performClick()
        waitTag("artifact_image_toolbar")
        desc("Back").performClick()
        waitExists(hasText(fixture.image.title) and isFocused())
        assertTrue(fixture.catalogScopes.isEmpty())
    }

    @Test
    fun adjacentArtifactCardsUseEightDpThroughMarkdownListsAndEarlierReplies() {
        val note = "Additional material for the handoff."
        val handoff = "Release handoff notes"
        val fixture = installFixture { installInlineHistory() }
        val latest =
            app.fixture.historyReply +
                "\n\n- [${fixture.checklist.title}](/artifacts/checklist1.md)" +
                "\n- [${fixture.image.title}](/artifacts/thumbnail1.png)" +
                "\n- $note\n- [$handoff](/artifacts/part000001.md)"
        val earlier =
            "[${fixture.site.title}](https://fixture.okou.app/)\n\n[${fixture.slides.title}](/artifacts/launchdeck.pptx)"
        val promptPayload =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Review the release files"}]}}"""
        fun out(id: String, seq: Long, text: String) =
            historyEventWire(id, seq, payload = """{"content":${JsonPrimitive(text)}}""")
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire("input", 17, type = "input.prompt", payload = promptPayload),
                out("earlier-output", 19, earlier),
                out("output", 23, latest),
                historyEventWire(type = "run.completed", payload = "null"),
            ),
        )
        startChat(fixture, fixture.slides.title)
        val items =
            with(fixture) {
                listOf(summary.title, checklist.title, image.title) +
                    listOf(note, handoff, site.title, slides.title)
            }
        assertEquals(
            listOf(8.dp, 8.dp, 12.dp, 12.dp, 8.dp, 8.dp),
            items
                .map { text(it).bounds() }
                .zipWithNext { above, below -> below.top - above.bottom },
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun inlineArtifactPreviewReturnsToTheFindHit() {
        val fixture = installFixture { installInlineHistory() }
        startChat(fixture, fixture.summary.title)
        openChatAction("Find messages")
        val query = tag("conversation_find_query")
        query.performTextReplacement("artifacts2.md")
        awaitText("No matching messages")
        query.performTextReplacement("launch summary")
        waitExists(hasFindMatchCount(1))
        val cardLabel = hasText(fixture.summary.title) and hasClickAction()
        node(cardLabel).performClick()
        waitAny(hasTestTag("conversation_find_hit") and isFocused())
        val card = node(cardLabel)
        card.assertIsDisplayed().performClick()
        awaitText("Preview only", partial = true)
        tag("chat_list").assertIsDisplayed()
        tag("conversation").assertDoesNotExist()
        back()
        waitAny(cardLabel and isFocused())
        card.assertIsDisplayed().assertIsFocused()
        desc("Back").performClick()
        query.assertTextContains("launch summary")
        waitExists(hasFindMatchCount(1))
        assertTrue(fixture.catalogScopes.isEmpty())
    }

    @Test
    fun chatResourcesReturnsToTheReadingPositionAndFindQuery() {
        val target = "Find the launch checklist"
        val earlier = "Earlier reading marker 4"
        val fixture = installFixture()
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
                        val body = if (seq == 20L) target else "Earlier reading marker $seq"
                        historyEventWire(
                            id,
                            seq,
                            url.pathSegments[2],
                            payload = """{"content":"$body"}""",
                            run = null,
                        )
                    }
            jsonResponse(
                """{"rows":[$rows],"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":20},"hasMore":false}""",
            )
        }
        startChat(fixture, target)
        val actions = desc("Chat actions")
        actions.performClick()
        val find = text("Find messages")
        val resources = text("Chat resources")
        assertTrue(find.bounds().top < resources.bounds().top)
        find.performClick()
        val query = tag("conversation_find_query")
        query.performTextReplacement("launch checklist")
        waitExists(hasFindMatchCount(1))
        text(target).performClick()
        val focusedHit = hasTestTag("conversation_find_hit") and isFocused()
        waitAny(focusedHit)
        tag("conversation").performScrollToNode(hasText(earlier))
        val marker = text(earlier)
        val readingTop = marker.assertIsDisplayed().bounds().top
        val jump = hasTestTag("conversation_jump")
        waitAny(jump)
        actions.performClick()
        resources.performClick()
        tag("chat_artifact_resources").assertIsDisplayed()
        back()
        tag("chat_artifact_resources").assertDoesNotExist()
        waitAny(jump or focusedHit)
        assertEquals(readingTop, marker.assertIsDisplayed().bounds().top)
        desc("Back").performClick()
        query.assertTextContains("launch checklist")
        waitExists(hasFindMatchCount(1))
    }

    @Test
    fun workspaceCatalogHandlesPickerCancellationAfterLeavingThePreview() {
        val fixture = installAndOpen(openHub = true)
        cancelSaveAfterLeavingPreview(fixture.checklist.title, "Back to artifacts")
        assertTrue(fixture.requestedDownloads.isEmpty())
    }

    @Test
    fun chatResourcesHandlesPickerCancellationAfterLeavingThePreview() {
        val fixture = installAndOpen(openResources = true)
        cancelSaveAfterLeavingPreview(fixture.checklist.title, "Back to chat resources")
        assertTrue(fixture.requestedDownloads.isEmpty())
    }

    @Test
    fun workspaceSearchKeepsArtifactScopeThroughPreviewAndSourceBack() {
        val fixture = installAndOpen { pageSize = 1 }
        desc("Search workspace").performClick()
        val scope = tag("search_type_Artifacts")
        val query = search("Product launch")
        scope.performClick()
        awaitText(fixture.site.title)
        text(fixture.summary.title).performClick()
        tag("artifact_preview").assertIsDisplayed()
        awaitSource()
        tag("artifact_source_conversation").performClick()
        tag("conversation").assertIsDisplayed()
        backToPreview()
        awaitSource()
        backToArtifacts()
        query.assertTextContains("Product launch")
        scope.assertIsSelected()
        text(fixture.summary.title).assertIsDisplayed()
        assertTrue(fixture.catalogQueries.all { it.second == "Product launch" })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactPreviewRootTest : ArtifactCatalogRootTestFixture() {
    private fun registerPlayers() =
        FakeMediaPlayerRegistry().also { app.mediaPlayerFactory = it.factory() }

    private val FakeMediaPlayerRegistry.active
        get() = compose.runOnIdle { current }

    private fun FakeMediaPlayerRegistry.withCurrent(block: FakeMediaPlayer.() -> Unit) =
        compose.runOnIdle {
            checkNotNull(current).apply(block)
        }

    private fun SemanticsNodeInteraction.hasAction(label: String) =
        customActions().any { it.label == label }

    private fun SemanticsNodeInteraction.waitAction(
        label: String,
        present: Boolean = true,
        timeout: Long = 5_000,
    ) = compose.waitUntil(timeout) { hasAction(label) == present }

    @Test
    fun signedFile401LeavesTheWorkspaceOpenAndCanonicalCatalog401RetiresIt() {
        val rejectCatalog = AtomicBoolean()
        val fixture = installAndOpen()
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/artifact-bytes/summary" -> statusResponse(401)
                "/api/artifacts/catalog" ->
                    if (rejectCatalog.get()) statusResponse(401) else respond(request)
                else -> respond(request)
            }
        }
        val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
        val original = ready
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        waitUntilMainIdle(10_000) {
            original.artifacts.observePreview(fixture.summary.id).value?.problem ==
                ArtifactProblem.Unavailable
        }
        assertSame(original, session.uiState.value.ready)
        backToArtifacts()
        rejectCatalog.set(true)
        selectArtifactFilter("Files")
        waitUntilMainIdle(10_000) { session.uiState.value.stage == SessionStage.Unavailable }
        assertNull(session.uiState.value.ready)
    }

    @Test
    fun uncachedDocumentKeepsTheSharedDelayBeforeShowingItsPlaceholder() {
        val releaseDocument = CountDownLatch(1)
        val fixture = installAndOpen(openHub = true, awaitItem = { it.summary.title })
        holdPath("/artifact-bytes/summary", releaseDocument)
        manualClock(releaseDocument) {
            text(fixture.summary.title).performClick()
            val placeholder = tag("artifact_preview_loading")
            advance(160)
            placeholder.assertDoesNotExist()
            advance(160)
            placeholder.assertIsDisplayed()
        }
        awaitText("Positioning: help teams move ongoing work forward", partial = true)
        tag("artifact_preview_loading").assertDoesNotExist()
        assertTrue(fixture.requestedReferences.isNotEmpty())
    }

    private fun openImageFixture(
        body: ByteArray? = null,
        thumbnail: String? = null,
        clearThumb: Boolean = false,
        openHub: Boolean = false,
        await: Boolean = false,
        click: Boolean = false,
        block: ArtifactApiFixture.() -> Unit = {},
    ) =
        installAndOpen(
            ArtifactApiFixture(
                app.fixture,
                imageBody = body,
                imageDownloadAllowed = true,
                imageThumbnailUrl = thumbnail,
            ),
            openHub = openHub,
            awaitItem = if (await) ({ it.image.title }) else null,
            clickItem = if (click) ({ it.image.title }) else null,
        ) {
            if (clearThumb) imageThumbnailUrl = null
            block()
        }

    private fun imageNode(title: String) =
        hasTestTag("artifact_image_transform") and hasContentDescription(title)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unreadableImageShowsAPreviewFailureAndKeepsAuthorizedSave() {
        openImageFixture(
            body = "Invalid raster".encodeToByteArray(),
            openHub = true,
            click = true,
        )
        awaitText("Couldn’t load image")
        desc("Image actions").performClick()
        text("Save image").assertIsEnabled()
        val frame = tag("artifact_preview_surface").bounds()
        val status = text("Couldn’t load image").bounds()
        assertTrue(status.top >= frame.top && status.bottom <= frame.bottom)
    }

    @Test
    fun imagePreviewReservesItsFrameBeforeShowingLoadingAndAccessLoss() {
        val originalRequested = CountDownLatch(1)
        val releaseImage = CountDownLatch(1)
        val fixture =
            openImageFixture(clearThumb = true, openHub = true, await = true) {
                imageResponse = {
                    originalRequested.countDown()
                    releaseImage.waitOrFail()
                    statusResponse(403)
                }
            }
        val surface = tag("artifact_preview_surface")
        val loading = desc("Loading image…")
        val toolbar = tag("artifact_image_toolbar")
        val pendingFrame =
            manualClock(releaseImage) {
                text(fixture.image.title).performClick()
                advance(160)
                val pending = surface.assertIsDisplayed().bounds()
                loading.assertDoesNotExist()
                assertEquals(64.dp, toolbar.bounds().height)
                assertEquals(toolbar.bounds().bottom.value, pending.top.value, 0.5f)
                // The read mark precedes the bytes request. Let Compose observe it before
                // advancing the loading delay, then render the frame after the delay.
                waitUntilMainIdle("original image request", 5_000) {
                    originalRequested.count == 0L
                }
                advanceFrame()
                advance(ContentReadFeedbackDelayMillis)
                advanceFrame()
                loading.assertIsDisplayed()
                text("Loading image…").assertDoesNotExist()
                val loadingFrame = surface.bounds()
                val skeleton = loading.bounds()
                assertEquals(260.dp, skeleton.width)
                assertEquals(195.dp, skeleton.height)
                assertEquals(loadingFrame.cx, skeleton.cx, 0.5f)
                assertEquals(pending.cy, skeleton.cy, 0.5f)
                assertEquals(pending.height, loadingFrame.height)
                assertEquals(pending.width.value, loadingFrame.width.value, 1f)
                assertEquals(pending.cx, loadingFrame.cx, 0.5f)
                compose.mainClock.autoAdvance = true
                waitDesc("Image actions")
                assertToolbarButtonSize("Back to artifacts")
                assertToolbarButtonSize("Image actions")
                desc("Image actions").performClick()
                text("Save image").assertIsEnabled()
                loadingFrame
            }
        awaitText("Image unavailable")
        assertEquals(pendingFrame, surface.bounds())
        loading.assertDoesNotExist()
        text("Save image").assertDoesNotExist()
        desc("Image actions").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideImageKeepsItsZoomWhenExpandedAndCollapsed() {
        val fixture = openImageFixture(openHub = true, click = true)
        // Exercise the wide-layout controls after the original has replaced the list thumbnail.
        waitIdle(8_000) {
            (artifactModel.observePreview(fixture.image.id).value?.content
                    as? ArtifactContent.OriginalImage)
                ?.fallback != null
        }
        val image = awaitZoomableImage(fixture.image.title)
        val viewport = tag("artifact_preview_surface")
        val pane = viewport.bounds()
        val paneWidth = pane.width
        assertEquals(64.dp, tag("artifact_image_toolbar").bounds().height)
        val back = desc("Back to artifacts").fetchSemanticsNode()
        assertEquals(
            12.dp,
            with(compose.density) { back.touchBoundsInRoot.left.toDp() } - pane.left,
        )
        assertToolbarButtonSize("Back to artifacts")
        val heading = tag("artifact_preview_scope_title").assertTextEquals("Artifacts")
        assertEquals(pane.cx, heading.bounds().cx, 1f)
        val headingLayout = heading.assertTypography(14.sp, 20.sp, FontWeight.Medium).layoutInput
        assertEquals(1, headingLayout.maxLines)
        assertEquals(TextOverflow.Ellipsis, headingLayout.overflow)
        val expand = desc("Expand image viewer")
        val menu = desc("Image actions")
        waitDesc("Image actions")
        assertToolbarButtonSize("Expand image viewer")
        val expandTouch = expand.fetchSemanticsNode().touchBoundsInRoot
        val menuTouch = menu.fetchSemanticsNode().touchBoundsInRoot
        assertEquals(4.dp, with(compose.density) { (menuTouch.left - expandTouch.right).toDp() })
        fun scale() = image.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertEquals("Fitted to screen", scale())
        assertTrue(image.customActions().none { it.label.startsWith("Pan ") })
        val zoom = image.customActions().single { it.label == "Zoom in" }
        compose.runOnIdle { assertTrue(zoom.action()) }
        image.waitAction("Fit image")
        image.waitAction("Pan right")
        assertTrue(scale().endsWith("%"))
        expand.performClick()
        assertTrue(viewport.bounds().width > paneWidth)
        assertTrue(image.hasAction("Fit image"))
        desc("Collapse image viewer").performClick()
        assertEquals(paneWidth, viewport.bounds().width)
        assertTrue(image.hasAction("Fit image"))
        image.press(Key.Zero)
        image.waitAction("Fit image", present = false)
        assertEquals("Fitted to screen", scale())
        image.performTouchInput { doubleClick() }
        image.waitAction("Fit image")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun decodedOriginalKeepsZoomAndUsesTheFullViewportUntilFit() {
        val bytes = pngBytes(512, 256, Color.rgb(20, 70, 220))
        val releaseOriginal = CountDownLatch(1)
        withLatch(releaseOriginal) {
            val fixture =
                openImageFixture(openHub = true, click = true) {
                    imageResponse = {
                        releaseOriginal.await()
                        MockResponse().setBody(Buffer().write(bytes))
                    }
                }
            val image = awaitZoomableImage(fixture.image.title)
            fun blueAt(x: (Int) -> Int): Boolean {
                val frame = image.captureToImage()
                val pixel = frame.toPixelMap()[x(frame.width), frame.height / 2]
                return pixel.blue > 0.75f && pixel.red < 0.2f
            }
            assertTrue(!blueAt { it / 2 })
            image.performTouchInput { doubleClick() }
            image.waitAction("Fit image")
            releaseOriginal.countDown()
            compose.waitUntil(10_000) { image.hasAction("Fit image") && blueAt { 2 } }
            image.press(Key.Zero)
            image.waitAction("Fit image", present = false)
            assertTrue(blueAt { 2 })
            assertTrue(fixture.requestedDownloads.isEmpty())
        }
    }

    private fun awaitZoomableImage(title: String): SemanticsNodeInteraction {
        val image = imageNode(title)
        waitExists(image and hasCustomAction("Zoom in"))
        return node(image)
    }

    @Test
    fun missingOriginalRemovesOriginalActionsAndShowsUnavailable() {
        val cover = InlineImageFixture(app.fixture).apply { install(earlier = false) }
        val releaseOriginal = CountDownLatch(1)
        val extraInfoReads = AtomicInteger()
        val originalMissing = AtomicBoolean()
        val thumbUrl = app.fixture.server.url("/artifacts/${cover.readyReference}").toString()
        withLatch(releaseOriginal) {
            val fixture =
                openImageFixture(thumbnail = thumbUrl, openHub = true, await = true) {
                    imageResponse = {
                        releaseOriginal.await()
                        originalMissing.set(true)
                        statusResponse(404)
                    }
                }
            interceptPath("/api/artifacts/catalog/${fixture.image.id}") { req, respond ->
                if (originalMissing.get()) extraInfoReads.incrementAndGet()
                respond(req)
            }
            waitIdle {
                val item = catalogItems()?.find { it.id == fixture.image.id }
                item?.thumbnail?.let { artifactModel.cachedThumbnail(it, item) } != null
            }
            text(fixture.image.title).performClick()
            val actions = desc("Image actions")
            waitDesc("Image actions")
            waitExists(imageNode(fixture.image.title))
            releaseOriginal.countDown()
            waitGone(hasContentDescription("Image actions"))
            awaitText("Image unavailable")
            actions.assertDoesNotExist()
            text("Original image unavailable").assertDoesNotExist()
            assertEquals(0, extraInfoReads.get())
            assertEquals(listOf(cover.readyReference), cover.originals.toList())
            assertTrue(cover.thumbnails.isEmpty())
            assertTrue(fixture.requestedDownloads.isEmpty())
        }
    }

    @Test
    fun showsIndependentThumbnailBeforeOriginalGrantFailsUnavailable() {
        val requestedGrant = CountDownLatch(1)
        val releaseGrant = CountDownLatch(1)
        withLatch(releaseGrant) {
            val fixture = openImageFixture()
            interceptPath("/api/artifact-references/thumbnail1.png") { _, _ ->
                requestedGrant.countDown()
                releaseGrant.waitOrFail()
                jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Artifact unavailable"}}""")
                    .setResponseCode(404)
            }
            openArtifactsHub()
            clickAfter(fixture.image.title)
            tag("artifact_image_toolbar").assertIsDisplayed()
            waitIdle(5_000) { requestedGrant.count == 0L }
            val thumbnail = imageNode(fixture.image.title)
            waitExists(thumbnail, 5_000)
            node(thumbnail).assertIsDisplayed()
            desc("Loading image…").assertDoesNotExist()
            desc("Image actions").assertDoesNotExist()
        }
        awaitText("Image unavailable")
        text("Original image unavailable").assertDoesNotExist()
        desc("Image actions").assertDoesNotExist()
    }

    @Test
    fun openingAnImageFromSearchCompletesWhenThumbnailReadIsInFlight() {
        val imageReads = AtomicInteger()
        val release = CountDownLatch(1)
        withLatch(release) {
            val fixture = openImageFixture(thumbnail = "/artifacts/thumbnail1.png")
            holdPath("/artifact-bytes/image-preview", release) { imageReads.incrementAndGet() }
            desc("Search workspace").performClick()
            search("avatar")
            tag("search_type_Artifacts").performClick()
            val row = hasText(fixture.image.title) and hasClickAction()
            waitExists(row)
            compose.waitUntil(10_000) { imageReads.get() == 1 }
            node(row).performClick()
            waitDesc("Loading image…")
            release.countDown()
            waitDesc(fixture.image.title)
            assertTrue(imageReads.get() in 1..2)
        }
    }

    @Test
    fun mediaStartsOnlyAfterPlayAndKeepsItsFrameWhenPlaybackFails() {
        val players = registerPlayers()
        val server = app.fixture.server
        val initialUrl = server.url("/artifact-bytes/video?grant=1").toString()
        val refreshedUrl = server.url("/artifact-bytes/video?grant=2").toString()
        val grant = AtomicReference(initialUrl)
        val video = openVideoPreview(installVideoGrantFixture(grant::get))
        val surface = tag("artifact_preview_surface")
        val frame = surface.bounds()
        assertTrue(frame.height > 200.dp)
        assertNull(players.current)
        assertToolbarButtonSize("Play")
        desc("Play").performClick()
        val player = players.withCurrent {
            assertEquals(initialUrl, currentUriString)
            assertTrue(isPlaying)
        }
        assertEquals(frame, surface.bounds())
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertTrue(compose.runOnUiThread { !player.isPlaying })
        grant.set(refreshedUrl)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertTrue(compose.runOnIdle { !player.isPlaying })
        // A refresh can clear a failure reported against the previous grant.
        compose.waitUntil("player loaded the refreshed video grant", 10_000) {
            compose.runOnIdle { players.current?.currentUriString == refreshedUrl }
        }
        players.withCurrent {
            assertEquals(refreshedUrl, currentUriString)
            assertPaused(this)
            emitGenericError()
        }
        awaitText("Couldn’t load preview")
        assertEquals(frame, surface.bounds())
        assertNull(players.active)
        backToArtifacts()
        text(video.title).assertIsDisplayed()
        assertArtifactFilterSelected("Files")
    }

    @Test
    fun failedVideoShowsOneStatusWhenTheGrantRefreshAlsoFails() {
        val players = registerPlayers()
        val failRefresh = AtomicBoolean()
        val fixture =
            ArtifactApiFixture(app.fixture, includeVideo = true).apply {
                install()
                failPath("/api/artifacts/catalog/${video.id}", 503, "0", failRefresh)
            }
        openVideoPreview(fixture)
        desc("Play").performClick()
        players.withCurrent { emitGenericError() }
        val failure = "Couldn’t load preview"
        awaitText(failure)
        failRefresh.set(true)
        resumeArtifactRoute()
        awaitPreviewRefreshFailure(fixture.video.id)
        text(failure).assertIsDisplayed()
    }

    @Test
    fun mediaDoesNotStartWhenThePlayFrameArrivesAfterPause() {
        val players = registerPlayers()
        openVideoPreview()
        val scenario = compose.activityRule.scenario
        manualClock {
            desc("Play").performClick()
            assertNull(players.current)
            scenario.moveToState(Lifecycle.State.STARTED)
            advanceFrame()
            val player = compose.runOnUiThread {
                checkNotNull(players.current).also(::assertPaused)
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.runOnIdle { assertPaused(player) }
        }
    }

    @Test
    fun refreshingTheVideoGrantKeepsItsPositionAndDoesNotStartPlayback() {
        val players = registerPlayers()
        val server = app.fixture.server
        val grant = AtomicInteger(1)
        val fixture = installVideoGrantFixture {
            server.url("/artifact-bytes/video?grant=${grant.get()}").toString()
        }
        openVideoPreview(fixture)
        desc("Play").performClick()
        val position = 1_500L
        players.withCurrent { seekTo(position) }
        grant.set(2)
        resumeArtifactRoute()
        val refreshedUrl = server.url("/artifact-bytes/video?grant=2").toString()
        waitIdle { players.current?.currentUriString == refreshedUrl }
        players.withCurrent {
            assertEquals(position, currentPosition)
            assertPaused(this)
        }
    }

    @Test
    fun failedVideoRecoversAfterSuccessfulRefreshWithTheSameUrl() {
        val players = registerPlayers()
        val url = app.fixture.server.url("/artifact-bytes/video").toString()
        val grants = AtomicInteger()
        val releaseGrant = CountDownLatch(1)
        val fixture = installVideoGrantFixture {
            if (grants.incrementAndGet() == 2) releaseGrant.waitOrFail()
            url
        }
        withLatch(releaseGrant) {
            openVideoPreview(fixture)
            val surface = tag("artifact_preview_surface")
            val frame = surface.bounds()
            desc("Play").performClick()
            players.withCurrent {
                assertEquals(url, currentUriString)
                emitGenericError()
            }
            val failure = "Couldn’t load preview"
            awaitText(failure)
            assertEquals(1, grants.get())
            resumeArtifactRoute()
            waitUntilMainIdle(10_000) { grants.get() == 2 }
            text(failure).assertIsDisplayed()
            assertNull(players.active)
            releaseGrant.countDown()
            waitIdle { players.current?.currentUriString == url }
            val recovered = players.withCurrent {
                assertPaused(this)
                seekTo(1_500L)
            }
            text(failure).assertDoesNotExist()
            assertEquals(frame, surface.bounds())
            val preview = artifactModel.observePreview(fixture.video.id)
            val content = preview.value?.content
            resumeArtifactRoute()
            waitUntilMainIdle(10_000) { grants.get() == 3 && preview.value?.content !== content }
            compose.runOnIdle {
                assertTrue(players.current === recovered)
                assertEquals(1_500L, recovered.currentPosition)
                assertPaused(recovered)
            }
        }
    }

    private fun assertPaused(player: FakeMediaPlayer) =
        assertTrue(!player.isPlaying && !player.playWhenReady)

    private fun installVideoGrantFixture(grantUrl: () -> String): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() }
        val reference = "walk000001.mp4"
        interceptCommands { request, respond ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.video.id}" -> {
                    val body = JSONObject(checkNotNull(respond(request)?.getBody()).readUtf8())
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
        openFilteredItem(fixture, "Files", fixture.video.title)
        waitDesc("Play")
        return fixture.video
    }

    @Test
    fun sentAudioWithAGenericMimeTypeUsesTheAudioTitleAndPlayer() {
        val api = app.fixture
        val attachment = "launch-recording"
        val filename = "Release recording.mp3"
        val playback = api.server.url("/artifact-bytes/recording.mp3")
        val fixture = ArtifactApiFixture(api).apply { install() }
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"file","fileId":"$attachment","filenameSnapshot":"$filename","contentType":"application/octet-stream"}]}}"""
        val prompt =
            historyEventWire(
                "77777777-7777-4777-8777-777777777777",
                17,
                type = "input.prompt",
                payload = payload,
            )
        api.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(prompt, historyEventWire(type = "run.completed", payload = "null")),
        )
        interceptPath("/api/web/file-url") { request, _ ->
            assertEquals(attachment, request.requestUrl?.queryParameter("file_id"))
            jsonResponse(
                """{"url":"$playback","downloadUrl":"$playback","expiresAt":"2099-01-01T00:00:00.000Z","publicUrl":null}""",
            )
        }
        startChat(fixture)
        clickAfter(filename)
        waitTag("artifact_audio_player")
        text("Audio").assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cachedDocumentAndImageStayReadableWhileTheirRefreshIsPending() {
        // Viewing a thumbnail alone does not populate the decoded preview cache.
        val fixture = installAndOpen(openHub = true) { imageThumbnailUrl = null }
        clickAfter(fixture.summary.title)
        val documentText = "Positioning: help teams move ongoing work forward"
        awaitText(documentText, partial = true)
        backToArtifacts()
        clickAfter(fixture.image.title)
        waitDesc(fixture.image.title)
        backToArtifacts()
        val release = CountDownLatch(1)
        val imageRefresh = CountDownLatch(1)
        val documentRefresh = CountDownLatch(1)
        interceptCommands { request, respond ->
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
        withLatch(release) {
            text(fixture.image.title).performClick()
            waitUntilMainIdle("image refresh requested", 10_000) { imageRefresh.count == 0L }
            desc(fixture.image.title).assertIsDisplayed()
            backToArtifacts()
            text(fixture.summary.title).performClick()
            waitUntilMainIdle("document refresh requested", 10_000) { documentRefresh.count == 0L }
            text(documentText, substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun exhaustedPreviewRetriesKeepTheCachedDocumentAndShowTheFailure() {
        val fixture = installAndOpen(openHub = true, clickItem = { it.summary.title })
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        awaitText(body, partial = true)
        val surface = tag("artifact_preview_surface")
        val originalBounds = surface.bounds()
        val failures = CopyOnWriteArrayList<Long>()
        val respond =
            interceptPath("/artifact-bytes/summary") { _, _ ->
                failures.add(SystemClock.uptimeMillis())
                statusResponse(503)
            }
        resumeArtifactRoute()
        compose.waitForRetryError("Couldn’t load preview")
        text(body, substring = true).assertIsDisplayed()
        tag("artifact_source_conversation").assertIsEnabled()
        assertEquals(originalBounds, surface.bounds())
        assertEquals(3, failures.size)
        assertTrue(failures.zipWithNext().all { (first, next) -> next - first >= 3_000 })
        shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.SECONDS)
        assertEquals(3, failures.size)
        val rejectedReferences = AtomicInteger()
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md") {
                rejectedReferences.incrementAndGet()
                statusResponse(403)
            } else respond(request)
        }
        tag("artifact_source_conversation").performClick()
        backToPreview()
        awaitText("You don’t have access to this artifact")
        text(body, substring = true).assertDoesNotExist()
        tag("artifact_source_conversation").assertIsEnabled()
        assertEquals(1, rejectedReferences.get())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactPresentationRootTest : ArtifactCatalogRootTestFixture() {
    private fun assertActionsEnabled(vararg labels: String) {
        openArtifactActions()
        labels.forEach { text(it).assertIsEnabled() }
        closeArtifactActions()
    }

    private fun commitWebsite(
        view: WebView = checkNotNull(websiteView()),
        url: String = checkNotNull(loadedWebsiteUrl()),
        finish: Boolean = true,
        scrollToY: Int? = null,
        expectedScrollY: Int? = null,
    ) = compose.runOnIdle {
        view.webViewClient.onPageCommitVisible(view, url)
        if (finish) view.webViewClient.onPageFinished(view, url)
        if (scrollToY != null) view.scrollTo(0, scrollToY)
        if (expectedScrollY != null) assertEquals(expectedScrollY, view.scrollY)
    }

    private fun assertSurfaceFillsPreviewBelowToolbar() =
        tag("artifact_preview_surface").bounds().also { surfaceBounds ->
            val toolbarBounds = tag("artifact_image_toolbar").bounds()
            val previewBounds = tag("artifact_preview").bounds()
            assertEquals(previewBounds.left, surfaceBounds.left)
            assertEquals(previewBounds.right, surfaceBounds.right)
            assertEquals(toolbarBounds.bottom, surfaceBounds.top)
            assertEquals(previewBounds.bottom, surfaceBounds.bottom)
        }

    @Test
    fun presentationRefreshShowsFeedbackOnlyWhileTheDocumentIsUsable() {
        val failRefresh = AtomicBoolean()
        val fixture = installFixture {
            failPath("/api/artifacts/catalog/${slides.id}", 503, "0", failRefresh)
        }
        openPresentation(fixture)
        val view = checkNotNull(websiteView())
        commitWebsite(view, finish = false)
        failRefresh.set(true)
        resumeArtifactRoute()
        awaitPreviewRefreshFailure(fixture.slides.id)
        val refresh = "Couldn’t load preview"
        text(refresh).assertIsDisplayed()
        assertTrue(websiteView() === view)
        failWebsiteDocument(view, 404)
        awaitText("Source unavailable")
        text(refresh).assertDoesNotExist()
    }

    @Test
    fun missingPresentationGrantKeepsTheFrameAndSourceAcrossForegrounding() {
        val fixture = installFixture { failPath("/api/host/sites/fixture/preview", 404) }
        openFilteredItem(fixture, "Presentations", fixture.slides.title)
        awaitText("Source unavailable")
        val frame = tag("artifact_preview_surface")
        val frameBounds = frame.bounds()
        assertActionsEnabled("View source conversation")
        resumeArtifactRoute()
        awaitText("Source unavailable")
        text("Couldn’t load preview").assertDoesNotExist()
        assertActionsEnabled("View source conversation")
        assertEquals(frameBounds, frame.bounds())
    }

    @Test
    fun missingPresentationDocumentRecoversWhenForegroundRefreshReturnsTheSameUrl() {
        val fixture = installFixture()
        val document = app.fixture.server.url("/artifact-bytes/site").toString()
        val grants = AtomicInteger()
        val releaseRefresh = CountDownLatch(1)
        interceptPath("/api/host/sites/fixture/preview") { _, _ ->
            if (grants.incrementAndGet() > 1) releaseRefresh.waitOrFail()
            jsonResponse("""{"url":"$document","expiresAt":null}""")
        }
        withLatch(releaseRefresh) {
            openPresentation(fixture)
            val view = checkNotNull(websiteView())
            assertEquals(document, loadedWebsiteUrl())
            val frame = tag("artifact_preview_surface")
            val frameBounds = frame.bounds()
            failWebsiteDocument(view, 404)
            awaitText("Source unavailable")
            advance(6_000)
            assertNull(websiteView())
            assertEquals(1, grants.get())
            assertActionsEnabled("Open in browser")
            resumeArtifactRoute()
            waitUntilMainIdle(10_000) { grants.get() == 2 }
            text("Source unavailable").assertIsDisplayed()
            assertNull(websiteView())
            releaseRefresh.countDown()
            compose.waitUntil(10_000) { loadedWebsiteUrl() == document }
            text("Source unavailable").assertDoesNotExist()
            assertActionsEnabled("Open in browser")
            assertEquals(frameBounds, frame.bounds())
            val recovered = checkNotNull(websiteView())
            commitWebsite(recovered, document, scrollToY = 48)
            val preview = artifactModel.observePreview(fixture.slides.id)
            val content = preview.value?.content
            resumeArtifactRoute()
            waitUntilMainIdle(10_000) { grants.get() == 3 && preview.value?.content !== content }
            assertTrue(websiteView() === recovered)
            compose.runOnIdle { assertEquals(48, recovered.scrollY) }
        }
    }

    @Test
    fun presentationDocumentDenialKeepsTheFrameAndSourceAction() {
        val fixture = installFixture()
        openPresentation(fixture)
        val view = checkNotNull(websiteView())
        val frame = tag("artifact_preview_surface")
        val frameBounds = frame.bounds()
        failWebsiteDocument(view, 403)
        awaitText("You don’t have access to this artifact")
        assertNull(websiteView())
        assertActionsEnabled("View source conversation")
        assertEquals(frameBounds, frame.bounds())
    }

    @Test
    fun presentationGrantAndInitialDocumentShareTheRetryBudget() {
        val fixture = installFixture()
        val grantAttempts = AtomicInteger()
        interceptPath("/api/host/sites/fixture/preview") { request, respond ->
            if (grantAttempts.incrementAndGet() == 1) statusResponse(503, "0") else respond(request)
        }
        openPresentation(fixture)
        val first = checkNotNull(websiteView())
        val frame = tag("artifact_preview_surface")
        val originalBounds = frame.bounds()
        val retry = manualClock {
            failWebsiteDocument(first, retryAfter = "1")
            advance(750)
            val waiting = websiteView()
            assertTrue(waiting == null || waiting === first)
            compose.mainClock.advanceTimeUntil(1_250) {
                websiteView()?.let { it !== first } == true
            }
            checkNotNull(websiteView())
        }
        assertEquals(fixture.requestedSiteGrants.single(), loadedWebsiteUrl())
        assertEquals(originalBounds, frame.bounds())
        failWebsiteDocument(retry)
        awaitText("Couldn’t load preview")
        advance(6_000)
        assertNull(websiteView())
        assertEquals(2, grantAttempts.get())
        assertEquals(originalBounds, frame.bounds())
        assertActionsEnabled("View source conversation", "Open in browser")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun presentationFrameStaysBlankWhenAnEarlyGrantIsStillLoadingItsDocument() {
        val fixture = installAndOpen(openHub = true, awaitItem = { it.slides.title })
        manualClock {
            text(fixture.slides.title).performClick()
            advanceFrame()
            waitUntilMainIdle(10_000) {
                artifactModel.observePreview(fixture.slides.id).value?.content is
                    ArtifactContent.HostedPresentation
            }
            advanceFrame()
            checkNotNull(websiteView())
            advance(80)
            val loading = tag("artifact_preview_loading")
            loading.assertDoesNotExist()
            val preview = tag("artifact_preview")
            val frame = tag("artifact_preview_surface").bounds()
            val viewport = preview.bounds()
            assertEquals(viewport.left, frame.left)
            assertEquals(viewport.right, frame.right)
            assertEquals(viewport.bottom, frame.bottom)
            val theme = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            fun centerPixel(target: DpRect, origin: DpRect) =
                with(compose.density) {
                    val x = ((target.left + target.right) / 2 - origin.left).roundToPx()
                    val y = ((target.top + target.bottom) / 2 - origin.top).roundToPx()
                    preview.captureToImage().toPixelMap()[x, y]
                }
            assertEquals(theme.surface, centerPixel(frame, viewport))
            advance(200)
            loading.assertIsDisplayed()
            val settledFrame = tag("artifact_preview_surface").bounds()
            val settledViewport = preview.bounds()
            assertEquals(theme.surfaceContainerHigh, centerPixel(loading.bounds(), settledViewport))
            assertEquals(frame.width, settledFrame.width)
            assertEquals(frame.height, settledFrame.height)
            assertEquals(frame.left - viewport.left, settledFrame.left - settledViewport.left)
            assertEquals(frame.top - viewport.top, settledFrame.top - settledViewport.top)
        }
    }

    @Test
    fun presentationKeepsLoadingAcrossTheGrantAndStopsRetryingAfterTheFirstDocumentIsVisible() {
        val releaseGrant = CountDownLatch(1)
        val fixture =
            installAndOpen(openHub = true, awaitItem = { it.slides.title }) {
                beforeSitePreview = { releaseGrant.waitOrFail() }
            }
        val placeholder = tag("artifact_preview_loading")
        val frame = tag("artifact_preview_surface")
        val actionsControl = toolbarMore()
        val view =
            manualClock(releaseGrant) {
                text(fixture.slides.title).performClick()
                advance(160)
                placeholder.assertDoesNotExist()
                advance(160)
                placeholder.assertIsDisplayed()
                compose.waitUntil(10_000) {
                    advanceFrame()
                    hasAny(actionsControl)
                }
                val bounds = frame.bounds()
                assertNull(websiteView())
                releaseGrant.countDown()
                compose.waitUntil(10_000) {
                    advanceFrame()
                    loadedWebsiteUrl() != null
                }
                val web = checkNotNull(websiteView())
                placeholder.assertIsDisplayed()
                assertEquals(bounds, frame.bounds())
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
                waitGone(hasTestTag("artifact_preview_loading"), 5_000)
                assertEquals(bounds, frame.bounds())
                web
            }
        val bounds = frame.bounds()
        failWebsiteDocument(view)
        awaitText("Couldn’t load preview")
        assertEquals(bounds, frame.bounds())
        assertActionsEnabled("View source conversation")
        advance(6_000)
        assertNull(websiteView())
        assertEquals(1, fixture.requestedSiteGrants.size)
    }

    @Test
    fun presentationRefreshKeepsItsFrameAndSourceWhileCheckingAccess() {
        val releaseGrant = CountDownLatch(1)
        withInputMode(releaseGrant) {
            val fixture = installAndOpen(openHub = true, clickItem = { it.slides.title })
            val actionsControl = toolbarMore()
            waitExists(actionsControl)
            waitUntilMainIdle(10_000) {
                val grant = fixture.requestedSiteGrants.firstOrNull()
                grant != null && loadedWebsiteUrl() == grant
            }
            val actions = node(actionsControl)
            val surface = tag("artifact_preview_surface")
            val actionsBounds = actions.bounds()
            val surfaceBounds = assertSurfaceFillsPreviewBelowToolbar()
            val initialUrl = checkNotNull(loadedWebsiteUrl())
            commitWebsite(url = initialUrl, finish = false, scrollToY = 48)
            actions.focus().assertIsFocused()
            fixture.beforeSitePreview = { releaseGrant.await() }
            val model = artifactModel
            compose.runOnIdle {
                model.setActive(false)
                model.setActive(true)
            }
            // Let the detail response reach the main owner before the grant request begins.
            waitUntilMainIdle(10_000) { fixture.requestedSiteGrants.size == 2 }
            assertEquals(initialUrl, loadedWebsiteUrl())
            assertEquals(surfaceBounds, surface.bounds())
            assertEquals(actionsBounds, actions.assertIsFocused().bounds())
            releaseGrant.countDown()
            compose.waitUntil(10_000) { loadedWebsiteUrl() == fixture.requestedSiteGrants.last() }
            commitWebsite(url = fixture.requestedSiteGrants.last(), expectedScrollY = 48)
            assertEquals(surfaceBounds, surface.bounds())
            assertEquals(actionsBounds, actions.assertIsFocused().bounds())
            assertActionsEnabled("Open in browser", "View source conversation")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h360dp")
    fun presentationPreviewKeepsTheReadingPositionInAShortWindow() {
        installAndOpen(openHub = true, filter = "Presentations", clickItem = { it.slides.title })
        val surface = tag("artifact_preview_surface")
        awaitUrl(::loadedWebsiteUrl)
        val initialBounds = assertSurfaceFillsPreviewBelowToolbar()
        val initialView = checkNotNull(websiteView())
        commitWebsite(initialView, scrollToY = 48, expectedScrollY = 48)
        failWebsiteDocument(initialView, 404)
        awaitText("Source unavailable")
        assertEquals(initialBounds, surface.bounds())
        resumeArtifactRoute()
        awaitUrl(::loadedWebsiteUrl)
        commitWebsite(expectedScrollY = 48)
        assertEquals(initialBounds, surface.bounds())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactWebsiteRootTest : ArtifactCatalogRootTestFixture() {
    private fun openSite(
        cover: ByteArray? = null,
        title: String? = null,
        coverless: Boolean = false,
    ) =
        ArtifactApiFixture(
                app.fixture,
                websiteCover = cover,
                siteTitle = title,
                includeCoverlessSite = coverless,
            )
            .apply { install() }
            .also(::openWebsite)

    @Test
    fun browserReturnShowsDeniedStateWhenWebsiteAccessIsLost() =
        verifyBrowserReturnAfterAccessLoss(moveFocus = false)

    @Test
    fun browserReturnKeepsManualFocusWhenWebsiteAccessIsLost() =
        verifyBrowserReturnAfterAccessLoss(moveFocus = true)

    @Test
    fun browserReturnKeepsLinkedWebsiteFocusUntilAccessIsLost() {
        val recheckStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        withInputMode(release) {
            val fixture = ArtifactApiFixture(app.fixture, websiteCover = pngBytes(240, 320))
            openLinkedWebsite(fixture)
            val cover = hasTestTag("artifact_website_cover")
            waitExists(cover)
            val bounds = node(cover).bounds()
            assertEquals(20.dp, bounds.left)
            assertEquals(bounds.width.value * 4f / 3f, bounds.height.value, 1f)
            val browser = text("Open in browser")
            browser.performClick()
            assertExternalBrowserLaunched("https://fixture.okou.app/")
            failPath("/api/host/sites/fixture/preview", 404, latch = release) {
                recheckStarted.countDown()
            }
            resumeArtifactRoute()
            waitUntilMainIdle(10_000) { recheckStarted.count == 0L }
            browser.assertIsFocused()
            assertEquals(bounds, node(cover).bounds())
            release.countDown()
            awaitText("Source unavailable")
            browser.assertDoesNotExist()
            node(cover).assertDoesNotExist()
            tag("artifact_preview_title").assertIsDisplayed()
            desc("Back").focus().assertIsFocused()
        }
    }

    @Test
    fun linkedWebsiteWithoutCoverKeepsItsActionWhenNoBrowserIsAvailable() {
        val fixture = ArtifactApiFixture(app.fixture)
        openLinkedWebsite(fixture)
        tag("artifact_website_cover").assertDoesNotExist()
        assertTrue(fixture.requestedSiteCovers.isEmpty())
        val application = shadowOf(compose.activity.application)
        compose.runOnIdle { application.checkActivities(true) }
        try {
            val browser = text("Open in browser")
            browser.performClick()
            node(
                    hasText("Couldn’t open a browser.") and
                        hasAnyAncestor(hasTestTag("artifact_action_feedback")),
                )
                .assertIsDisplayed()
            tag("artifact_preview_title").assertIsDisplayed()
            browser.assertIsEnabled()
        } finally {
            compose.runOnIdle { application.checkActivities(false) }
        }
    }

    @Test
    fun linkedWebsiteWithFailedCoverKeepsItsBrowserAction() {
        verifyFailedSiteCover(ArtifactApiFixture(app.fixture, websiteCover = pngBytes(240, 320))) {
            openLinkedWebsite(it)
        }
        text("Open in browser").assertIsEnabled()
    }

    private fun verifyFailedSiteCover(
        fixture: ArtifactApiFixture,
        open: (ArtifactApiFixture) -> Unit,
    ) {
        val release = CountDownLatch(1)
        fixture.siteCoverResponse = {
            release.waitOrFail()
            statusResponse(404)
        }
        val loading = hasTestTag("artifact_preview_surface")
        withLatch(release) {
            open(fixture)
            waitUntilMainIdle(10_000) { fixture.requestedSiteCovers.isNotEmpty() }
            waitExists(loading)
        }
        waitGone(loading)
        tag("artifact_website_cover").assertDoesNotExist()
    }

    private fun openLinkedWebsite(fixture: ArtifactApiFixture) {
        fixture.install()
        app.fixture.historyReply = "[${fixture.site.title}](https://fixture.okou.app/)"
        startChat(fixture)
        clickAfter(fixture.site.title)
        awaitText("Open in browser")
    }

    private fun assertExternalBrowserLaunched(expectedUrl: String? = null) {
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, launch.action)
        if (expectedUrl != null) assertEquals(expectedUrl, launch.dataString)
    }

    private fun verifyBrowserReturnAfterAccessLoss(moveFocus: Boolean) {
        val release = CountDownLatch(1)
        withInputMode(release) {
            val fixture = openSite(coverless = true)
            val browser = text("Open in browser")
            browser.performClick()
            assertExternalBrowserLaunched()
            failPath("/api/artifacts/catalog/${fixture.site.id}", 403, latch = release)
            resumeArtifactRoute()
            browser.assertIsFocused()
            val back = desc("Back to artifacts")
            if (moveFocus) back.focus().assertIsFocused()
            release.countDown()
            waitGone(hasText("Open in browser"))
            awaitText("You don’t have access to this artifact")
            tag("artifact_preview_title").assertTextContains(fixture.site.title)
            if (moveFocus) back.assertIsFocused() else back.focus().assertIsFocused()
        }
    }

    @Test
    fun chatResourceSourceReturnsToTheSameWebsiteReadingPosition() {
        val fixture = ArtifactApiFixture(app.fixture, websiteCover = pngBytes(240, 680))
        installAndOpen(fixture, openResources = true, clickItem = { it.site.title })
        val website = hasTestTag("artifact_website_cover")
        waitExists(website)
        val source = tag("artifact_source_conversation")
        val initial = source.bounds()
        node(verticalScrollParent(website)).scrollBy(56f)
        val start = source.bounds()
        assertTrue(start.top < initial.top)
        source.performClick()
        tag("conversation").assertIsDisplayed()
        backToPreview()
        waitExists(website)
        assertEquals(start, source.assertIsFocused().bounds())
        tag("artifact_preview_scope_title").assertTextEquals("Chat resources")
    }

    @Test
    fun websiteDeniedOnSourceReturnKeepsKeyboardPagingAvailable() {
        val fixture = openSite(coverless = true)
        val source = tag("artifact_source_conversation")
        waitTag("artifact_source_conversation", 8_000)
        source.performClick()
        val back = desc("Back to artifact preview").assertIsDisplayed()
        failPath("/api/artifacts/catalog/${fixture.site.id}", 403)
        back.performClick()
        awaitText("You don’t have access to this artifact")
        source.assertDoesNotExist()
        text("Open in browser").assertDoesNotExist()
        desc(fixture.site.title).assertIsFocused()
        tag("image_viewer_pager").press(Key.DirectionRight)
        val next = hasContentDescription(fixture.coverlessSite.title)
        waitExists(next, 8_000)
        node(next).assertIsFocused()
    }

    @Test
    fun hiddenSourceKeepsTheAuthorizedWebsiteAndKeyboardPagingAvailable() {
        val fixture = openSite(coverless = true)
        val remote = app.fixture.rowEventTail()
        fun setSourceHidden(sequence: Long, hidden: Boolean) {
            val id = UUID.randomUUID().toString()
            remote.add(
                sequence to
                    chatEventWire(
                        id,
                        sequence,
                        kind = "sort_touched",
                        extra = ",\"hidden\":$hidden",
                    ),
            )
            compose.runOnIdle { ready.chats.refresh() }
        }
        val source = hasTestTag("artifact_source_conversation")
        waitExists(source, 8_000)
        node(source).performClick()
        desc("Back to artifact preview").assertIsDisplayed()
        setSourceHidden(24, true)
        awaitText("Open in browser")
        node(source).assertDoesNotExist()
        val viewport = desc(fixture.site.title).assertIsFocused()
        val browser = text("Open in browser")
        browser.focus()
        setSourceHidden(25, false)
        waitExists(source, 8_000)
        browser.assertIsFocused()
        setSourceHidden(26, true)
        waitGone(source, 8_000)
        browser.assertIsFocused()
        viewport.focus()
        tag("image_viewer_pager").press(Key.DirectionRight)
        waitDesc(fixture.coverlessSite.title, 8_000)
    }

    @Test
    fun websiteCoverUsesItsOriginalRatioAndOpensTheCanonicalAddressExternally() {
        val longTitle =
            "A deliberately long website title that keeps its full accessible name in the preview"
        val fixture = openSite(cover = pngBytes(240, 320), title = longTitle)
        waitTag("artifact_website_cover")
        val title = tag("artifact_preview_title").assertTextContains(fixture.site.title)
        val layout = title.textLayout()
        assertEquals(1, layout.lineCount)
        assertEquals(TextOverflow.Ellipsis, layout.layoutInput.overflow)
        val bounds = tag("artifact_website_cover").bounds()
        assertEquals(64.dp, tag("artifact_image_toolbar").bounds().height)
        assertEquals(20.dp, bounds.left)
        assertEquals(bounds.width.value * 4f / 3f, bounds.height.value, 1f)
        assertNull(websiteView())
        assertTrue(fixture.requestedSiteGrants.isEmpty())
        val open = text("Open in browser").assertHeightIsAtLeast(48.dp)
        open.performClick()
        assertExternalBrowserLaunched("https://fixture.okou.app/")
        resumeArtifactRoute()
        open.assertIsFocused()
    }

    @Test
    fun unavailableWebsiteCoverLeavesMetadataAndBrowserActionInPlace() {
        val fixture = ArtifactApiFixture(app.fixture, websiteCover = byteArrayOf(1))
        verifyFailedSiteCover(fixture) {
            it.install()
            openWebsite(it)
        }
        tag("artifact_preview_title").assertTextContains(fixture.site.title).assertIsDisplayed()
        awaitSource()
        tag("artifact_source_conversation").assertIsDisplayed()
        assertNull(websiteView())
        text("Open in browser").assertIsEnabled().performClick()
        assertExternalBrowserLaunched("https://fixture.okou.app/")
        assertTrue(fixture.requestedSiteGrants.isEmpty())
    }

    @Test
    fun failedWebsiteRefreshKeepsTheCoverAndReadingPosition() {
        val fixture = openSite(cover = pngBytes(240, 680))
        val website = hasTestTag("artifact_website_cover")
        waitExists(website)
        val displayedCover = node(website)
        val topBounds = displayedCover.bounds()
        node(verticalScrollParent(website)).scrollBy(180f)
        val readingBounds = displayedCover.bounds()
        assertTrue(readingBounds.top < topBounds.top)
        failPath("/api/artifacts/catalog/${fixture.site.id}", 503, "0")
        resumeArtifactRoute()
        // The read has exhausted its retries when the preview reports the failure.
        waitExists(hasText("Couldn’t load preview"))
        displayedCover.assertIsDisplayed()
        assertEquals(readingBounds, displayedCover.bounds())
    }
}
