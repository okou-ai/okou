package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogFailure
import ai.okou.android.artifacts.ArtifactCatalogSearchDebounceMillis
import ai.okou.android.artifacts.ArtifactCatalogState
import ai.okou.android.artifacts.ArtifactContent
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPage
import ai.okou.android.artifacts.ArtifactPreviewEdge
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
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.okouStyle
import ai.okou.android.state.SavedStatePolicy
import android.app.Activity
import android.content.Intent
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
import androidx.activity.ComponentDialog
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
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
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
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
import kotlin.math.abs
import kotlin.math.round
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

internal abstract class ArtifactCatalogRootTestFixture : MainActivityComposeFixture {
    protected open val composeConfig = ComposeUiTestConfig()
    @get:Rule override val compose by lazy { createAndroidComposeRule<MainActivity>(composeConfig) }

    internal val app
        get() = compose.activity.application as ChatListApplication

    private val sessionModel
        get() = ViewModelProvider(compose.activity)[SessionModel::class.java]

    internal val ready
        get() = checkNotNull(sessionModel.uiState.value.ready)

    internal val workspaceCache
        get() = checkNotNull(sessionModel.workspaceCache)

    internal val artifactModel
        get() = ready.artifacts

    internal val chatCatalog
        get() = ready.chatArtifacts.observeCatalog(ArtifactQuery(chatThreadId = CHAT_PERSONAL))

    @After
    fun close() {
        val application = RuntimeEnvironment.getApplication() as ChatListApplication
        application.responseGate.countDown()
        Closeable { application.cacheSnapshot.restore() }
            .use {
                application.fixture.use { compose.activityRule.scenario.close() }
            }
    }

    protected fun resumeArtifactRoute() {
        compose.activityRule.scenario.apply {
            moveToState(Lifecycle.State.CREATED)
            moveToState(Lifecycle.State.RESUMED)
        }
    }

    // Compose UI Test v2 waitUntil advances only its TestCoroutineScheduler; under Robolectric's
    // paused main looper, drain Android's main looper so viewModelScope continuations progress.
    internal fun waitUntilMainIdle(timeoutMillis: Long = 10_000, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    internal fun waitUntilMainIdle(
        conditionDescription: String,
        timeoutMillis: Long = 10_000,
        condition: () -> Boolean,
    ) {
        compose.waitUntil(conditionDescription, timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    protected fun awaitPreviewRefreshFailure(id: String) {
        val preview = artifactModel.observePreview(id)
        waitUntilMainIdle { preview.value?.problem == ArtifactProblem.Temporary }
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

    internal fun openArtifactsHub() {
        tag("workspace_search_entry").performClick()
        selectTab("Artifacts")
    }

    /** Back shows the search page, beside a wide window's chat, and the next one leaves search. */
    internal fun leaveArtifactsHub() {
        val back =
            compose.onNode(
                hasContentDescription("Back") and hasAnyAncestor(hasTestTag("chat_search")),
            )
        back.performClick()
        tag("search_type_All").assertIsSelected()
        back.performClick()
        tag("chat_search").assertDoesNotExist()
    }

    internal fun selectArtifactFilter(label: String) {
        tag("artifact_type_filter").performClick()
        compose
            .onNode(hasText(label) and hasAnyAncestor(isPopup()))
            .performScrollTo()
            .performClick()
    }

    protected fun assertArtifactFilterSelected(label: String) {
        tag("artifact_type_filter")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label))
    }

    protected fun openWebsite(fixture: ArtifactApiFixture) {
        openFilteredItem(fixture, "Websites", fixture.site.title)
        waitDesc("Open in browser")
    }

    protected fun openPresentation(fixture: ArtifactApiFixture) {
        openFilteredItem(fixture, "Presentations", fixture.slides.title)
        awaitUrl(::loadedWebsiteUrl)
    }

    /** An open preview is named by its file in the bar. */
    protected fun awaitPreview(title: String) =
        waitExists(hasTestTag("artifact_preview_title") and hasText(title))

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

    /** The source conversation is known once the preview's menu offers it. */
    protected fun awaitSource() {
        awaitFileAction(SOURCE_ACTION)
        closeArtifactActions()
    }

    protected fun openSource() {
        awaitFileAction(SOURCE_ACTION)
        text(SOURCE_ACTION).performClick()
    }

    /** The website action standing in the bar, apart from the one a page without a cover shows. */
    protected fun browserAction() = desc("Open in browser")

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

    internal fun awaitText(value: String, partial: Boolean = false) =
        compose.waitUntil(10_000) {
            compose
                .onAllNodesWithText(value, substring = partial)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }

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

    internal fun registerPlayers(autoReady: Boolean = true) =
        FakeMediaPlayerRegistry(autoReady = autoReady).also {
            app.mediaPlayerFactory = it.factory()
        }

    internal fun serverUrl(path: String) = app.fixture.server.url(path).toString()

    internal fun referenceJson(
        url: String,
        filename: String,
        targetId: String,
        contentType: String = "video/mp4",
        previewImageUrl: String? = null,
    ): MockResponse {
        val preview = previewImageUrl?.let { ""","previewImageUrl":"$it"""" }.orEmpty()
        return jsonResponse(
            """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"$filename","contentType":"$contentType"$preview,"downloadAllowed":true,"target":{"kind":"file","id":"$targetId"}}""",
        )
    }

    internal fun posterResponse(): MockResponse =
        MockResponse()
            .setHeader("Content-Type", "image/png")
            .setBody(Buffer().write(samplePngBytes()))
}

private const val REFRESH_FAILURE = "Couldn’t refresh. Showing the last loaded artifacts."

private const val EMPTY_ITEMS_JSON = """{"items":[]}"""

private val ArtifactCatalogRootTestFixture.realtime
    get() = app.realtimeService as TestRealtimeService

private fun ArtifactCatalogRootTestFixture.row(title: String) =
    hasText(title) and hasTestTag("artifact_row")

private const val SOURCE_ACTION = "View source conversation"

private fun ArtifactCatalogRootTestFixture.actionsFor(title: String) {
    val button = hasContentDescription("Artifact actions") and hasAnyAncestor(row(title))
    waitExists(button)
    compose.onNode(button).performClick()
}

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

private fun ArtifactCatalogRootTestFixture.openWorkspaceSearch(keyword: String) =
    tag("workspace_search_entry").performClick().let { search(keyword) }

private fun ArtifactCatalogRootTestFixture.awaitUrl(loaded: () -> String?) =
    compose.waitUntil(10_000) { loaded() != null }

private fun ArtifactCatalogRootTestFixture.surfaceBounds() =
    tag("artifact_preview_surface").bounds()

private fun ArtifactCatalogRootTestFixture.hasSkeletons() =
    hasAny(hasTestTag("artifact_row_skeleton"))

internal fun ArtifactCatalogRootTestFixture.assertShown(vararg labels: String) = labels.forEach {
    text(it).assertIsDisplayed()
}

internal fun ArtifactCatalogRootTestFixture.assertMissing(vararg labels: String) = labels.forEach {
    text(it).assertDoesNotExist()
}

internal fun ArtifactCatalogRootTestFixture.openChatAction(label: String) {
    desc("Chat actions").performClick()
    // On a short screen the menu scrolls.
    text(label).performScrollTo().performClick()
}

private val DpRect.cx
    get() = (left.value + right.value) / 2f

private val DpRect.cy
    get() = (top.value + bottom.value) / 2f

private fun SemanticsNodeInteraction.scrollBy(dy: Float) =
    performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, dy)) }

private fun SemanticsNodeInteraction.customActions() =
    fetchSemanticsNode().config[SemanticsActions.CustomActions]

