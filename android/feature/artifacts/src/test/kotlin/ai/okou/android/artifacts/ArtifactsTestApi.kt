package ai.okou.android.artifacts

import ai.okou.android.FixtureHttpsServer
import ai.okou.android.api.ApiClient
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.chat.ConversationCodeSource
import ai.okou.android.chat.ConversationCodeTarget
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.text.TextStyle
import java.io.Closeable
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

internal const val TEST_CHAT_PERSONAL = "11111111-1111-4111-8111-111111111111"
internal const val TEST_CHAT_IN_PROJECT = "55555555-5555-4555-8555-555555555555"

internal fun artifactJsonResponse(body: String): MockResponse =
    MockResponse().setHeader("Content-Type", "application/json").setBody(body)

internal class ArtifactsTestApi : Closeable {
    private val https = FixtureHttpsServer()
    val server: MockWebServer
        get() = https.server

    val workspaceId = "workspace-personal"
    @Volatile var commandResponse: (RecordedRequest) -> MockResponse? = { null }

    init {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    commandResponse(request)?.let {
                        return it
                    }
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        path == "/api/artifacts/catalog" ->
                            artifactJsonResponse("""{"artifacts":[],"nextCursor":null}""")
                        path.startsWith("/api/chat-threads/") &&
                            (path.endsWith("/relations/children") ||
                                path.endsWith("/relations/communications")) ->
                            artifactJsonResponse("""{"items":[]}""")
                        path == "/api/workflows" -> artifactJsonResponse("[]")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        server.start()
    }

    private val apiClient =
        ApiClient(
            server.url("/"),
            WorkspaceTokenProvider { "fixture-token" },
            version = "1.2.3",
            onUpdateRequired = {},
            allowLoopbackCleartext = true,
        )
    private val transfers = SignedTransferClient(allowLoopbackCleartext = true)

    val artifacts =
        ArtifactService(
            api = apiClient,
            transfers = transfers,
            apiOrigin = server.url("/").toString().removeSuffix("/"),
            context = ::artifactsTestContext,
            webOrigin = "https://app.okou.ai",
            parseMarkdown = ::TestArtifactMarkdownContent,
        )

    override fun close() {
        artifacts.images.close()
        artifacts.pdfs.close()
        artifacts.zips.close()
        try {
            apiClient.close()
        } finally {
            https.close()
        }
    }
}

private class TestArtifactMarkdownContent(text: String) : ArtifactMarkdownContent {
    override val revision: ByteString = text.encodeUtf8().sha256()
    override val images: List<Pair<String, ArtifactPreviewEntry>> = emptyList()
    override val hasInlineMedia: Boolean = false
    override val hasHtmlPreviews: Boolean = false

    override fun codeAt(target: ConversationCodeTarget): ConversationCodeSource? = null

    @Composable override fun Content(style: TextStyle, actions: ArtifactDocumentActions?) = Unit
}

internal class ArtifactsTestClipboard : Clipboard {
    var rejection: RuntimeException? = null
    var attempts = 0
        private set

    private var entry: ClipEntry? = null

    override suspend fun getClipEntry(): ClipEntry? = entry

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        attempts++
        rejection?.let { throw it }
        entry = clipEntry
    }
}
