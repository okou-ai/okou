package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.api.OkouJson
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavorites
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavoritesUpsertsItem
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem
import ai.okou.android.chat.*
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.SparseArray
import android.view.*
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.text.TextStyle
import androidx.lifecycle.*
import androidx.pdf.view.PdfView
import java.io.*
import java.lang.reflect.Field
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.*
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertTrue
import org.junit.rules.TemporaryFolder
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Path
import retrofit2.http.Query

internal const val TEST_CHAT_PERSONAL = "11111111-1111-4111-8111-111111111111"
internal const val TEST_CHAT_IN_PROJECT = "55555555-5555-4555-8555-555555555555"
private const val TEST_WEB_ORIGIN = "https://app.okou.ai"

internal fun TemporaryFolder.tempPdf(name: String, content: String = "%PDF-1.7"): File =
    newFile(name).apply { writeText(content) }

internal suspend fun ArtifactsTestApi.installDirectory(
    vararg rows: Pair<String, String>,
    favoriteIds: List<String> = emptyList(),
) {
    val upserts = rows.map { (thread, artifact) ->
        OkouJson.decodeFromString<ArtifactSyncPageUpsertsItem>(
            """{"threadId":"$thread","artifact":$artifact}""",
        )
    }
    val favorites =
        ArtifactSyncPageFavorites(
            true,
            favoriteIds.size.toLong(),
            false,
            favoriteIds.map {
                ArtifactSyncPageFavoritesUpsertsItem(it, "2026-11-20T12:00:00.000000Z")
            },
            emptyList(),
        )
    artifacts.installDirectory(
        ArtifactSyncPage("me", "org", true, 1, false, upserts, emptyList(), favorites),
    ) {
        true
    }
}

internal fun directoryFile(thread: String, id: String) =
    thread to
        """{"id":"$id","title":"Artifact $id","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}"""

internal class ArtifactCatalogOwners {
    private val store = ViewModelStore()
    private val jobs = mutableListOf<Job>()

    fun put(key: String, model: ArtifactCatalogModel, owner: ViewModelStore = store) {
        owner.put(key, model)
        jobs += model.viewModelScope.coroutineContext.job
    }

    fun clear() = store.clear()

    suspend fun close() {
        try {
            clear()
        } finally {
            cancelAndJoinFixtureJobs(jobs)
        }
    }
}

