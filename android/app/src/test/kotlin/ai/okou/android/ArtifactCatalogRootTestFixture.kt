package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.*
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.view.*
import android.webkit.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import java.io.*
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowClipboardManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal abstract class ArtifactCatalogRootTestFixture : MainActivityFixture() {
    internal val app
        get() = compose.activity.application as ChatListApplication

    private val sessionModel
        get() = compose.activity.sessionModel()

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
            .use { application.fixture.use { compose.activityRule.scenario.close() } }
    }

    protected fun resumeArtifactRoute() {
        compose.activityRule.scenario.apply {
            moveToState(Lifecycle.State.CREATED)
            moveToState(Lifecycle.State.RESUMED)
        }
    }

    protected fun awaitPreviewRefreshFailure(id: String) {
        val preview = artifactModel.observePreview(id)
        waitMainIdle { preview.value?.problem == ArtifactProblem.Temporary }
    }

    protected fun assertToolbarButtonSize(label: String) {
        val control = desc(label)
        val visibleBounds = control.bounds()
        val touchBounds = control.fetchSemanticsNode().touchBoundsInRoot
        val minimum = with(compose.density) { 48.dp.roundToPx() }
        assertEquals("Visual width for $label", 40.dp, visibleBounds.width)
        assertEquals("Visual height for $label", 40.dp, visibleBounds.height)
        val diagnostic = "Touch bounds for $label: $touchBounds"
        assertTrue(diagnostic, touchBounds.width >= minimum && touchBounds.height >= minimum)
    }

    protected fun loadedWebsiteUrl(): String? = websiteView()?.let { shadowOf(it).lastLoadedUrl }

    protected fun websiteView(): WebView? = onIdle { compose.activity.window.decorView.website() }

    protected fun commitWebsite(
        finish: Boolean = true,
        scrollToY: Int? = null,
        expectedScrollY: Int? = null,
    ): WebView = compose.runOnIdle {
        // A refreshed grant can replace the WebView between idle turns.
        val view = checkNotNull(compose.activity.window.decorView.website())
        val url = checkNotNull(shadowOf(view).lastLoadedUrl)
        view.webViewClient.onPageCommitVisible(view, url)
        if (finish) view.webViewClient.onPageFinished(view, url)
        if (scrollToY != null) view.scrollTo(0, scrollToY)
        if (expectedScrollY != null) assertEquals(expectedScrollY, view.scrollY)
        view
    }

    internal fun openArtifactsHub() {
        tag("workspace_search_entry").performClick()
        selectTab("Artifacts")
    }

    /** Back shows the search page, beside a wide window's chat, and the next one leaves search. */
    internal fun leaveArtifactsHub() {
        val back = compose.onNode(hasContentDescription("Back") and inTag("chat_search"))
        back.clickAndExpect { tag("search_type_All").assertIsSelected() }
        back.clickAndExpect { tag("chat_search").assertDoesNotExist() }
    }

    internal fun selectArtifactFilter(label: String) {
        tag("artifact_type_filter").performClick()
        node(hasText(label) and hasAnyAncestor(isPopup())).scrollAndClick()
    }

    protected fun assertArtifactFilterSelected(label: String) {
        tag("artifact_type_filter").assert(stateDesc(label))
    }

    protected fun openWebsite(fixture: ArtifactApiFixture) {
        openFilteredItem(fixture, "Websites", fixture.site.title)
        awaitUrl(::loadedWebsiteUrl)
        waitDesc("Open in browser")
    }

    protected fun openPresentation(fixture: ArtifactApiFixture) {
        openFilteredItem(fixture, "Presentations", fixture.slides.title)
        awaitUrl(::loadedWebsiteUrl)
    }

    /** An open preview is named by its file in the bar. */
    protected fun awaitPreview(title: String) =
        waitExists(hasTestTag("artifact_preview_title") and hasText(title))

    protected fun awaitFileAction(label: String): SemanticsNodeInteraction {
        if (!hasAny(hasText(label))) openArtifactActions()
        awaitText(label)
        return text(label)
    }

    protected fun openArtifactActions() {
        awaitMatch(toolbarMore()).performClick()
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
    ): Unit = compose.runOnIdle {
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

    private fun View.website(): WebView? =
        when (this) {
            is WebView -> this
            is ViewGroup -> children.firstNotNullOfOrNull { it.website() }
            else -> null
        }

    internal fun awaitText(value: String, partial: Boolean = false) =
        waitAny(hasText(value, substring = partial))

    protected fun openChatResources(chat: String) {
        clickAfter(chat)
        openChatAction("Chat resources")
    }

    protected fun cancelSaveAfterLeavingPreview(title: String, backDescription: String) {
        clickAfter(title)
        awaitFileAction("Save file").performClick()
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        awaitFileAction("Save file").assertIsNotEnabled()
        closeArtifactActions()
        desc(backDescription).clickAndExpect { tag("artifact_preview").assertDoesNotExist() }
        compose.activityRule.scenario.onActivity {
            assertTrue(
                it.activityResultRegistry.dispatchResult(
                    launch.requestCode,
                    Activity.RESULT_CANCELED,
                    null,
                ),
            )
        }
        text(title).clickAndExpect { awaitFileAction("Save file").assertIsEnabled() }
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
        return """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"$filename","contentType":"$contentType"$preview,"downloadAllowed":true,"target":{"kind":"file","id":"$targetId"}}"""
            .toJsonResponse()
    }

    internal fun posterResponse(): MockResponse =
        MockResponse()
            .setHeader("Content-Type", "image/png")
            .setBody(Buffer().write(samplePngBytes()))
}

