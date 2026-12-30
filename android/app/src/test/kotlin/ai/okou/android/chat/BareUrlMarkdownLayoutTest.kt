package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactCatalogModel
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.width
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

internal class BareUrlMarkdownLayoutTest : ActivityComposeFixture() {
    private val openedArtifacts = mutableListOf<String>()
    private val openedLinks = mutableListOf<ConversationLink>()

    private fun recordArtifacts() = testArtifactActions { link, _ -> openedArtifacts += link }

    private fun recordLinks() = testLinkActions { link, _ -> openedLinks += link }

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    private val actionContext =
        ConversationActionContext(threadId, orgId = "org_1", userId = "user_1")

    /** The card [name] is on: a picture or video is a tile that carries its name unseen. */
    private fun result(name: String) = hasText(name) or hasContentDescription("Preview $name")

    private fun clickableText(text: String) = result(text) and hasClickAction()

    private fun assertNoCard(label: String) {
        compose.onAllNodes(clickableText(label)).assertCountEquals(0)
    }

    private fun waitForCard(label: String) = waitExists(clickableText(label), 5_000)

    private fun assertUnavailableCards(count: Int) {
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(count)
    }

    private fun assertNoText(vararg texts: String, substring: Boolean = false) {
        for (value in texts) compose
            .onAllNodes(hasText(value, substring = substring))
            .assertCountEquals(0)
    }

    private fun setMarkdown(
        messageId: String,
        source: () -> String,
        artifacts: ChatArtifactActions? = testArtifactActions(),
        links: ConversationLinkActions? = testLinkActions(),
        requireUrlTerminator: () -> Boolean = { false },
        context: ConversationActionContext? = actionContext,
        dark: Boolean = false,
        scrollable: Boolean = false,
        width: Dp? = null,
        fontScale: Float? = null,
    ) =
        compose.setOkouContent(dark) {
            val body: @Composable () -> Unit = {
                val content: @Composable () -> Unit = {
                    HistoryMarkdown(
                        source = source(),
                        style = MaterialTheme.typography.bodyLarge,
                        artifacts = artifacts?.toConversationPresentation(),
                        messageId = messageId,
                        artifactTurnKey = messageId,
                        links = links,
                        requireUrlTerminator = requireUrlTerminator(),
                        actionContext = context,
                        externalActions = WorkspaceExternalActions(),
                    )
                }
                if (scrollable || width != null) {
                    var modifier: Modifier = Modifier
                    if (width != null) modifier = modifier.width(width)
                    if (scrollable) modifier = modifier.verticalScroll(rememberScrollState())
                    Column(modifier) { content() }
                } else content()
            }
            if (fontScale != null) {
                val densityOverride = LocalDensity provides Density(1f, fontScale)
                CompositionLocalProvider(densityOverride, content = body)
            } else body()
        }

    @Test
    fun accountConfirmationOpensOnlyTheSelectedOriginalAction() {
        val first = "/actions/75000000-0000-4000-8000-000000000001"
        val second = "/actions/75000000-0000-4000-8000-000000000002"
        val expired = "/actions/75000000-0000-4000-8000-000000000003"
        val links = recordLinks()
        compose.setOkouContent(false) {
            Column {
                for (path in listOf(first, second, expired)) {
                    val action =
                        classifyConversationActionUrl(path, actionContext)
                            as ExternalConversationActionBlock.Approval
                    ApprovalSummary(
                        action,
                        links,
                        action.id,
                        visual = null,
                        status = if (path == expired) "Expired" else null,
                    )
                }
            }
        }
        val cards = compose.onAllNodes(clickableText("Connect account")).assertCountEquals(2)
        assertTrue(openedLinks.isEmpty())
        cards[1].assert(hasText("Connect")).performClick()
        cards[0].assert(hasText("Connect")).performClick()
        assertEquals(
            listOf(second, first).map { BuildConfig.WEB_ORIGIN.trimEnd('/') + it },
            openedLinks.map { (it as ConversationLink.Web).url.toString() },
        )
    }