internal class RecordingResourceCache(private val trackRelated: Boolean) :
    ArtifactCatalogCache, Closeable {
    val relatedSaved = Channel<ConfirmedRelatedChats?>(Channel.UNLIMITED)
    val workflowSaved = Channel<ConfirmedWorkflowResources?>(Channel.UNLIMITED)
    private var storedRelated: ConfirmedRelatedChats? = null
    var storedWorkflows: ConfirmedWorkflowResources? = null
        private set

    override suspend fun loadRelatedResources(threadId: String) = storedRelated

    override suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats) =
        recordRelated(data)

    override suspend fun deleteRelatedResources(threadId: String?) = recordRelated(null)

    private fun recordRelated(data: ConfirmedRelatedChats?) {
        if (!trackRelated) return
        storedRelated = data
        check(relatedSaved.trySend(data).isSuccess)
    }

    override suspend fun loadWorkflowResources() = storedWorkflows

    override suspend fun saveWorkflowResources(data: ConfirmedWorkflowResources?) {
        storedWorkflows = data
        check(workflowSaved.trySend(data).isSuccess)
    }

    override fun close() {
        relatedSaved.close()
        workflowSaved.close()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun withArtifactCatalogModel(
    wallMillis: () -> Long = System::currentTimeMillis,
    catalogChanges: Flow<ArtifactCatalogChanges> = emptyFlow(),
    unavailableThreads: Flow<Set<String>> = emptyFlow(),
    snapshotClock: TimeSource = MemorySnapshotClock,
    cache: ArtifactCatalogCache? = null,
    authorized: () -> Boolean = { true },
    configureApi: (ArtifactsTestApi) -> Unit = {},
    webOrigin: String = TEST_WEB_ORIGIN,
    sessionFailure: (Exception) -> Unit = {
        throw AssertionError("Unexpected session failure", it)
    },
    block:
        suspend TestScope.(ArtifactsTestApi, ArtifactCatalogModel, ArtifactCatalogOwners) -> Unit,
) =
    runTest(timeout = 15.seconds) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            ArtifactsTestApi(webOrigin).use { api ->
                api.installDirectory()
                configureApi(api)
                val owners = ArtifactCatalogOwners()
                val model =
                    ArtifactCatalogModel(
                        service = api.artifacts,
                        catalogChanges = catalogChanges,
                        unavailableThreads = unavailableThreads,
                        wallMillis = wallMillis,
                        snapshotClock = snapshotClock,
                        cache = cache,
                        authorized = authorized,
                        sessionFailure = sessionFailure,
                    )
                owners.put("artifactCatalog", model)
                try {
                    block(api, model, owners)
                } finally {
                    try {
                        model.setActive(false)
                    } finally {
                        owners.close()
                    }
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

internal fun ArtifactsTestApi.onPath(path: String, handler: (RecordedRequest) -> MockResponse) {
    val previous = commandResponse
    commandResponse = { request ->
        if (request.requestUrl?.encodedPath == path) handler(request) else previous(request)
    }
}

internal fun ArtifactsTestApi.onVisibility(id: String, handler: (RecordedRequest) -> MockResponse) =
    onPath("/api/artifacts/$id/visibility", handler)

internal fun siteUrlResponse(
    siteId: String,
    publicSlug: String = "fixture",
    effectiveUrl: String = "https://launch.example.com/",
) =
    """{"siteId":"$siteId","publicSlug":"$publicSlug","url":"https://$publicSlug.okou.app/","isActive":true,"effectiveUrl":"$effectiveUrl"}"""
        .toJsonResponse()

internal fun pngResponse(bytes: ByteArray): MockResponse =
    MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(bytes))

internal fun fileUrlResponse(url: String, downloadUrl: String = url): MockResponse =
    """{"url":"$url","expiresAt":"2027-01-01T00:00:00.000Z","downloadUrl":"$downloadUrl","publicUrl":null,"previewImageUrl":null}"""
        .toJsonResponse()

internal fun sitePreviewResponse(
    url: String,
    expiresAt: String? = null,
    previewImageUrl: String? = null,
): MockResponse {
    val exp = expiresAt?.let { """"$it"""" } ?: "null"
    val preview = previewImageUrl?.let { """"$it"""" } ?: "null"
    return """{"url":"$url","expiresAt":$exp,"previewImageUrl":$preview}""".toJsonResponse()
}

internal fun websiteDetail(
    id: String,
    title: String,
    slug: String,
    sourceChatId: String? = null,
    thumbnailUrl: String? = null,
    kind: String = "hosted-site",
    siteUrl: String = "https://$slug.okou.app/",
): MockResponse {
    val source = sourceChatId?.let { """"$it"""" } ?: "null"
    val thumb = thumbnailUrl?.let { """{"url":"$it"}""" } ?: "null"
    return """{"id":"$id","title":"$title","kind":"$kind","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":$thumb,"sourceChatThreadId":$source,"site":{"id":"$id","slug":"$slug","publicSlug":"$slug","url":"$siteUrl","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}"""
        .toJsonResponse()
}

internal fun filePolicy(
    id: String,
    audience: String,
    role: String? = null,
    ownerUrl: String = "https://app.okou.ai/artifacts/o1",
    shareAddress: String = "https://app.okou.ai/artifacts/s1",
    organizationId: String = "org",
) = visibilityPolicy(id, "file", audience, role, ownerUrl, shareAddress, organizationId)

internal fun sitePolicy(
    id: String,
    audience: String,
    role: String?,
    address: String,
    organizationId: String = "org",
) = visibilityPolicy(id, "hosted-site", audience, role, address, address, organizationId)

private fun visibilityPolicy(
    id: String,
    kind: String,
    audience: String,
    role: String?,
    ownerUrl: String,
    shareAddress: String,
    organizationId: String,
): MockResponse {
    val share = if (audience == "private") "null" else "\"$shareAddress\""
    val grant = role?.let { ""","audienceRole":"$it"""" }.orEmpty()
    return """{"artifactId":"$id","kind":"$kind","visibility":"$audience"$grant,"ownerUrl":"$ownerUrl","shareUrl":$share,"shortUrl":$share,"organization":{"id":"$organizationId","name":"Launch team"}}"""
        .toJsonResponse()
}

internal class ArtifactsTestApi(webOrigin: String = TEST_WEB_ORIGIN) : Closeable {
    private val https = FixtureHttpsServer()
    val server: MockWebServer
        get() = https.server

    val workspaceId = "workspace-personal"
    var syncDecision: ArtifactSyncDecision? = null
    @Volatile var commandResponse: (RecordedRequest) -> MockResponse? = { null }
    val cancelledRequests = Channel<Unit>(Channel.UNLIMITED)

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    commandResponse(request)?.let {
                        return it
                    }
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path.startsWith("/api/chat-threads/") &&
                            (path.endsWith("/relations/children") ||
                                path.endsWith("/relations/communications")) ->
                            """{"items":[]}""".toJsonResponse()
                        path == "/api/workflows" -> "[]".toJsonResponse()
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        server.start()
    }

    private val transport =
        server.testApiTransport("1.2.3") {
            // A held server response alone cannot tell whether the client cancelled the read.
            currentCoroutineContext().job.invokeOnCompletion { cause ->
                if (cause is CancellationException) cancelledRequests.trySend(Unit)
            }
            "fixture-token"
        }
    private val crossDomain = transport.createService<ArtifactsTestCrossDomainApi>()
    private val workspaceResources =
        object : ArtifactWorkspaceResources {
            override suspend fun takeSyncDecision() = syncDecision.also { syncDecision = null }

            override suspend fun relatedChats(
                threadId: String,
                communicating: Boolean,
            ): List<RelatedChatResource> =
                if (communicating)
                    transport
                        .read(crossDomain) { relatedCommunicatingChats(it, threadId) }
                        .items
                        .map {
                            RelatedChatResource(
                                it.threadId,
                                it.title,
                                it.lastMessageAt,
                                it.status != "unavailable",
                            )
                        }
                else
                    transport
                        .read(crossDomain) { relatedCreatedChats(it, threadId) }
                        .items
                        .map {
                            RelatedChatResource(
                                it.threadId,
                                it.title,
                                it.createdAt,
                                it.status != "unavailable",
                            )
                        }

            override suspend fun visibleWorkflows(): List<WorkflowResource> =
                transport
                    .read(crossDomain) { workflows(it) }
                    .mapNotNull {
                        if (it.official == null) {
                            WorkflowResource(
                                it.id,
                                it.displayName?.takeIf(String::isNotBlank) ?: it.name,
                            )
                        } else null
                    }

            override suspend fun resolveChatUpload(fileId: String): ChatUploadGrant {
                val grant = transport.read(crossDomain) { chatUploadedFile(it, fileId) }
                return ChatUploadGrant(
                    url = grant.url,
                    downloadUrl = grant.downloadUrl,
                    publicUrl = grant.publicUrl,
                    previewImageUrl = grant.previewImageUrl,
                )
            }
        }
    private val transfers = SignedTransferClient(allowLoopbackCleartext = true)

    val artifacts =
        ArtifactService(
            transport = transport,
            workspaceResources = workspaceResources,
            transfers = transfers,
            apiOrigin = server.url("/").toString().removeSuffix("/"),
            context = ::artifactsTestContext,
            webOrigin = webOrigin,
            parseMarkdown = { TestArtifactMarkdownContent(it) },
        )

    override fun close() {
        artifacts.images.close()
        artifacts.pdfs.close()
        artifacts.zips.close()
        try {
            transfers.close()
        } finally {
            try {
                transport.close()
            } finally {
                https.close()
            }
        }
    }
}

@Serializable private data class TestRelatedCreatedChats(val items: List<TestRelatedCreatedChat>)

@Serializable
private data class TestRelatedCreatedChat(
    val threadId: String,
    val title: String? = null,
    val createdAt: String,
    val status: String,
)

@Serializable
private data class TestRelatedCommunicatingChats(val items: List<TestRelatedCommunicatingChat>)

@Serializable
private data class TestRelatedCommunicatingChat(
    val threadId: String,
    val title: String? = null,
    val lastMessageAt: String,
    val status: String,
)

@Serializable
private data class TestWorkflowItem(
    val id: String,
    val name: String,
    val displayName: String? = null,
    val official: JsonObject? = null,
)

@Serializable
private data class TestChatUploadedFile(
    val url: String,
    val downloadUrl: String,
    val publicUrl: String? = null,
    val previewImageUrl: String? = null,
)

private interface ArtifactsTestCrossDomainApi {
    @GET("/api/chat-threads/{id}/relations/children")
    suspend fun relatedCreatedChats(
        @Header("Authorization") token: String,
        @Path("id") id: String,
    ): Response<TestRelatedCreatedChats>

    @GET("/api/chat-threads/{id}/relations/communications")
    suspend fun relatedCommunicatingChats(
        @Header("Authorization") token: String,
        @Path("id") id: String,
    ): Response<TestRelatedCommunicatingChats>

    @GET("/api/workflows")
    suspend fun workflows(@Header("Authorization") token: String): Response<List<TestWorkflowItem>>

    @GET("/api/web/file-url")
    suspend fun chatUploadedFile(
        @Header("Authorization") token: String,
        @Query("file_id") fileId: String,
    ): Response<TestChatUploadedFile>
}

internal class TestArtifactMarkdownContent(
    val text: String,
    private val render: @Composable (TextStyle) -> Unit = {},
) : ArtifactMarkdownContent {
    override val revision: ByteString = text.encodeUtf8().sha256()
    override val images: List<Pair<String, ArtifactPreviewEntry>> = emptyList()
    override val hasInlineMedia: Boolean = false
    override val hasHtmlPreviews: Boolean = false

    override fun codeAt(target: ConversationCodeTarget): ConversationCodeSource? = null

    @Composable
    override fun Content(style: TextStyle, actions: ArtifactDocumentActions?) = render(style)
}

internal fun samplePng(size: Int = 16, color: Int? = null): ByteArray {
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    if (color != null) bitmap.eraseColor(color)
    return ByteArrayOutputStream()
        .also {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            bitmap.recycle()
        }
        .toByteArray()
}

// Keep a single page taller than the 1920px viewport so initial layout mounts only page 0.
internal const val PagingPageHeightPt = 2_400

internal fun ArtifactPreviewFixture.dispatchViewport(
    pdfView: PdfView,
    firstVisiblePage: Int,
    visiblePagesCount: Int,
    widths: List<Int>,
    zoom: Float = 1.6f,
    pageHeight: Int = PagingPageHeightPt,
) {
    compose.runOnIdle {
        val listeners =
            checkNotNull(
                    readField(pdfView) { it.name == "onViewportChangedListeners" } as? List<*>,
                )
                .filterIsInstance<PdfView.OnViewportChangedListener>()
        assertTrue("Expected PdfViewerState viewport observer", listeners.isNotEmpty())
        val locations = SparseArray<RectF>(visiblePagesCount.coerceAtLeast(1))
        var top = 0f
        val endExclusive = (firstVisiblePage + visiblePagesCount).coerceAtMost(widths.size)
        for (page in firstVisiblePage until endExclusive) {
            val pageWidthPx = widths[page] * zoom
            val pageHeightPx = pageHeight * zoom
            locations.put(page, RectF(0f, top, pageWidthPx, top + pageHeightPx))
            top += pageHeightPx + 16f
        }
        listeners.forEach { listener ->
            listener.onViewportChanged(firstVisiblePage, visiblePagesCount, locations, zoom)
        }
    }
    compose.waitForIdle()
}

internal fun findPdfView(view: View): PdfView? {
    if (view is PdfView) return view
    if (view is ViewGroup) {
        for (index in 0 until view.childCount) {
            val found = findPdfView(view.getChildAt(index))
            if (found != null) return found
        }
    }
    return null
}

internal fun <A : ComponentActivity> AndroidComposeTestRule<*, A>.requirePdfView(): PdfView =
    checkNotNull(runOnIdle { findPdfView(activity.window.decorView) }) {
        "Expected PdfView in hierarchy"
    }

internal fun readField(target: Any, match: (Field) -> Boolean): Any? =
    target.javaClass.declaredFields.firstOrNull(match)?.apply { isAccessible = true }?.get(target)