internal const val SOURCE_ACTION = "View source conversation"

internal fun ArtifactCatalogRootTestFixture.toolbarMore() =
    hasContentDescription("More actions") and inTag("artifact_image_toolbar")

internal fun ArtifactCatalogRootTestFixture.selectTab(name: String) =
    tag("search_type_$name").scrollAndClick()

internal fun ArtifactCatalogRootTestFixture.awaitUrl(loaded: () -> String?) =
    compose.waitUntil(10_000) { loaded() != null }

internal fun ArtifactCatalogRootTestFixture.assertShown(vararg labels: String) = labels.forEach {
    text(it).assertIsDisplayed()
}

internal fun ArtifactCatalogRootTestFixture.openChatAction(label: String) {
    desc("Chat actions").performClick()
    // On a short screen the menu scrolls.
    text(label).scrollAndClick()
}

internal fun ArtifactCatalogRootTestFixture.clickAfter(label: String) {
    awaitAnyMatch(hasText(label)).performClick()
}

internal fun ArtifactCatalogRootTestFixture.waitTextGone(label: String) =
    compose.waitUntil(10_000) { !hasAny(hasText(label)) }

internal fun ArtifactCatalogRootTestFixture.awaitLatch(
    latch: CountDownLatch,
    description: String = "latch released",
    timeoutMillis: Long = 10_000,
) = waitMainIdle(description, timeoutMillis) { latch.count == 0L }

internal fun ArtifactCatalogRootTestFixture.back() = compose.pressSystemBack()

internal fun CountDownLatch.waitOrFail(seconds: Long = 10) = check(await(seconds, TimeUnit.SECONDS))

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

internal fun ArtifactCatalogRootTestFixture.openFilteredItem(
    fixture: ArtifactApiFixture,
    filter: String?,
    clickTitle: String? = null,
) {
    app.responseGate.signalAndAwait { awaitText(fixture.sourceTitle) }
    openArtifactsHub()
    if (filter != null) selectArtifactFilter(filter)
    if (clickTitle != null) clickAfter(clickTitle)
}

internal fun ArtifactCatalogRootTestFixture.openCatalogVideo(
    fixture: ArtifactApiFixture =
        ArtifactApiFixture(app.fixture, includeVideo = true).apply { install() },
    awaitPlay: Boolean = true,
) {
    fixture.showOnlyFiles()
    openFilteredItem(fixture, null, fixture.video.title)
    if (awaitPlay) waitDesc("Play")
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

internal fun assertReadOnlyGrant(view: Intent) =
    assertEquals(
        Intent.FLAG_GRANT_READ_URI_PERMISSION,
        view.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
    )

abstract class PendingChatAttachmentApplication(private val tempPrefix: String) :
    ChatListApplication() {
    protected lateinit var directory: File
    protected lateinit var store: ComposerJournalStore
    internal val pending = CountDownLatch(1)
    internal val accept = CountDownLatch(1)
    protected val identity =
        WorkspaceIdentity(BuildConfig.API_ORIGIN, "user-a", "session-a", "org-a")

    protected abstract fun seedPendingAttachments()

    protected open fun handleExtraCommand(request: RecordedRequest): MockResponse? = null

    protected open fun buildAcceptedHistory(event: String, message: JsonElement): List<String> =
        listOf(
            promptPayloadWire(event, 40, """{"userMessage":$message}"""),
            completedEventWire(),
        )

    protected open fun deleteStagedFiles() = Unit

    override fun onCreate() {
        super.onCreate()
        composerService = fixture.service.composer
        directory = Files.createTempDirectory(cacheDir.toPath(), tempPrefix).toFile()
        store = ComposerJournalStore(this, directory)
        journalStore = store
        seedPendingAttachments()
        val previous = fixture.commandResponse
        fixture.commandResponse = { request ->
            handleExtraCommand(request)
                ?: if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events"
                ) {
                    val body = parseJsonObject(request.body.clone().readUtf8())
                    val event = body.str("clientEventId")
                    val message = body.getValue("userMessage")
                    pending.countDown()
                    check(accept.await(10, TimeUnit.SECONDS))
                    fixture.setHistoryEvents(CHAT_PERSONAL, buildAcceptedHistory(event, message))
                    """{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""".toJsonResponse(201)
                } else {
                    previous(request)
                }
        }
    }

    internal fun closeJournal() {
        runBlocking { store.close() }
        deleteStagedFiles()
        check(directory.deleteRecursively())
    }
}

internal inline fun <reified A : PendingChatAttachmentApplication> ArtifactCatalogRootTestFixture
    .withPendingAttachmentApp(vararg extraLatches: CountDownLatch, noinline block: (A) -> Unit) {
    val pendingApp = app as A
    runWithCleanups(
        { pendingApp.accept.countDown() },
        { extraLatches.forEach(CountDownLatch::countDown) },
        { compose.runOnIdle { compose.activity.viewModelStore.clear() } },
        { pendingApp.closeJournal() },
    ) {
        block(pendingApp)
    }
}

@Implements(ClipboardManager::class)
class ConversationClipboardShadow : ShadowClipboardManager() {
    var rejection: RuntimeException? = null

    @Implementation
    public override fun setPrimaryClip(clip: ClipData) {
        rejection?.let { throw it }
        super.setPrimaryClip(clip)
    }
}

internal fun multilinePrompt(prefix: String) = (1..24).joinToString("\n") { "$prefix line $it" }