private fun SemanticsNodeInteraction.assertTypography(
    fontSize: TextUnit,
    fontWeight: FontWeight? = null,
): TextLayoutResult =
    textLayoutResult().also { layout ->
        val style = layout.layoutInput.style
        assertEquals(fontSize, style.fontSize)
        assertEquals(
            okouStyle(FontFamily.Default, fontSize.value.toInt()).lineHeight,
            style.lineHeight,
        )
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

internal fun ArtifactCatalogRootTestFixture.clickAfter(label: String) {
    awaitText(label)
    text(label).performClick()
}

internal fun ArtifactCatalogRootTestFixture.waitTextGone(label: String) =
    compose.waitUntil(10_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty() }

internal fun ArtifactCatalogRootTestFixture.awaitLatch(
    latch: CountDownLatch,
    description: String = "latch released",
    timeoutMillis: Long = 10_000,
) = waitUntilMainIdle(description, timeoutMillis) { latch.count == 0L }

private fun ArtifactCatalogRootTestFixture.awaitRelatedChatsConfirmed(
    description: String = "confirmed related chats",
    extra: () -> Boolean = { true },
) {
    val chatResources = chatCatalog
    waitUntilMainIdle(description) {
        val related = chatResources.value.relatedChats.confirmed
        extra() && related?.created != null && related.communicating != null
    }
}

private fun ArtifactCatalogRootTestFixture.catalogItems(query: ArtifactQuery = ArtifactQuery()) =
    artifactModel.observeCatalog(query).value.page?.items

private fun ArtifactCatalogRootTestFixture.awaitRemovedFromCatalog(
    id: String,
    query: ArtifactQuery = ArtifactQuery(),
) =
    waitUntilMainIdle("refreshed catalog omits the original row") {
        catalogItems(query)?.none { it.id == id } == true
    }

internal fun ArtifactCatalogRootTestFixture.back() = compose.runOnIdle {
    compose.activity.onBackPressedDispatcher.onBackPressed()
}

private fun ArtifactCatalogRootTestFixture.assertPredictiveBackCancelThenCommit(
    sliding: SemanticsNodeInteraction,
    duringFirst: () -> Unit = {},
    afterCancel: () -> Unit = {},
    beforeCommit: () -> Unit = {},
) {
    PredictiveBackGesture(compose).apply {
        assertSlides(sliding)
        duringFirst()
        cancel()
        sliding.assertIsDisplayed()
        afterCancel()
        assertSlides(sliding)
        beforeCommit()
        commit()
    }
}

internal fun CountDownLatch.waitOrFail(seconds: Long = 10) = check(await(seconds, TimeUnit.SECONDS))

private fun ArtifactCatalogRootTestFixture.manualClock(
    vararg latches: CountDownLatch,
    block: () -> Unit,
) = releaseLatches(*latches) { compose.runWithManualClock(block) }

private fun <T> ArtifactCatalogRootTestFixture.manualClockResult(
    vararg latches: CountDownLatch,
    block: () -> T,
): T = releaseLatchesResult(*latches) { compose.runWithManualClockResult(block) }

private fun ArtifactCatalogRootTestFixture.withInputMode(
    vararg latches: CountDownLatch,
    touchMode: Boolean = false,
    fontScale: Float? = null,
    restoreQualifiers: Boolean = false,
    block: () -> Unit,
): Unit =
    releaseLatches(*latches) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val originalScale = RuntimeEnvironment.getFontScale()
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        instrumentation.setInTouchMode(touchMode)
        try {
            if (fontScale != null) RuntimeEnvironment.setFontScale(fontScale)
            recreate()
            block()
        } finally {
            if (restoreQualifiers) RuntimeEnvironment.setQualifiers(originalQualifiers)
            if (fontScale != null) RuntimeEnvironment.setFontScale(originalScale)
            instrumentation.resetInTouchMode()
        }
    }

internal fun ArtifactCatalogRootTestFixture.interceptCommands(
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
): (RecordedRequest) -> MockResponse? {
    val previous = app.fixture.commandResponse
    app.fixture.commandResponse = { request -> handler(request, previous) }
    return previous
}

internal fun ArtifactCatalogRootTestFixture.interceptPath(
    path: String,
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
) = interceptCommands { request, respond ->
    if (request.requestUrl?.encodedPath == path) handler(request, respond) else respond(request)
}

private fun ArtifactCatalogRootTestFixture.interceptChatRelations(
    children: () -> MockResponse = { jsonResponse(EMPTY_ITEMS_JSON) },
    communications: () -> MockResponse = { jsonResponse(EMPTY_ITEMS_JSON) },
) = interceptCommands { request, respond ->
    when (request.requestUrl?.encodedPath) {
        "/api/chat-threads/$CHAT_PERSONAL/relations/children" -> children()
        "/api/chat-threads/$CHAT_PERSONAL/relations/communications" -> communications()
        else -> respond(request)
    }
}

internal fun ArtifactCatalogRootTestFixture.failPath(
    path: String,
    code: Int,
    retryAfter: String? = null,
    whenFlag: AtomicBoolean? = null,
    oneShot: Boolean = false,
    latch: CountDownLatch? = null,
    onHit: (() -> Unit)? = null,
): (RecordedRequest) -> MockResponse? {
    val active = whenFlag ?: if (oneShot) AtomicBoolean(true) else null
    return interceptPath(path) { request, respond ->
        val shouldFail =
            when {
                active == null -> true
                oneShot -> active.getAndSet(false)
                else -> active.get()
            }
        if (shouldFail) {
            onHit?.invoke()
            latch?.waitOrFail()
            httpStatusResponse(code, retryAfter)
        } else respond(request)
    }
}