    @Test
    fun streamingBareUrlStaysPlainUntilTerminatedAndReevaluatesOnDurablePersistence() {
        val url = "https://a.okou.io/j0cekeay38.png"
        var draft by mutableStateOf("Result: https://a.okou.io/j0cekeay")
        var streaming by mutableStateOf(true)
        setMarkdown(
            "stream-reply",
            { draft },
            artifacts = recordArtifacts(),
            requireUrlTerminator = { streaming },
        )
        assertNoCard("j0cekeay38.png")
        // Complete URL still at tail while streaming -> must stay plain text
        draft = "Result: $url"
        compose.expectAfterIdle { assertNoCard("j0cekeay38.png") }
        // Durable persistence replaces streaming message with IDENTICAL text -> must promote
        // immediately
        streaming = false
        waitForCard("j0cekeay38.png")
        node(clickableText("j0cekeay38.png")).performClick()
        assertEquals(listOf(url), openedArtifacts)
    }

    @Test
    fun streamingWrapperPromotesTheCardWithoutLeavingTheDelimiters() {
        val url = "https://a.okou.io/j0cekeay38.png"
        var draft by mutableStateOf("($url")
        setMarkdown("stream-wrap", { draft }, requireUrlTerminator = { true })
        assertNoCard("j0cekeay38.png")
        draft = "($url)"
        waitForCard("j0cekeay38.png")
        // Standalone outer parentheses around the single card are omitted
        assertNoText("(", ")")
    }

    @Test
    fun imagesInHistoricalLinksOpenTheirOrdinaryWebDestination() {
        val imageRef = "/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png"
        val pngBytes = testPngBytes()
        val openedImages = mutableListOf<String>()
        val paragraph =
            """
            [Approve ![Banner]($imageRef) now](/connectors/github/connect?threadId=$otherThreadId)

            [![First]($imageRef)](/connectors/accounts/11111111-1111-4111-8111-111111111111/select)[![Second]($imageRef)](/connectors/permissions?connectorSlug=github&permission=read&orgId=other_org&userId=user_1)
            """
                .trimIndent()
        val table =
            """
            | Preview |
            | --- |
            | [![Table banner]($imageRef)](/connectors/github/connect?threadId=$otherThreadId) |
            """
                .trimIndent()
        var source by mutableStateOf(paragraph)
        ChatListApiFixture().use { api ->
            compose.withViewModel(
                "inline images",
                { ArtifactCatalogModel(api.service.artifacts) { throw it } },
            ) { catalog ->
                val imgUrl = api.server.url("/files/banner.png").toString()
                api.interceptCommand { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifact-references/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png" ->
                            """{"url":"$imgUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$imgUrl","downloadAllowed":true,"filename":"banner.png","contentType":"image/png","previewImageUrl":"$imgUrl","target":{"kind":"file","id":"file-banner"}}"""
                                .toJsonResponse()
                        "/files/banner.png" ->
                            MockResponse()
                                .setHeader("Content-Type", "image/png")
                                .setBody(Buffer().write(pngBytes))
                        else -> null
                    }
                }
                setMarkdown(
                    "img-action",
                    { source },
                    artifacts =
                        testArtifactActions(
                            catalog.inlineImages,
                            threadId,
                            openInlineImage = { link, _ -> openedImages += link },
                        ),
                    links = recordLinks(),
                    scrollable = true,
                )
                assertUnavailableCards(0)
                assertDisplayed(partialText("Approve"), partialText("now"))
                val bannerImage =
                    hasContentDescription("Banner", substring = true) and hasClickAction()
                awaitMatch(bannerImage, 5_000).scrollAndClick()
                onIdle { source = table }
                val tableImage = hasContentDescription("Table banner") and hasClickAction()
                waitExists(tableImage, 5_000)
                assertUnavailableCards(0)
                node(tableImage).clickAndExpect {
                    assertEquals(2, openedLinks.size)
                    openedLinks.forEach { link ->
                        val url = (link as ConversationLink.Web).url
                        assertEquals("/connectors/github/connect", url.encodedPath)
                        assertEquals("threadId=$otherThreadId", url.encodedQuery)
                    }
                    assertTrue(openedImages.isEmpty())
                }
                val passages =
                    conversationMarkdownFindPassages(
                        source = paragraph,
                        artifactCards = true,
                        imageNames = mapOf(imageRef to "banner.png"),
                        actionContext = actionContext,
                        artifactParser = WorkspaceArtifactParser,
                        externalActions = WorkspaceExternalActions(),
                    )
                assertTrue(passages.any { it.text.contains("Banner") })
            }
        }
    }
}