internal fun ArtifactCatalogRootTestFixture.holdPath(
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
    val previous = app.fixture.events
    app.fixture.events = { request ->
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
    ArtifactApiFixture(app.fixture).apply {
        install()
        block()
    }

private fun ArtifactCatalogRootTestFixture.startChat(
    fixture: ArtifactApiFixture = installFixture(),
    awaitItem: String? = null,
): ArtifactApiFixture {
    app.responseGate.countDown()
    clickAfter(fixture.sourceTitle)
    if (awaitItem != null) awaitText(awaitItem)
    return fixture
}

private fun ArtifactCatalogRootTestFixture.openFilteredItem(
    fixture: ArtifactApiFixture,
    filter: String?,
    clickTitle: String? = null,
) {
    app.responseGate.countDown()
    awaitText(fixture.sourceTitle)
    openArtifactsHub()
    if (filter != null) selectArtifactFilter(filter)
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
        fixture
            ?: ArtifactApiFixture(
                app.fixture,
                includeVideo = includeVideo,
                extraFiles = extraFiles,
            )
    api.install()
    api.setup()
    if (openHub) openFilteredItem(api, filter)
    else {
        app.responseGate.countDown()
        awaitText(api.sourceTitle)
        if (openResources) {
            text(api.sourceTitle).performClick()
            openChatAction("Chat resources")
        } else if (openChat) text(api.sourceTitle).performClick()
    }
    awaitItem?.invoke(api)?.let { awaitText(it) }
    clickItem?.invoke(api)?.let { clickAfter(it) }
    return api
}

internal fun samplePngBytes(): ByteArray =
    Base64.getDecoder()
        .decode(
            "iVBORw0KGgoAAAANSUhEUgAAAEAAAAAwCAIAAAAuKetIAAAAZElEQVR4nO3PUQkAIBTAwBfMsBaxmyH8OITBAtxm7fN1wwUNaEEDWtCAFjSgBQ1oQQNa0IAWNKAFDWhBA1rQgBY0oAUNaEEDWtCAFjSgBQ1oQQNa0IAWNKAFDWhBA1rQgBY8dgGMXi0e63sIfgAAAABJRU5ErkJggg==",
        )

class ArtifactWorkflowResourcesApplication : ChatListApplication() {
    override fun onCreate() {
        super.onCreate()
        workflows = fixture.service.workflowService
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h850dp", application = ChatListApplication::class)
internal class ArtifactActionsRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun editorCanFavoriteFromResourcesAndRemoveFromTheDirectoryWithoutOwnerControls() {
        val api = installAndOpen(openResources = true) { editorIds = setOf(checklist.id) }
        actionsFor(api.checklist.title)
        awaitText("Add to favorites")
        text("Delete").assertDoesNotExist()
        text("Add to favorites").performClick()
        waitUntilMainIdle("favorite confirmed") { api.checklist.id in api.favoriteIds }
        waitExists(row(api.checklist.title) and hasContentDescription("Favorites"))
        back()
        back()
        openArtifactsHub()
        selectArtifactFilter("Favorites")
        actionsFor(api.checklist.title)
        awaitText("Remove from favorites")
        text("Delete").assertDoesNotExist()
        text("Remove from favorites").performClick()
        awaitText("No favorites yet")
        assertFalse(api.checklist.id in api.removedCatalogIds)
    }

    @Test
    fun ownerDeletionRequiresConfirmationAndKeepsTheUnavailableRelation() {
        val api = installAndOpen(openHub = true) { favoriteIds = setOf(site.id) }
        actionsFor(api.site.title)
        clickAfter("Delete")
        awaitText("“${api.site.title}” and all its published versions will go offline.")
        text("Cancel").performClick()
        waitTextGone("Delete artifact?")
        actionsFor(api.site.title)
        clickAfter("Delete")
        awaitText("Delete artifact?")
        assertTrue(api.removedCatalogIds.isEmpty())
        text("Delete").performClick()
        waitTextGone(api.site.title)
        selectArtifactFilter("Favorites")
        actionsFor("Unavailable")
        assertMissing(api.site.title, "Delete")
        clickAfter("Remove from favorites")
        awaitText("No favorites yet")
        assertTrue(api.favoriteIds.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h640dp")
    fun deletingAnEarlierRowKeepsTheOpenWebsiteReadingPosition() {
        val api =
            installAndOpen(
                ArtifactApiFixture(app.fixture, websiteCover = testPngBytes(240, 680)),
                openHub = true,
                clickItem = { it.site.title },
            )
        val cover = hasTestTag("artifact_website_cover")
        waitExists(cover)
        val displayed = node(cover)
        val top = displayed.bounds().top
        node(verticalScrollParent(cover)).scrollBy(180f)
        val reading = displayed.bounds()
        assertTrue(reading.top < top)

        actionsFor(api.checklist.title)
        clickAfter("Delete")
        awaitText("Delete artifact?")
        text("Delete").performClick()
        awaitRemovedFromCatalog(api.checklist.id)
        waitTextGone("Delete artifact?")
        displayed.assertIsDisplayed()
        assertEquals(reading, displayed.bounds())
    }

    @Test
    fun sharedFavoriteShowsTheFileWithoutGrantingExportOrManagement() {
        val api =
            installAndOpen(openHub = true, filter = "Favorites") {
                favoriteIds = setOf(checklist.id)
                editorIds = setOf(checklist.id)
            }
        clickAfter(api.checklist.title)
        awaitText("Check the release notes", partial = true)
        openArtifactActions()
        awaitText("Remove from favorites")
        assertMissing("Save file", "Share file", "Manage access", "Delete")
    }

    @Test
    fun favoritePreviewKeepsFailedDeleteOpenAndReturnsToTheDirectoryOnRetry() {
        val api =
            installAndOpen(openHub = true, filter = "Favorites") {
                favoriteIds = setOf(checklist.id)
            }
        failPath("/api/artifacts/catalog/${api.checklist.id}", 403, oneShot = true)
        app.fixture.interceptCommandPath("/api/artifacts/${api.checklist.id}/visibility") {
            jsonResponse(
                """{"artifactId":"${api.checklist.id}","kind":"file","visibility":"private","ownerUrl":"https://app.okou.ai/artifacts/checklist1.md","shareUrl":null,"shortUrl":null,"organization":{"id":"org","name":"Launch team"}}""",
            )
        }
        clickAfter(api.checklist.title)
        awaitText("Check the release notes", partial = true)
        openArtifactActions()
        awaitText("Remove from favorites")
        text("Save file").assertIsEnabled()
        desc("Share file").assertExists()
        awaitText("Manage access")
        text("Delete").performScrollTo().performClick()
        awaitText("Delete artifact?")
        text("Delete").performClick()
        awaitText("Couldn’t delete artifact.")
        assertTrue(api.removedCatalogIds.isEmpty())
        text("Delete").assertIsEnabled().performClick()
        awaitText("Unavailable")
        assertArtifactFilterSelected("Favorites")
        assertMissing(api.checklist.title, "Delete artifact?")
        assertTrue(api.checklist.id in api.removedCatalogIds)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h820dp", application = ChatListApplication::class)
internal class ArtifactSearchCatalogRootTest : ArtifactCatalogRootTestFixture() {
    /** The heading of the artifacts among all results, which carries their count. */
    private val artifactsHeading =
        hasText("Artifacts") and hasAnyAncestor(hasTestTag("chat_search_results"))

    private fun findSummary(): ArtifactApiFixture {
        val fixture = installAndOpen()
        openWorkspaceSearch("summary")
        awaitText(fixture.summary.title)
        waitExists(
            artifactsHeading and
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Results: 1"),
        )
        return fixture
    }

    private fun denyCatalog() = failPath("/api/artifacts/catalog", 403)

    private fun assertNoArtifactCount() = node(artifactsHeading).assertDoesNotExist()

    @Test
    fun returningToAllAfterDirectoryRemovalRechecksTheSameKeyword() {
        val fixture = findSummary()
        fixture.removedCatalogIds = setOf(fixture.summary.id)
        selectTab("Artifacts")
        awaitText("No matching artifacts")
        assertNoArtifactCount()
        selectTab("All")
        waitExists(hasText("No results"))
        assertNoArtifactCount()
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

    @Test
    fun recreatedArtifactHubReturnsKeyboardFocusToWorkspaceSearch() = withInputMode {
        installAndOpen()
        val entry = tag("workspace_search_entry")
        entry.focus().assertIsFocused().press(Key.Enter)
        val category = selectTab("Artifacts").assertIsSelected()
        recreate()
        category.assertIsDisplayed().assertIsSelected()
        val back = node(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("chat_search")))
        back.performClick()
        tag("search_type_All").assertIsSelected().assertIsFocused()
        back.performClick()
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
            httpStatusResponse(403)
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
        openWorkspaceSearch("launch")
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
        val query = openWorkspaceSearch("launch")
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
        tag("search_type_All").assertIsSelected()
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
            waitUntilMainIdle("catalog refreshed without the removed rows") {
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
        // Whole pixels: the list keeps half a pixel aside and may apply it at its next layout.
        list.scrollBy(
            with(compose.density) { round((neighborBounds.height / 2 - visibleHeight).toPx()) },
        )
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
        releaseLatches(release) {
            compose.waitUntil(5_000) { thumbnailColor() == original }
            val replacementUrl = app.fixture.server.url("/artifact-bytes/image-preview").toString()
            fixture.imageThumbnailUrl = replacementUrl
            resumeArtifactRoute()
            waitUntilMainIdle("replacement thumbnail in refreshed catalog", 5_000) {
                catalogItems()?.firstOrNull { it.id == fixture.image.id }?.thumbnail ==
                    replacementUrl
            }
            awaitLatch(requested, "replacement thumbnail request", 5_000)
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
        val releaseCatalog = CountDownLatch(1)
        val fixture = installFixture { beforeCatalog = { releaseCatalog.waitOrFail() } }
        withInputMode(releaseCatalog, touchMode = true, fontScale = 2f) {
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
                    1 -> httpStatusResponse(503, "4").also { release.await() }
                    2 -> httpStatusResponse(503).also { releaseRetry.await() }
                    else -> httpStatusResponse(503)
                }
            }
        val failureText = "Couldn’t load"
        releaseLatches(release, releaseRetry) {
            openArtifactsHub()
            waitUntilMainIdle { attempts.size == 1 && hasSkeletons() }
            text(failureText).assertDoesNotExist()
            release.countDown()
            compose.waitThroughRetries {
                assertTrue(hasSkeletons())
                attempts.size == 2
            }
        }
        compose.waitForRetryError(failureText)
        desc("Search").assertIsDisplayed()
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
        interceptChatRelations(
            communications = {
                communication.await()
                val items =
                    if (related.get())
                        """{"threadId":"$CHAT_IN_PROJECT","title":"Related conversation","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}"""
                    else ""
                jsonResponse("""{"items":[$items]}""")
            },
        )
        val art = tag("content-empty-illustration")
        releaseLatches(communication) {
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
        releaseLatches(release) {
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
        failPath("/api/artifacts/catalog", 400, whenFlag = failRefresh, oneShot = true)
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
            releaseLatchesResult(releaseFailure) {
                openChatResources(fixture.sourceTitle)
                awaitText(fixture.summary.title)
                val list = tag("chat_resources_list")
                list.performScrollToKey(fixture.site.id)
                // The related-chats skeleton also changes the list's scroll limit.
                awaitRelatedChatsConfirmed("held append and confirmed related chats") {
                    appendRequests.get() == 1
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
        val cache = workspaceCache
        waitUntilMainIdle { runBlocking { cache.loadArtifactCatalog(CHAT_PERSONAL) == null } }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h560dp")
    fun workspaceKeepsTheRetainedPageAndResumesItsFailedCursor() {
        val releaseFailure = CountDownLatch(1)
        val fixture = installAndOpen { pageSize = 4 }
        val appendRequests = interceptFirstAppendFailure("4", releaseFailure)
        val retained = text(fixture.slides.title)
        val before =
            releaseLatchesResult(releaseFailure) {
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
                deny?.get() == true -> httpStatusResponse(403)
                request.requestUrl?.queryParameter("cursor") == cursor &&
                    requests.incrementAndGet() == 1 -> {
                    release.waitOrFail()
                    httpStatusResponse(400)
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
        app.fixture.historyDetail = { httpStatusResponse(403) }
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
        feedback.assertTypography(15.sp)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h850dp")
    fun workspaceResumesFailedFilteredEdgeAndKeepsFocusOnArrival() = compose.withKeyboardInput {
        val fixture = ArtifactApiFixture(app.fixture, includeGalleryImages = true)
        fixture.pageSize = 1
        fixture.install()
        val appends = AtomicInteger()
        val releaseList = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        interceptCommands { request, respond ->
            val url = checkNotNull(request.requestUrl)
            if (
                url.encodedPath == "/api/artifacts/catalog" &&
                    url.queryParameter("kind") == "file" &&
                    url.queryParameter("keyword") == "Launch" &&
                    url.queryParameter("cursor") == "1"
            ) {
                when (appends.incrementAndGet()) {
                    1 -> releaseList.waitOrFail()
                    2 -> return@interceptCommands MockResponse().setResponseCode(400)
                    3 -> releaseRetry.waitOrFail()
                }
            }
            respond(request)
        }
        releaseLatches(releaseList, releaseRetry) {
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            openArtifactsHub()
            selectArtifactFilter("Files")
            val query = tag("chat_search_query")
            query.performTextReplacement("Launch")
            awaitText(fixture.summary.title)
            compose.waitUntil(5_000) { appends.get() >= 1 }
            text(fixture.summary.title).performClick()
            awaitText("Couldn’t load more")
            assertPassiveStatus("Couldn’t load more")
            awaitText("help teams move ongoing work forward", partial = true)
            assertEquals(2, appends.get())

            resumeArtifactRoute()
            compose.waitUntil(5_000) { appends.get() >= 3 }
            val focused = desc("Back to artifacts")
            focused.focus()
            assertPassiveEdgeLoader("Loading more artifacts…")
            text("Loading more artifacts…").assertDoesNotExist()
            releaseRetry.countDown()

            val next = awaitPagingActions(fixture.summary.title)
            focused.assertIsFocused().assertIsDisplayed()
            desc("Loading more artifacts…").assertDoesNotExist()
            pageForward(next)
            waitExists(
                hasTestTag("artifact_image_transform") and
                    hasContentDescription(fixture.galleryImages.first().title),
                5_000,
            )
            backToArtifacts()
            text(fixture.summary.title).assertIsDisplayed().assertIsFocused()
            assertArtifactFilterSelected("Files")
            query.assertTextContains("Launch")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h850dp")
    fun chatResourcesContinuesTheCanceledCursorAfterReturningToTheForeground() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.pageSize = 1
        fixture.install()
        val appends = AtomicInteger()
        val releaseOld = CountDownLatch(1)
        interceptCommands { request, respond ->
            val url = checkNotNull(request.requestUrl)
            if (
                url.encodedPath == "/api/artifacts/catalog" &&
                    url.queryParameter("chatThreadId") == CHAT_PERSONAL &&
                    url.queryParameter("cursor") == "1" &&
                    appends.incrementAndGet() <= 2
            ) {
                releaseOld.waitOrFail()
            }
            respond(request)
        }
        releaseLatches(releaseOld) {
            app.responseGate.countDown()
            openChatResources(fixture.sourceTitle)
            awaitText(fixture.checklist.title)
            compose.waitUntil(5_000) { appends.get() >= 1 }
            text(fixture.checklist.title).performClick()
            compose.waitUntil(5_000) { appends.get() >= 2 }
            waitDesc("Loading more artifacts…", 5_000)
            text("Loading more artifacts…").assertDoesNotExist()
            val model = ready.chatArtifacts
            val visit = checkNotNull(model.previewVisit)
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            waitUntilMainIdle("stopped preview continuation is canceled", 5_000) {
                !model.active && visit.edge == ArtifactPreviewEdge.Idle
            }
            assertEquals(2, appends.get())
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(5_000) { appends.get() >= 3 }

            awaitText("Check the release notes", partial = true)
            pageForward(awaitPagingActions(fixture.checklist.title))
            awaitText("help teams move ongoing work forward", partial = true)
            assertEquals(3, appends.get())
        }
    }

    private fun awaitPagingActions(title: String): SemanticsNodeInteraction {
        val target =
            hasContentDescription(title) and
                SemanticsMatcher("has paging actions") {
                    it.config.getOrNull(SemanticsActions.CustomActions)?.isNotEmpty() == true
                }
        waitExists(target, 5_000)
        return node(target)
    }

    private fun pageForward(page: SemanticsNodeInteraction) {
        val action = page.customActions().single()
        compose.runOnIdle { assertTrue(action.action()) }
    }

    private fun assertPassiveStatus(label: String) {
        text(label).assertIsDisplayed().assertHasNoClickAction().assertPoliteLiveRegion()
    }

    private fun assertPassiveEdgeLoader(description: String) {
        desc(description).assertIsDisplayed().assertHasNoClickAction().assertPoliteLiveRegion()
    }

    private fun installRelatedChats(
        fixture: ArtifactApiFixture,
        communicationStatus: AtomicInteger = AtomicInteger(200),
    ) {
        fixture.install()
        installSecondChat(fixture.sourceTitle, "Handoff conversation")
        interceptChatRelations(
            children = {
                jsonResponse(
                    """{"items":[{"id":"$CHAT_PERSONAL","threadId":"$CHAT_IN_PROJECT","title":"Original title","status":"idle","sourceRunId":"$CHAT_PERSONAL","createdAt":"2026-01-01T00:00:00Z"}]}""",
                )
            },
            communications = {
                if (communicationStatus.get() != 200) httpStatusResponse(communicationStatus.get())
                else
                    jsonResponse(
                        """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Handoff conversation","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                    )
            },
        )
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
                    httpStatusResponse(404).also { reads.incrementAndGet() }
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
        assertPredictiveBackCancelThenCommit(
            chat,
            duringFirst = { desc("Play", useUnmergedTree = true).assertExists() },
            afterCancel = { assertEquals(before, reads.get()) },
            beforeCommit = {
                assertEquals(before, reads.get())
                assertEquals(beforeDetails, details.get())
            },
        )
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
        assertPredictiveBackCancelThenCommit(
            chat,
            duringFirst = {
                underlay.assertExists()
                tag("chat_artifact_resources").assertDoesNotExist()
            },
            afterCancel = { underlay.assertDoesNotExist() },
            beforeCommit = { underlay.assertExists() },
        )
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
        row.assertIsDisplayed().assertIsNotFocused()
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
        awaitPreview(fixture.summary.title)
        // A refresh adds a second page while the file covers the list.
        val catalog = chatCatalog
        fixture.removedCatalogIds = emptySet()
        realtime.invalidate()
        waitUntilMainIdle { catalog.value.page?.nextCursor == "2" }
        val nextPage = CHAT_PERSONAL to "2"
        assertPredictiveBackCancelThenCommit(
            preview,
            duringFirst = { tag("chat_resources_list", useUnmergedTree = true).assertExists() },
            afterCancel = { assertTrue(nextPage !in fixture.catalogScopes) },
            beforeCommit = {
                compose.runOnIdle {
                    assertNull(catalog.value.reading)
                    assertEquals("2", catalog.value.page?.nextCursor)
                }
            },
        )
        awaitText(fixture.slides.title)
        assertEquals(1, fixture.catalogScopes.count { it == nextPage })
    }

    @Test
    fun staleChatResourcesRestoreWhileSyncingAndRefreshFailureKeepsRows() {
        val fixture = installAndOpen()
        val item = ArtifactItem(fixture.summary.id, fixture.summary.title, ArtifactKind.File, 1_000)
        val cache = workspaceCache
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
    fun refreshingACachedChatRowKeepsThePendingDeleteAndItsFailure() {
        val fresh = CountDownLatch(1)
        val deleting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val api = installAndOpen { beforeCatalog = { fresh.waitOrFail(15) } }
        val cached = ArtifactItem(api.checklist.id, api.checklist.title, ArtifactKind.File, 1_000)
        seedChatCatalog(listOf(cached), ageMinutes = 1)
        failPath(
            "/api/artifacts/catalog/${cached.id}",
            403,
            oneShot = true,
            latch = release,
            onHit = { deleting.countDown() },
        )
        releaseLatches(fresh, release) {
            openChatResources(api.sourceTitle)
            actionsFor(cached.title)
            clickAfter("Delete")
            awaitText("Delete artifact?")
            text("Delete").performClick()
            awaitLatch(deleting, "delete request started")

            fresh.countDown()
            waitUntilMainIdle("live catalog confirms the cached row's owner") {
                chatCatalog.value.page?.items?.any { it.id == cached.id && it.isOwner == true } ==
                    true
            }
            text("Cancel").assertIsNotEnabled()
            release.countDown()
            awaitText("Couldn’t delete artifact.")
            text("Delete").assertIsEnabled()
        }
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
        releaseLatches(fresh) {
            openChatResources(fixture.sourceTitle)
            clickAfter(fixture.checklist.title)
            val current =
                hasContentDescription(fixture.checklist.title) and hasCustomAction("Next item")
            waitExists(current, 8_000)
            assertEquals(listOf("1" to null), continuation.toList())
            val action = node(current).customActions().single { it.label == "Next item" }
            compose.runOnIdle { assertTrue(action.action()) }
            awaitText("Positioning:", partial = true)
            tag("artifact_preview_title").assertTextEquals(fixture.summary.title)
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

    private fun openCatalog() = installAndOpen(openHub = true, awaitItem = { it.summary.title })

    private fun failCatalogRefresh() {
        failPath("/api/artifacts/catalog", 400, oneShot = true)
        resumeArtifactRoute()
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
        return releaseLatchesResult(release) {
            openChatResources(fixture.sourceTitle)
            whilePending()
        } to respond
    }

    private fun seedChatCatalog(
        items: List<ArtifactItem>,
        ageMinutes: Int,
        cursor: String? = null,
    ) {
        waitUntilMainIdle {
            ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready !=
                null
        }
        val confirmed =
            ConfirmedArtifactCatalog(
                ArtifactPage(items, cursor),
                System.currentTimeMillis() - ageMinutes * 60_000L,
            )
        runBlocking {
            workspaceCache.saveArtifactCatalog(CHAT_PERSONAL, confirmed, appendedTo = null)
        }
    }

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
                setupWorkflowResources("   ", seedTitle = "   ", interceptRelations = true) {
                    request,
                    respond ->
                    if (request.requestUrl?.encodedPath == "/api/workflows") {
                        if (requestCount.incrementAndGet() == 1) firstRead.await()
                        if (workflowVisible.get()) respond(request) else jsonResponse("[]")
                    } else respond(request)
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
            awaitRelatedChatsConfirmed()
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
            text("Previously triggered workflows").assertDoesNotExist()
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
        releaseLatches(releaseFirstRead) {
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
        releaseLatches(releaseArtifacts, releaseRelated) {
            val failing = AtomicBoolean(false)
            val (artifacts, workflows) =
                setupWorkflowResources(
                    "Weekly release workflow",
                    interceptRelations = true,
                    communications = {
                        if (failing.get())
                            httpStatusResponse(400).also { releaseRelated.waitOrFail() }
                        else jsonResponse(EMPTY_ITEMS_JSON)
                    },
                ) { request, respond ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog" ->
                            if (failing.get())
                                httpStatusResponse(400).also { releaseArtifacts.waitOrFail() }
                            else respond(request)
                        "/api/workflows" ->
                            if (failing.get()) httpStatusResponse(400) else respond(request)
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
        interceptRelations: Boolean = false,
        communications: () -> MockResponse = { jsonResponse(EMPTY_ITEMS_JSON) },
        onCommand: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
    ): Pair<ArtifactApiFixture, WorkflowApiFixture> {
        val artifacts = installFixture()
        val workflows =
            WorkflowApiFixture(chats = app.fixture).apply { this.releaseTitle = releaseTitle }
        interceptCommands(onCommand)
        if (interceptRelations) interceptChatRelations(communications = communications)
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
        val store = workspaceCache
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
        clickCatalogEmptyAction("Clear search")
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
        text.assertTypography(15.sp, FontWeight.SemiBold)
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
        waitUntilMainIdle("catalog starts ${query.keyword} search") {
            catalog.value.let { it.reading != null || condition(it) }
        }
        if (catalog.value.reading != null) {
            shadowOf(Looper.getMainLooper())
                .idleFor(ArtifactCatalogSearchDebounceMillis, TimeUnit.MILLISECONDS)
        }
        waitUntilMainIdle(conditionDescription) { condition(catalog.value) }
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
            releaseLatches(refresh) {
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
        assertEquals(OkouControl.chipHeight, filters.height)
        assertEquals(8.dp, today.top - filtersTouchBottom)
        assertEquals(14.dp, today.top - filters.bottom)
        val nextDay = text("Yesterday").assertIsDisplayed().bounds()
        val slidesDay = text(olderArtifactHeading(fixture.slides)).assertIsDisplayed().bounds()
        val imageDay = text(olderArtifactHeading(fixture.image)).assertIsDisplayed().bounds()
        assertEquals("Title bounds $title in row $first", 72.dp, first.height)
        assertTrue(title.top - first.top >= 10.dp)
        assertEquals(72.dp, title.left - first.left)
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
        releaseLatches(firstPage) {
            awaitText(fixture.sourceTitle)
            assertTrue(fixture.catalogQueries.isEmpty())
            openArtifactsHub()
            tag("artifact_catalog").assertIsDisplayed()
            desc("Search").assertIsDisplayed()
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
        tag("artifact_preview_title").assertTextEquals(fixture.summary.title)
        awaitFileAction("Details")
        text("Save file").assertDoesNotExist()
        text("Details").performClick()
        // What the page's header used to say is kept in the sheet.
        awaitText("Preview only")
        text(fixture.sourceTitle).assertIsDisplayed()
        compose.runOnIdle {
            val sheet = checkNotNull(ShadowDialog.getLatestDialog())
            (sheet as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        waitGone(hasText("Preview only"))
        openSource()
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
            awaitPreview(fixture.summary.title)
            backToArtifacts()
            text(fixture.summary.title).assertIsDisplayed().assertIsNotFocused()
            tag("search_type_Artifacts").assertIsSelected().assertIsNotFocused()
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
        openSource()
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
    fun catalogBackKeepsFindWithoutReplayingKeyboardFocus() = withInputMode {
        installAndOpen(openChat = true, awaitItem = { "Native history reply" })
        openChatAction("Find messages")
        val query = tag("conversation_find_query")
        query.assertIsFocused().performTextReplacement("Native history")
        waitExists(hasFindMatchCount(1))
        openArtifactsHub()
        assertToolbarButtonSize("Back")
        leaveArtifactsHub()
        query.assertTextContains("Native history").assertIsNotFocused()
        waitExists(hasFindMatchCount(1))
        val result = text("Native history reply")
        result.performClick()
        waitTag("conversation_find_hit")
        desc("Back").performClick()
        waitExists(hasFindMatchCount(1))
        result.assertIsFocused()
        openArtifactsHub()
        leaveArtifactsHub()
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

    private fun saveChecklist(fixture: ArtifactApiFixture, openDestination: () -> OutputStream) {
        compose.runOnIdle { artifactModel.save(fixture.checklist.id, openDestination) }
    }

    private fun ByteArrayOutputStream.assertChecklistSaved(fixture: ArtifactApiFixture) {
        assertEquals(fixture.checklistBody, toString(Charsets.UTF_8.name()))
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
        val previewTitle = tag("artifact_preview_title").assertTextEquals(fixture.checklist.title)
        selectArtifactFilter("Images")
        waitUntilMainIdle { fixture.catalogQueries.contains("image" to null) }
        previewTitle.assertTextEquals(fixture.checklist.title).assertIsDisplayed()
        checkSaveFileAction(close = true)
        val model = artifactModel
        fun awaitSaveResult(result: ArtifactSaveResult) {
            val expected = fixture.checklist.id to result
            // Deliver the network result before asking Compose to synchronize the UI.
            waitUntilMainIdle { model.saveResult.value == expected }
        }
        val saved = ByteArrayOutputStream()
        saveChecklist(fixture) { saved }
        awaitSaveResult(ArtifactSaveResult.Saved)
        text("File saved").assertIsDisplayed()
        saved.assertChecklistSaved(fixture)
        fixture.downloadGranted = false
        saveChecklist(fixture) { error("Denied save opened the destination") }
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
        releaseLatches(finishDownload) {
            saveChecklist(fixture) { saved }
            waitUntilMainIdle { fixture.requestedDownloads.isNotEmpty() }
            text(fixture.summary.title).performClick()
            checkSaveFileAction(enabled = false, close = true)
            finishDownload.countDown()
            waitUntilMainIdle { model.saveResult.value == null }
            text("File saved").assertDoesNotExist()
            text(fixture.checklist.title).performClick()
            fixture.checklistBody.lines().forEach { awaitText(it.substringAfter(". ")) }
            checkSaveFileAction(enabled = true)
        }
        saved.assertChecklistSaved(fixture)
        text("File saved").assertDoesNotExist()
    }

    @Test
    fun saveRetriesTheGrantButDoesNotReplayADestinationWrite() {
        val grantAttempts = AtomicInteger()
        val fixture = installAndOpen(openHub = true, clickItem = { it.checklist.title })
        interceptPath("/api/artifact-references/checklist1.md/download") { req, respond ->
            if (grantAttempts.incrementAndGet() <= 2) httpStatusResponse(503, "0") else respond(req)
        }
        awaitFileAction("Save file")
        closeArtifactActions()
        val saved = ByteArrayOutputStream()
        val destinationAttempts = AtomicInteger()
        saveChecklist(fixture) {
            destinationAttempts.incrementAndGet()
            saved
        }
        awaitText("File saved")
        assertEquals(3, grantAttempts.get())
        assertEquals(1, destinationAttempts.get())
        saved.assertChecklistSaved(fixture)
        saveChecklist(fixture) {
            destinationAttempts.incrementAndGet()
            throw IOException("Document provider failed after being invoked")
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
        releaseLatches(firstPage) {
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
        title.assertTypography(17.sp, FontWeight.Normal)
        assertEquals(72.dp, title.bounds().left - row.bounds().left)
        row.performClick()
        awaitPreview(fixture.summary.title)
        text("Save file").assertDoesNotExist()
        desc("Back to chat resources").performClick()
        tag("chat_artifact_resources").assertIsDisplayed()
        awaitText(fixture.slides.title)
        desc("Back").performClick()
        tag("conversation").assertIsDisplayed()
        val previousPageRequests = fixture.catalogScopes.size
        val reopened = CountDownLatch(1)
        fixture.beforeCatalog = { reopened.await() }
        releaseLatches(reopened) {
            openChatAction("Chat resources")
            text(fixture.slides.title).assertIsDisplayed()
        }
        waitUntilMainIdle { fixture.catalogScopes.size > previousPageRequests }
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
        startChat(fixture, fixture.checklist.title)
        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        val summary = node(hasText(fixture.summary.title) and button)
        val checklist = node(hasText(fixture.checklist.title) and button)
        val picture = hasContentDescription("Preview ${fixture.image.title}") and button
        val image = node(picture)
        val intro = text("The release summary is ready.")
        val summaryBounds = summary.assertHeightIsAtLeast(60.dp).bounds()
        val checklistBounds = checklist.bounds()
        assertEquals(12.dp, summaryBounds.top - intro.bounds().bottom)
        assertEquals(8.dp, checklistBounds.top - summaryBounds.bottom)
        assertEquals(8.dp, image.bounds().top - checklistBounds.bottom)
        // A card reads its own reference for its size and picture, never the catalog.
        assertTrue(fixture.catalogScopes.isEmpty())
        summary.focus().assertIsFocused().press(Key.Enter)
        awaitPreview("summary.md")
        tag("artifact_preview").assertIsDisplayed()
        text("Save file").assertDoesNotExist()
        assertTrue("/api/artifact-references/artifacts2.md" in fixture.requestedReferences)
        assertTrue(fixture.catalogScopes.isEmpty())
        desc("Back").performClick()
        waitExists(picture)
        summary.assertIsFocused()
        image.performClick()
        waitTag("artifact_image_toolbar")
        desc("Back").performClick()
        waitExists(picture and isFocused())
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
        val latestItems =
            listOf(
                text(fixture.summary.title),
                text(fixture.checklist.title),
                desc("Preview ${fixture.image.title}"),
                text(note),
                text(handoff),
                tag("remaining-artifacts-rail"),
            )
        assertEquals(
            listOf(8.dp, 8.dp, 12.dp, 12.dp, 8.dp),
            latestItems
                .map { it.bounds() }
                .zipWithNext { above, below -> below.top - above.bottom },
        )
        val site = text(fixture.site.title).bounds()
        val slides = text(fixture.slides.title).bounds()
        assertEquals(site.top, slides.top)
        assertEquals(8.dp, slides.left - site.right)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun inlineArtifactPreviewReturnsToTheFindHit() = withInputMode {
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
        awaitPreview("summary.md")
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
    fun chatResourcesReturnsToTheReadingPositionAndFindQuery() = withInputMode {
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
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactPreviewRootTest : ArtifactCatalogRootTestFixture() {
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
                "/artifact-bytes/summary" -> httpStatusResponse(401)
                "/api/artifacts/catalog" ->
                    if (rejectCatalog.get()) httpStatusResponse(401) else respond(request)
                else -> respond(request)
            }
        }
        val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
        val original = ready
        openArtifactsHub()
        clickAfter(fixture.summary.title)
        waitUntilMainIdle {
            original.artifacts.observePreview(fixture.summary.id).value?.problem ==
                ArtifactProblem.Unavailable
        }
        assertSame(original, session.uiState.value.ready)
        backToArtifacts()
        rejectCatalog.set(true)
        selectArtifactFilter("Files")
        waitUntilMainIdle { session.uiState.value.stage == SessionStage.Unavailable }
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
        val frame = surfaceBounds()
        val status = text("Couldn’t load image").bounds()
        assertTrue(status.top >= frame.top && status.bottom <= frame.bottom)
        text("Image details").performClick()
        awaitText("Original image details are unavailable.")
        text("14 B").assertExists()
        text("Original resolution").assertDoesNotExist()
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
                    httpStatusResponse(403)
                }
            }
        val surface = tag("artifact_preview_surface")
        val loading = desc("Loading image…")
        val toolbar = tag("artifact_image_toolbar")
        val pendingFrame =
            manualClockResult(releaseImage) {
                text(fixture.image.title).performClick()
                advance(160)
                val pending = surface.assertIsDisplayed().bounds()
                loading.assertDoesNotExist()
                assertEquals(64.dp, toolbar.bounds().height)
                assertEquals(toolbar.bounds().bottom.value, pending.top.value, 0.5f)
                // The read mark precedes the bytes request. Let Compose observe it before
                // advancing the loading delay, then render the frame after the delay.
                awaitLatch(originalRequested, "original image request", 5_000)
                advanceFrame()
                advance(ContentReadFeedbackDelayMillis)
                advanceFrame()
                loading.assertIsDisplayed()
                text("Loading image…").assertDoesNotExist()
                val loadingFrame = surfaceBounds()
                val skeleton = loading.bounds()
                assertEquals(260.dp, skeleton.width)
                assertEquals(195.dp, skeleton.height)
                assertEquals(loadingFrame.cx, skeleton.cx, 0.5f)
                assertEquals(loadingFrame.cy, skeleton.cy, 0.5f)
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
        assertEquals(pendingFrame, surfaceBounds())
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
        val pane = surfaceBounds()
        val paneWidth = pane.width
        assertEquals(64.dp, tag("artifact_image_toolbar").bounds().height)
        val back = desc("Back to artifacts").fetchSemanticsNode()
        assertEquals(
            12.dp,
            with(compose.density) { back.touchBoundsInRoot.left.toDp() } - pane.left,
        )
        assertToolbarButtonSize("Back to artifacts")
        val heading = tag("artifact_preview_title").assertTextEquals(fixture.image.title)
        val backBounds = desc("Back to artifacts").bounds()
        assertTrue(heading.bounds().left >= backBounds.right)
        val headingLayout = heading.textLayoutResult().layoutInput
        assertEquals(1, headingLayout.maxLines)
        assertEquals(TextOverflow.MiddleEllipsis, headingLayout.overflow)
        val expand = desc("Expand image viewer")
        val menu = desc("Image actions")
        waitDesc("Image actions")
        assertToolbarButtonSize("Expand image viewer")
        val expandTouch = expand.fetchSemanticsNode().touchBoundsInRoot
        val menuTouch = menu.fetchSemanticsNode().touchBoundsInRoot
        // Share, the bar's one direct action, stands between the two.
        val shareTouch = desc("Share image").fetchSemanticsNode().touchBoundsInRoot
        assertTrue(shareTouch.left >= expandTouch.right && shareTouch.right <= menuTouch.left)
        fun scale() = image.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertEquals("Fitted to screen", scale())
        assertTrue(image.customActions().none { it.label.startsWith("Pan ") })
        val zoom = image.customActions().single { it.label == "Zoom in" }
        compose.runOnIdle { assertTrue(zoom.action()) }
        image.waitAction("Fit image")
        image.waitAction("Pan right")
        assertTrue(scale().endsWith("%"))
        expand.performClick()
        assertTrue(surfaceBounds().width > paneWidth)
        assertTrue(image.hasAction("Fit image"))
        desc("Collapse image viewer").performClick()
        assertEquals(paneWidth, surfaceBounds().width)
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
        val bytes = testPngBytes(512, 256, Color.rgb(20, 70, 220))
        val releaseOriginal = CountDownLatch(1)
        releaseLatches(releaseOriginal) {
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
        releaseLatches(releaseOriginal) {
            val fixture =
                openImageFixture(thumbnail = thumbUrl, openHub = true, await = true) {
                    imageResponse = {
                        releaseOriginal.await()
                        originalMissing.set(true)
                        httpStatusResponse(404)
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
        releaseLatches(releaseGrant) {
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
            awaitLatch(requestedGrant, "original grant requested", 5_000)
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
        releaseLatches(release) {
            val fixture = openImageFixture(thumbnail = "/artifacts/thumbnail1.png")
            holdPath("/artifact-bytes/image-preview", release) { imageReads.incrementAndGet() }
            openWorkspaceSearch("avatar")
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
        val frame = surfaceBounds()
        assertTrue(frame.height > 200.dp)
        assertNull(players.current)
        assertToolbarButtonSize("Play")
        desc("Play").performClick()
        val player = players.withCurrent {
            assertEquals(initialUrl, currentUriString)
            assertTrue(isPlaying)
            seekTo(1_500L)
        }
        assertEquals(frame, surfaceBounds())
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
            assertEquals(1_500L, currentPosition)
            assertPaused(this)
            emitGenericError()
        }
        awaitText("Couldn’t load preview")
        assertEquals(frame, surfaceBounds())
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
    fun failedVideoRecoversAfterSuccessfulRefreshWithTheSameUrl() {
        val players = registerPlayers()
        val url = app.fixture.server.url("/artifact-bytes/video").toString()
        val grants = AtomicInteger()
        val releaseGrant = CountDownLatch(1)
        val fixture = installVideoGrantFixture {
            if (grants.incrementAndGet() == 2) releaseGrant.waitOrFail()
            url
        }
        releaseLatches(releaseGrant) {
            openVideoPreview(fixture)
            val frame = surfaceBounds()
            desc("Play").performClick()
            players.withCurrent {
                assertEquals(url, currentUriString)
                emitGenericError()
            }
            val failure = "Couldn’t load preview"
            awaitText(failure)
            assertEquals(1, grants.get())
            resumeArtifactRoute()
            waitUntilMainIdle { grants.get() == 2 }
            text(failure).assertIsDisplayed()
            assertNull(players.active)
            releaseGrant.countDown()
            waitIdle { players.current?.currentUriString == url }
            val recovered = players.withCurrent {
                assertPaused(this)
                seekTo(1_500L)
            }
            text(failure).assertDoesNotExist()
            assertEquals(frame, surfaceBounds())
            val preview = artifactModel.observePreview(fixture.video.id)
            val content = preview.value?.content
            resumeArtifactRoute()
            waitUntilMainIdle { grants.get() == 3 && preview.value?.content !== content }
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
        tag("artifact_preview_title").assertTextEquals(filename)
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
        releaseLatches(release) {
            text(fixture.image.title).performClick()
            awaitLatch(imageRefresh, "image refresh requested")
            desc(fixture.image.title).assertIsDisplayed()
            backToArtifacts()
            text(fixture.summary.title).performClick()
            awaitLatch(documentRefresh, "document refresh requested")
            text(documentText, substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun exhaustedPreviewRetriesKeepTheCachedDocumentAndShowTheFailure() {
        val fixture = installAndOpen(openHub = true, clickItem = { it.summary.title })
        val body = fixture.summaryBody.lineSequence().first().substringAfter(". ")
        awaitText(body, partial = true)
        val originalBounds = surfaceBounds()
        val failures = CopyOnWriteArrayList<Long>()
        val respond =
            interceptPath("/artifact-bytes/summary") { _, _ ->
                failures.add(SystemClock.uptimeMillis())
                httpStatusResponse(503)
            }
        resumeArtifactRoute()
        compose.waitForRetryError("Couldn’t load preview")
        text(body, substring = true).assertIsDisplayed()
        assertEquals(originalBounds, surfaceBounds())
        assertEquals(3, failures.size)
        assertTrue(failures.zipWithNext().all { (first, next) -> next - first >= 3_000 })
        shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.SECONDS)
        assertEquals(3, failures.size)
        val rejectedReferences = AtomicInteger()
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifact-references/artifacts2.md") {
                rejectedReferences.incrementAndGet()
                httpStatusResponse(403)
            } else respond(request)
        }
        openSource()
        backToPreview()
        awaitText("You don’t have access to this artifact")
        text(body, substring = true).assertDoesNotExist()
        awaitSource()
        assertEquals(1, rejectedReferences.get())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactPresentationRootTest : ArtifactCatalogRootTestFixture() {
    private fun assertActionsEnabled(vararg labels: String) {
        browserAction().assertIsEnabled()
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
        surfaceBounds().also { surfaceBounds ->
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

    /** Without a grant there is no address to open in a browser. */
    private fun assertOnlySourceAction() {
        browserAction().assertDoesNotExist()
        openArtifactActions()
        text("View source conversation").assertIsEnabled()
        text("Open in browser").assertDoesNotExist()
        closeArtifactActions()
    }

    @Test
    fun missingPresentationGrantKeepsTheFrameAndSourceAcrossForegrounding() {
        val fixture = installFixture { failPath("/api/host/sites/fixture/preview", 404) }
        openFilteredItem(fixture, "Presentations", fixture.slides.title)
        awaitText("Source unavailable")
        val frameBounds = surfaceBounds()
        assertOnlySourceAction()
        resumeArtifactRoute()
        awaitText("Source unavailable")
        text("Couldn’t load preview").assertDoesNotExist()
        assertOnlySourceAction()
        assertEquals(frameBounds, surfaceBounds())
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
        releaseLatches(releaseRefresh) {
            openPresentation(fixture)
            val view = checkNotNull(websiteView())
            assertEquals(document, loadedWebsiteUrl())
            val frameBounds = surfaceBounds()
            failWebsiteDocument(view, 404)
            awaitText("Source unavailable")
            advance(6_000)
            assertNull(websiteView())
            assertEquals(1, grants.get())
            assertActionsEnabled()
            resumeArtifactRoute()
            waitUntilMainIdle { grants.get() == 2 }
            text("Source unavailable").assertIsDisplayed()
            assertNull(websiteView())
            releaseRefresh.countDown()
            compose.waitUntil(10_000) { loadedWebsiteUrl() == document }
            text("Source unavailable").assertDoesNotExist()
            assertActionsEnabled()
            assertEquals(frameBounds, surfaceBounds())
            val recovered = checkNotNull(websiteView())
            commitWebsite(recovered, document, scrollToY = 48)
            val preview = artifactModel.observePreview(fixture.slides.id)
            val content = preview.value?.content
            resumeArtifactRoute()
            waitUntilMainIdle { grants.get() == 3 && preview.value?.content !== content }
            assertTrue(websiteView() === recovered)
            compose.runOnIdle { assertEquals(48, recovered.scrollY) }
        }
    }

    @Test
    fun presentationDocumentDenialKeepsTheFrameAndSourceAction() {
        val fixture = installFixture()
        openPresentation(fixture)
        val view = checkNotNull(websiteView())
        val frameBounds = surfaceBounds()
        failWebsiteDocument(view, 403)
        awaitText("You don’t have access to this artifact")
        assertNull(websiteView())
        assertActionsEnabled("View source conversation")
        assertEquals(frameBounds, surfaceBounds())
    }

    @Test
    fun presentationGrantAndInitialDocumentShareTheRetryBudget() {
        val fixture = installFixture()
        val grantAttempts = AtomicInteger()
        interceptPath("/api/host/sites/fixture/preview") { request, respond ->
            if (grantAttempts.incrementAndGet() == 1) httpStatusResponse(503, "0")
            else respond(request)
        }
        openPresentation(fixture)
        val first = checkNotNull(websiteView())
        val originalBounds = surfaceBounds()
        val retry = manualClockResult {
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
        assertEquals(originalBounds, surfaceBounds())
        failWebsiteDocument(retry)
        awaitText("Couldn’t load preview")
        advance(6_000)
        assertNull(websiteView())
        assertEquals(2, grantAttempts.get())
        assertEquals(originalBounds, surfaceBounds())
        assertActionsEnabled("View source conversation")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun presentationFrameStaysBlankWhenAnEarlyGrantIsStillLoadingItsDocument() {
        val fixture = installAndOpen(openHub = true, awaitItem = { it.slides.title })
        manualClock {
            text(fixture.slides.title).performClick()
            advanceFrame()
            waitUntilMainIdle {
                artifactModel.observePreview(fixture.slides.id).value?.content is
                    ArtifactContent.HostedPresentation
            }
            advanceFrame()
            checkNotNull(websiteView())
            advance(176)
            val loading = tag("artifact_preview_loading")
            loading.assertDoesNotExist()
            val preview = tag("artifact_preview")
            val frame = surfaceBounds()
            val viewport = preview.bounds()
            assertEquals(viewport.left, frame.left)
            assertEquals(viewport.right, frame.right)
            assertEquals(viewport.bottom, frame.bottom)
            val theme = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            fun centerPixel(target: DpRect, origin: DpRect) =
                with(compose.density) {
                    val x = ((target.left + target.right) / 2 - origin.left).roundToPx()
                    val y = ((target.top + target.bottom) / 2 - origin.top).roundToPx()
                    preview.captureToImage().toPixelMap()[x, y]
                }
            assertEquals(theme.surface, centerPixel(frame, viewport))
            advance(320)
            loading.assertIsDisplayed()
            val settledFrame = surfaceBounds()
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
            installAndOpen(
                openHub = true,
                filter = "Presentations",
                awaitItem = { it.slides.title },
            ) {
                beforeSitePreview = { releaseGrant.waitOrFail() }
            }
        val placeholder = tag("artifact_preview_loading")
        val actionsControl = toolbarMore()
        val view =
            manualClockResult(releaseGrant) {
                text(fixture.slides.title).performClick()
                advance(160)
                placeholder.assertDoesNotExist()
                advance(320)
                placeholder.assertIsDisplayed()
                compose.waitUntil(10_000) {
                    advanceFrame()
                    hasAny(actionsControl)
                }
                val bounds = surfaceBounds()
                assertNull(websiteView())
                releaseGrant.countDown()
                compose.waitUntil(10_000) {
                    advanceFrame()
                    loadedWebsiteUrl() != null
                }
                val web = checkNotNull(websiteView())
                placeholder.assertIsDisplayed()
                assertEquals(bounds, surfaceBounds())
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
                assertEquals(bounds, surfaceBounds())
                web
            }
        val bounds = surfaceBounds()
        failWebsiteDocument(view)
        awaitText("Couldn’t load preview")
        assertEquals(bounds, surfaceBounds())
        assertActionsEnabled("View source conversation")
        advance(6_000)
        assertNull(websiteView())
        assertEquals(1, fixture.requestedSiteGrants.size)
    }

    @Test
    fun presentationRefreshKeepsItsFrameAndSourceWhileCheckingAccess() {
        val releaseGrant = CountDownLatch(1)
        withInputMode(releaseGrant) {
            val fixture =
                installAndOpen(
                    openHub = true,
                    filter = "Presentations",
                    clickItem = { it.slides.title },
                )
            val actionsControl = toolbarMore()
            waitExists(actionsControl)
            waitUntilMainIdle {
                val grant = fixture.requestedSiteGrants.firstOrNull()
                grant != null && loadedWebsiteUrl() == grant
            }
            val actions = node(actionsControl)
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
            waitUntilMainIdle { fixture.requestedSiteGrants.size == 2 }
            assertEquals(initialUrl, loadedWebsiteUrl())
            assertEquals(surfaceBounds, surfaceBounds())
            assertEquals(actionsBounds, actions.assertIsFocused().bounds())
            releaseGrant.countDown()
            compose.waitUntil(10_000) { loadedWebsiteUrl() == fixture.requestedSiteGrants.last() }
            commitWebsite(url = fixture.requestedSiteGrants.last(), expectedScrollY = 48)
            assertEquals(surfaceBounds, surfaceBounds())
            assertEquals(actionsBounds, actions.assertIsFocused().bounds())
            assertActionsEnabled("View source conversation")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h360dp")
    fun presentationPreviewKeepsTheReadingPositionInAShortWindow() {
        installAndOpen(openHub = true, filter = "Presentations", clickItem = { it.slides.title })
        awaitUrl(::loadedWebsiteUrl)
        val initialBounds = assertSurfaceFillsPreviewBelowToolbar()
        val initialView = checkNotNull(websiteView())
        commitWebsite(initialView, scrollToY = 48, expectedScrollY = 48)
        failWebsiteDocument(initialView, 404)
        awaitText("Source unavailable")
        assertEquals(initialBounds, surfaceBounds())
        resumeArtifactRoute()
        awaitUrl(::loadedWebsiteUrl)
        commitWebsite(expectedScrollY = 48)
        assertEquals(initialBounds, surfaceBounds())
    }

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

    private fun awaitFourByThreeCover(): DpRect {
        waitTag("artifact_website_cover")
        return tag("artifact_website_cover").bounds().also { bounds ->
            assertEquals(20.dp, bounds.left)
            assertEquals(bounds.width.value * 4f / 3f, bounds.height.value, 1f)
        }
    }

    @Test
    fun browserReturnKeepsManualFocusWhenWebsiteAccessIsLost() {
        val release = CountDownLatch(1)
        withInputMode(release) {
            val fixture = openSite(coverless = true)
            val browser = browserAction()
            browser.performClick()
            assertExternalBrowserLaunched()
            failPath("/api/artifacts/catalog/${fixture.site.id}", 403, latch = release)
            resumeArtifactRoute()
            browser.assertIsFocused()
            val back = desc("Back to artifacts").focus().assertIsFocused()
            release.countDown()
            waitGone(hasContentDescription("Open in browser"))
            awaitText("You don’t have access to this artifact")
            tag("artifact_preview_title").assertTextContains(fixture.site.title)
            back.assertIsFocused()
        }
    }

    @Test
    fun browserReturnKeepsLinkedWebsiteFocusUntilAccessIsLost() {
        val recheckStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        withInputMode(release) {
            val fixture = ArtifactApiFixture(app.fixture, websiteCover = testPngBytes(240, 320))
            openLinkedWebsite(fixture)
            val bounds = awaitFourByThreeCover()
            val browser = browserAction()
            browser.performClick()
            assertExternalBrowserLaunched("https://fixture.okou.app/")
            failPath("/api/host/sites/fixture/preview", 404, latch = release) {
                recheckStarted.countDown()
            }
            resumeArtifactRoute()
            awaitLatch(recheckStarted, "site recheck started")
            browser.assertIsFocused()
            assertEquals(bounds, tag("artifact_website_cover").bounds())
            release.countDown()
            awaitText("Source unavailable")
            browser.assertDoesNotExist()
            tag("artifact_website_cover").assertDoesNotExist()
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
            val browser = browserAction()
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

    private fun openLinkedWebsite(fixture: ArtifactApiFixture) {
        fixture.install()
        app.fixture.historyReply = "[${fixture.site.title}](https://fixture.okou.app/)"
        startChat(fixture)
        clickAfter(fixture.site.title)
        waitDesc("Open in browser")
    }

    private fun assertExternalBrowserLaunched(expectedUrl: String? = null) {
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, launch.action)
        assertTrue(launch.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        if (expectedUrl != null) assertEquals(expectedUrl, launch.dataString)
    }

    @Test
    fun chatResourceSourceReturnsToTheSameWebsiteReadingPosition() {
        val fixture = ArtifactApiFixture(app.fixture, websiteCover = testPngBytes(240, 680))
        installAndOpen(fixture, openResources = true, clickItem = { it.site.title })
        val website = hasTestTag("artifact_website_cover")
        waitExists(website)
        val initial = node(website).bounds()
        node(verticalScrollParent(website)).scrollBy(56f)
        val start = node(website).bounds()
        assertTrue(start.top < initial.top)
        openSource()
        tag("conversation").assertIsDisplayed()
        backToPreview()
        waitExists(website)
        assertEquals(start, node(website).bounds())
        tag("artifact_preview_title").assertTextEquals(fixture.site.title)
    }

    @Test
    fun websiteDeniedOnSourceReturnKeepsKeyboardPagingAvailable() {
        val fixture = openSite(coverless = true)
        openSource()
        val back = desc("Back to artifact preview").assertIsDisplayed()
        failPath("/api/artifacts/catalog/${fixture.site.id}", 403)
        back.performClick()
        awaitText("You don’t have access to this artifact")
        browserAction().assertDoesNotExist()
        text("Open in browser").assertDoesNotExist()
        desc(fixture.site.title).assertIsFocused()
        tag("image_viewer_pager").press(Key.DirectionRight)
        val next = hasContentDescription(fixture.coverlessSite.title)
        waitExists(next, 8_000)
        node(next).assertIsFocused()
    }

    @Test
    fun hiddenSourceKeepsTheAuthorizedWebsiteAndKeyboardPagingAvailable() = withInputMode {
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
        openSource()
        desc("Back to artifact preview").assertIsDisplayed()
        setSourceHidden(24, true)
        waitDesc("Open in browser")
        val viewport = desc(fixture.site.title).assertIsFocused()
        openArtifactActions()
        awaitText("Details")
        val source = hasText("View source conversation")
        node(source).assertDoesNotExist()
        closeArtifactActions()
        val browser = browserAction()
        browser.focus()
        setSourceHidden(25, false)
        awaitSource()
        setSourceHidden(26, true)
        openArtifactActions()
        waitGone(source, 8_000)
        closeArtifactActions()
        browser.assertIsDisplayed()
        viewport.focus()
        tag("image_viewer_pager").press(Key.DirectionRight)
        waitDesc(fixture.coverlessSite.title, 8_000)
    }

    @Test
    fun websiteCoverUsesItsOriginalRatioAndOpensTheCanonicalAddressExternally() {
        val longTitle =
            "A deliberately long website title that keeps its full accessible name in the preview"
        val fixture = openSite(cover = testPngBytes(240, 320), title = longTitle)
        val _ = awaitFourByThreeCover()
        val title = tag("artifact_preview_title").assertTextContains(fixture.site.title)
        val layout = title.textLayoutResult()
        assertEquals(1, layout.lineCount)
        assertEquals(TextOverflow.MiddleEllipsis, layout.layoutInput.overflow)
        assertEquals(64.dp, tag("artifact_image_toolbar").bounds().height)
        assertNull(websiteView())
        assertEquals(1, fixture.requestedSiteGrants.size)
        val open = browserAction()
        open.performClick()
        assertExternalBrowserLaunched("https://fixture.okou.app/")
        resumeArtifactRoute()
        open.assertIsNotFocused()
    }

    @Test
    fun unavailableWebsiteCoverLeavesMetadataAndBrowserActionInPlace() {
        val release = CountDownLatch(1)
        val fixture =
            ArtifactApiFixture(app.fixture, websiteCover = byteArrayOf(1)).apply {
                siteCoverResponse = {
                    release.waitOrFail()
                    httpStatusResponse(404)
                }
                install()
            }
        val loading = hasTestTag("artifact_preview_surface")
        releaseLatches(release) {
            openWebsite(fixture)
            waitUntilMainIdle { fixture.requestedSiteCovers.isNotEmpty() }
            waitExists(loading)
        }
        awaitText("No preview is available for this website")
        tag("artifact_website_cover").assertDoesNotExist()
        tag("artifact_preview_title").assertTextContains(fixture.site.title).assertIsDisplayed()
        awaitSource()
        assertNull(websiteView())
        text("No preview is available for this website").assertIsDisplayed()
        browserAction().assertIsEnabled()
        text("Open in browser").assertIsEnabled().performClick()
        assertExternalBrowserLaunched("https://fixture.okou.app/")
        assertEquals(1, fixture.requestedSiteGrants.size)
    }

    @Test
    fun failedWebsiteRefreshKeepsTheCoverAndReadingPosition() {
        val fixture = openSite(cover = testPngBytes(240, 680))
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
