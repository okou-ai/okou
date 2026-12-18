package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.InlineArtifactImages
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class BareUrlMarkdownLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    private val actionContext =
        ConversationActionContext(threadId, orgId = "org_1", userId = "user_1")
    private val isButtonCard = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    private fun artifactActions(
        images: InlineArtifactImages? = null,
        threadId: String = "",
        openInlineImage: ((String, String) -> Unit)? = null,
        open: (String, String) -> Unit = { _, _ -> },
    ) = ChatArtifactActions(open, null, {}, images, threadId, openInlineImage = openInlineImage)

    private fun linkActions(open: (ConversationLink, String) -> Unit = { _, _ -> }) =
        ConversationLinkActions(open, null, {})

    private fun clickableText(text: String) = hasText(text) and hasClickAction()

    private fun assertCardDisplayed(text: String) {
        compose.onNode(clickableText(text)).assertIsDisplayed()
    }

    private fun assertNoCard(text: String) {
        compose.onAllNodes(clickableText(text)).assertCountEquals(0)
    }

    private fun waitForCard(text: String) {
        compose.waitUntilExactlyOneExists(clickableText(text), 5_000)
    }

    private fun assertUnavailableCards(count: Int) {
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(count)
    }

    private fun assertNoText(vararg texts: String, substring: Boolean = false) {
        for (text in texts) compose
            .onAllNodes(hasText(text, substring = substring))
            .assertCountEquals(0)
    }

    private fun SemanticsNodeInteraction.bounds() = fetchSemanticsNode().boundsInRoot

    private fun List<ConversationLink>.webUrls() = map {
        (it as ConversationLink.Web).url.toString()
    }

    private fun assistantMessage(
        id: String,
        text: String,
        runId: String? = "run-1",
        streaming: Boolean = false,
    ) =
        HistoryMessage(
            id,
            runId,
            HistoryRole.Assistant,
            listOf(HistoryBlock(HistoryBlockKind.Text, text)),
            streaming = streaming,
        )

    private fun setMarkdown(
        messageId: String,
        source: () -> String,
        artifacts: ChatArtifactActions? = artifactActions(),
        links: ConversationLinkActions? = linkActions(),
        requireUrlTerminator: () -> Boolean = { false },
        context: ConversationActionContext? = actionContext,
        dark: Boolean = false,
        scrollable: Boolean = false,
        width: Dp? = null,
        fontScale: Float? = null,
    ) {
        compose.setContent {
            OkouTheme(dark = dark) {
                val body: @Composable () -> Unit = {
                    val content: @Composable () -> Unit = {
                        HistoryMarkdown(
                            source = source(),
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = artifacts,
                            messageId = messageId,
                            artifactTurnKey = messageId,
                            links = links,
                            requireUrlTerminator = requireUrlTerminator(),
                            actionContext = context,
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
                    CompositionLocalProvider(
                        LocalDensity provides Density(1f, fontScale),
                        content = body,
                    )
                } else body()
            }
        }
    }

    @Test
    fun barePreviewableArtifactUrlsRenderArtifactCardsWithAccurateKindsAndOpenHandler() {
        val opened = mutableListOf<String>()
        val source =
            """
            Generated outputs:
            链接：https://a.okou.io/j0cekeay38.png。

            /api/web/file-url?file_id=file-1&filename=demo.mp4

            https://launch.okou.app/reports/q4?tab=summary#revenue

            /artifacts/slidesdeck.html#slide-3
            """
                .trimIndent()
        setMarkdown(
            "reply-1",
            { source },
            artifacts = artifactActions { link, _ -> opened += link },
        )
        for ((title, subtitle) in
            listOf(
                "j0cekeay38.png" to "Image",
                "demo.mp4" to "Video",
                "launch.okou.app" to "Website",
                "slidesdeck.html" to null,
            )) {
            compose.onNodeWithText(title).assertIsDisplayed().performClick()
            if (subtitle != null) compose.onNodeWithText(subtitle).assertIsDisplayed()
        }
        assertEquals(
            listOf(
                "https://a.okou.io/j0cekeay38.png",
                "/api/web/file-url?file_id=file-1&filename=demo.mp4",
                "https://launch.okou.app/reports/q4?tab=summary#revenue",
                "/artifacts/slidesdeck.html#slide-3",
            ),
            opened,
        )
    }

    @Test
    fun urlsInsideCodeFencesIndentedCodeInlineCodeAndTablesDoNotPromoteToCards() {
        val badAction =
            "https://app.okou.ai/connectors/accounts/11111111-1111-4111-8111-111111111111/select"
        val rejectedLink = "/connectors/github/connect?threadId=$otherThreadId"
        val allowedLink = "https://app.okou.ai/connectors/github/connect?threadId=$threadId"
        val artifact = "https://a.okou.io/j0cekeay38.png"
        val afterCode = "https://a.okou.io/abcd123456.pdf"
        val opened = mutableListOf<String>()
        val openedLinks = mutableListOf<ConversationLink>()
        val source =
            """
            Type `<img src="` and open $afterCode

            Inline code `$artifact` and `$badAction`.

            Incomplete tag: <img alt="see *this image* and `this example`
            $artifact

            ```
            $artifact
            $badAction
            ```

                $artifact

            | Item | Link |
            | --- | --- |
            | Image | $artifact |
            | Retired | Retired: $badAction |
            | Other chat | [Connect from the other chat]($rejectedLink) |
            | This chat | [Connect from this chat]($allowedLink) |
            """
                .trimIndent()
        setMarkdown(
            "reply-code",
            { source },
            artifacts = artifactActions { link, _ -> opened += link },
            links = linkActions { link, _ -> openedLinks += link },
        )
        compose.onNodeWithText("abcd123456.pdf").performClick()
        assertEquals(listOf(afterCode), opened)
        assertUnavailableCards(0)
        // Artifact card shows "Image" subtitle only when promoted; table cell has text "Image" so
        // check click action absent for j0cekeay38.png card
        assertNoCard("j0cekeay38.png")
        for (label in listOf("Retired: $badAction", "Connect from the other chat")) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue("Failed to read layout for $label", it(layouts))
            }
            val text = layouts.single().layoutInput.text
            assertTrue(
                "Expected no link annotations for $label",
                text.getLinkAnnotations(0, text.length).isEmpty(),
            )
        }
        compose.onNodeWithText("Connect from this chat").performFirstLinkClick()
        assertEquals(listOf(allowedLink), openedLinks.webUrls())
    }

    @Test
    fun streamingBareUrlStaysPlainUntilTerminatedAndReevaluatesOnDurablePersistence() {
        val url = "https://a.okou.io/j0cekeay38.png"
        var text by mutableStateOf("Result: https://a.okou.io/j0cekeay")
        var streaming by mutableStateOf(true)
        val opened = mutableListOf<String>()

        setMarkdown(
            "stream-reply",
            { text },
            artifacts = artifactActions { link, _ -> opened += link },
            requireUrlTerminator = { streaming },
        )
        assertNoCard("j0cekeay38.png")

        // Complete URL still at tail while streaming -> must stay plain text
        text = "Result: $url"
        compose.waitForIdle()
        assertNoCard("j0cekeay38.png")

        // Durable persistence replaces streaming message with IDENTICAL text -> must promote
        // immediately
        streaming = false
        waitForCard("j0cekeay38.png")
        compose.onNode(clickableText("j0cekeay38.png")).performClick()
        assertEquals(listOf(url), opened)
    }

    @Test
    fun streamingTerminatorPromotesBareUrlOnceWhitespaceOrClosingWrapperArrives() {
        val url = "https://a.okou.io/j0cekeay38.png"
        val opened = mutableListOf<ConversationLink>()
        var text by mutableStateOf("($url")
        setMarkdown(
            "stream-wrap",
            { text },
            links = linkActions { link, _ -> opened += link },
            requireUrlTerminator = { true },
        )
        assertNoCard("j0cekeay38.png")

        text = "($url)"
        waitForCard("j0cekeay38.png")
        // Standalone outer parentheses around the single card are omitted
        assertNoText("(", ")")

        val wrappedUrl = "https://a.okou.io/bbbbbbbbbb.png"
        text = "【$wrappedUrl】"
        waitForCard("bbbbbbbbbb.png")
        assertNoText("【", "】")

        val bracketedUrl = "https://a.okou.io/cccccccccc.png"
        text = "[$bracketedUrl]Next"
        waitForCard("cccccccccc.png")
        compose.onNodeWithText("]Next", substring = true).assertIsDisplayed()

        val ipv6 = "https://[2001:db8::1]"
        text = "{$wrappedUrl}[$ipv6]"
        waitForCard("bbbbbbbbbb.png")
        compose.onNodeWithText(ipv6, substring = true).performFirstLinkClick()
        assertEquals(listOf("$ipv6/"), opened.webUrls())
    }

    @Test
    fun unicodeSpacesSeparateStreamingArtifactLinksFromProse() {
        val url = "https://a.okou.io/j0cekeay38.png"
        val opened = mutableListOf<String>()
        setMarkdown(
            "unicode-spaces",
            { "Result\u00A0$url\u3000下一步" },
            artifacts = artifactActions { link, _ -> opened += link },
            links = null,
            requireUrlTerminator = { true },
            context = null,
        )
        compose.onNodeWithText("Result", substring = true).assertIsDisplayed()
        compose.onNodeWithText("下一步", substring = true).assertIsDisplayed()
        compose.onNode(clickableText("j0cekeay38.png")).performClick()
        assertEquals(listOf(url), opened)
    }

    @Test
    fun unavailableActionCardRendersAtNarrowWidthHighFontScaleAndDarkTheme() {
        val retired =
            "https://app.okou.ai/connectors/accounts/11111111-1111-4111-8111-111111111111/select"
        val crossChat = "/connectors/github/connect?threadId=$otherThreadId&callbackPrompt=Continue"
        val validAction = "https://app.okou.ai/browsers/$threadId"
        val opened = mutableListOf<ConversationLink>()
        setMarkdown(
            "action-narrow",
            { "Before\n\n$retired\n\n$crossChat\n\n$validAction" },
            links = linkActions { link, _ -> opened += link },
            dark = true,
            scrollable = true,
            width = 320.dp,
            fontScale = 2.0f,
        )
        assertUnavailableCards(2)
        compose.onAllNodes(hasText("Action unavailable")).assertCountEquals(2)
        compose
            .onNode(hasTestTag("browser-session-card") and hasClickAction())
            .performScrollTo()
            .performClick()
        assertTrue(opened.isEmpty())
        assertEquals(validAction, shadowOf(compose.activity).nextStartedActivity.dataString)
    }

    @Test
    fun bareUrlKeepsLiteralMarkersWhileSeparatedProseKeepsMarkdownFormatting() {
        val crossMemberWithStars =
            "https://app.okou.ai/connectors/permissions?connectorSlug=github&permission=read&orgId=other_org&userId=user_1&callbackPrompt=*hi*_now"
        val duplicateThreadAfterIntrawordStars =
            "https://app.okou.ai/connectors/github/connect?threadId=$threadId&callbackPrompt=run*1*now&threadId=$otherThreadId"
        val duplicateThreadAfterDotUnderscores =
            "https://app.okou.ai/connectors/github/connect?threadId=$threadId&callbackPrompt=check._init_now&threadId=$otherThreadId"
        val dunderUrl = "https://github.com/org/repo/blob/main/pkg/__init__.py"
        val dotDunderUrl = "https://github.com/org/repo/blob/main/.__init__.py"
        val stemDotUnderscoreUrl = "https://github.com/org/repo/blob/main/foo._bar_.py"
        val intrawordStarPathUrl = "https://example.com/foo*bar*baz"
        val underscorePathUrl = "https://example.com/archive.zip_backup/part"
        val hostEmphasisUrl = "https://example.com"
        val storedBatchUrl =
            "https://app.okou.ai/mail/drafts/batch?batch=11111111-1111-4111-8111-111111111111"
        val walletDotUnderscore =
            "https://login.link.com/auth?scope=payment_methods.agentic&sig=abc._def_"
        val inlineOpened = mutableListOf<ConversationLink>()
        val cardOpened = mutableListOf<String>()
        val source =
            """
            Check $crossMemberWithStars please.

            $duplicateThreadAfterIntrawordStars

            $duplicateThreadAfterDotUnderscores

            See https://a.okou.io/j0cekeay38.png. **Important note** and https://a.okou.io/bbbbbbbbbb.png. **Summary** and 【https://a.okou.io/cccccccccc.png **Tag**】

            Also https://a.okou.io/dddddddddd.png. _Italic note_ and 【https://a.okou.io/eeeeeeeeee.png. __Bold note__】

            请看 https://a.okou.io/gggggggggg.png **重点**说明 以及 https://a.okou.io/hhhhhhhhhh.png. **注意**事项

            Trailing prose https://a.okou.io/iiiiiiiiii.png. **Note**s and https://a.okou.io/kkkkkkkkkk.png. _Summary_—details and https://a.okou.io/mmmmmmmmmm.png *ItalicTail*

            Code link: $dunderUrl

            Dot code link: $dotDunderUrl

            Stem underscore link: $stemDotUnderscoreUrl

            Star path link: $intrawordStarPathUrl

            Underscore path link: $underscorePathUrl

            Host emphasis link: $hostEmphasisUrl *HostNote*

            Batch link: $storedBatchUrl. Also see https://a.okou.io/ffffffffff.png. **Next**

            Wallet link: $walletDotUnderscore
            """
                .trimIndent()
        setMarkdown(
            "emphasis-url",
            { source },
            artifacts = artifactActions { link, _ -> cardOpened += link },
            links = linkActions { link, _ -> inlineOpened += link },
            scrollable = true,
        )
        assertUnavailableCards(3)
        assertNoText("threadId=$otherThreadId", substring = true)
        compose.onNodeWithText("Check", substring = true).assertIsDisplayed()
        compose.onNodeWithText("please.", substring = true).assertIsDisplayed()
        val expectedCards =
            listOf(
                "j0cekeay38.png",
                "bbbbbbbbbb.png",
                "cccccccccc.png",
                "dddddddddd.png",
                "eeeeeeeeee.png",
                "gggggggggg.png",
                "hhhhhhhhhh.png",
                "iiiiiiiiii.png",
                "kkkkkkkkkk.png",
                "mmmmmmmmmm.png",
                "ffffffffff.png",
            )
        for (file in expectedCards) compose
            .onNode(clickableText(file))
            .performScrollTo()
            .performClick()
        assertEquals(expectedCards.map { "https://a.okou.io/$it" }, cardOpened)
        for (snippet in
            listOf(
                ". Important note and",
                ". Summary and",
                "Tag】",
                ". Italic note and",
                ". Bold note】",
                "重点说明 以及",
                ". 注意事项",
                ". Notes and",
                ". Summary—details",
                "ItalicTail",
                "Host emphasis link: $hostEmphasisUrl HostNote",
                ". Next",
            )) {
            compose.onNodeWithText(snippet, substring = true).performScrollTo().assertIsDisplayed()
        }
        assertNoText(
            "**",
            "*ItalicTail*",
            "*HostNote*",
            "_Italic",
            "_Summary",
            "__Bold",
            substring = true,
        )
        val inlineTargets =
            listOf(
                dunderUrl to dunderUrl,
                dotDunderUrl to dotDunderUrl,
                stemDotUnderscoreUrl to stemDotUnderscoreUrl,
                intrawordStarPathUrl to intrawordStarPathUrl,
                underscorePathUrl to underscorePathUrl,
                "Host emphasis link: $hostEmphasisUrl HostNote" to "$hostEmphasisUrl/",
                storedBatchUrl to storedBatchUrl,
                walletDotUnderscore to walletDotUnderscore,
            )
        for ((linkText, _) in inlineTargets) {
            compose
                .onNodeWithText(linkText, substring = true)
                .performScrollTo()
                .performFirstLinkClick()
        }
        assertEquals(inlineTargets.map { it.second }, inlineOpened.webUrls())
    }

    @Test
    fun earlierReplyBareArtifactsDeduplicateAndKeepCopyReplyAndSearchAligned() {
        val a1 = "https://a.okou.io/aaaaaaaaaa.png"
        val a2 = "https://a.okou.io/bbbbbbbbbb.pdf"
        val first = assistantMessage("earlier-1", "Created $a1 and $a2")
        val latest = assistantMessage("latest-1", "Updated $a1")
        val group =
            ReplyMarkdown(
                    latest.blocks,
                    interactiveLinks = true,
                    earlier = earlierReplyArtifacts(listOf(first)),
                )
                .footer
        assertEquals(listOf(ReplyArtifact(a2, "bbbbbbbbbb.pdf")), group.cards)
        assertTrue(group.followsCard)

        val pages =
            ReplyMarkdown(first.blocks, interactiveLinks = true).previewPages(first.id, first.id) {
                true
            }
        assertEquals(listOf(a1, a2), pages.map { it.second.source })

        // Copy reply preserves raw URL text without injecting card UI chrome
        assertEquals("Check $a1", conversationMarkdownForCopy("Check $a1", "Image"))

        // Workspace search block indices remain aligned when bare URLs are present
        val multi = "Intro $a1\n\nTarget paragraph here."
        val targetStart = multi.indexOf("Target")
        val target =
            assistantMessage("search-1", multi, runId = null)
                .workspaceSearchTarget(
                    targetStart until targetStart + "Target".length,
                    inlineImages = true,
                )
        assertEquals("1", target.markdownBlockPath)
        assertNull(target.markdownImage)
    }

    @Test
    fun collapsedEarlierReplyPromotesOnlyItsTerminatedOrPersistedUrls() {
        val ready = "/artifacts/aaaaaaaaaa.pdf"
        val pending = "/artifacts/bbbbbbbbbb.pdf"
        var earlier by
            mutableStateOf(
                assistantMessage("earlier", "$ready and $pending", "run", streaming = true),
            )
        val latest =
            earlier.copy(
                id = "latest",
                blocks = listOf(HistoryBlock(HistoryBlockKind.Text, "Working")),
            )
        val opened = mutableListOf<String>()
        compose.setContent {
            OkouTheme {
                ConversationMessageRow(
                    conversationTurns(listOf(earlier, latest), setOf("run")).messages.single(),
                    artifactActions = artifactActions { link, _ -> opened += link },
                )
            }
        }
        assertCardDisplayed("aaaaaaaaaa.pdf")
        assertNoCard("bbbbbbbbbb.pdf")

        compose.runOnIdle { earlier = earlier.copy(sourceSeqId = 1L, streaming = false) }
        waitForCard("bbbbbbbbbb.pdf")
        compose.onNode(clickableText("bbbbbbbbbb.pdf")).performClick()
        compose.onAllNodes(clickableText("aaaaaaaaaa.pdf")).assertCountEquals(1)
        assertEquals(listOf(pending), opened)
    }

    @Test
    fun boldWrappedStandaloneBareUrlPromotesCleanlyWithoutOrphanEmphasis() {
        setMarkdown(
            "bold-url",
            { "**https://a.okou.io/j0cekeay38.png**" },
            requireUrlTerminator = { true },
        )
        assertCardDisplayed("j0cekeay38.png")
        assertNoText("**")
    }

    @Test
    fun escapedProseAndHtmlEntitiesNextToBareUrlDecodeCleanly() {
        val url = "https://a.okou.io/j0cekeay38.png"
        setMarkdown(
            "escaped-prose",
            { "Q&amp;A \\*note\\*: type \\<img src=\" then open $url &amp; done." },
        )
        assertCardDisplayed("j0cekeay38.png")
        compose.onNodeWithText("Q&A *note*:", substring = true).assertIsDisplayed()
        compose.onNodeWithText("& done.", substring = true).assertIsDisplayed()
        assertNoText("&amp;", substring = true)
    }

    @Test
    fun nestedEmphasisWrappersRespectOuterUrlTokenBoundary() {
        val promoted = "https://a.okou.io/j0cekeay38.png"
        val embedded = "https://a.okou.io/bbbbbbbbbb.png"
        setMarkdown(
            "nested-emphasis",
            { "***$promoted***\n\nfoo***$embedded***" },
            requireUrlTerminator = { true },
        )
        assertCardDisplayed("j0cekeay38.png")
        assertNoCard("bbbbbbbbbb.png")
    }

    @Test
    fun standaloneBlockquoteCardOmitsOrphanQuoteRailWhileProseQuoteKeepsIt() {
        setMarkdown(
            "quote-cards",
            {
                "> https://a.okou.io/j0cekeay38.png\n\n> Quoted prose https://a.okou.io/bbbbbbbbbb.png"
            },
        )
        assertCardDisplayed("j0cekeay38.png")
        assertCardDisplayed("bbbbbbbbbb.png")
        // Only the second quote (which has prose) renders the structured quote border container
        compose.onNode(hasText("Quoted prose", substring = true)).assertIsDisplayed()
        compose.onAllNodes(hasTestTag("conversation_markdown_quote")).assertCountEquals(1)
        assertNoText("│", substring = true)
    }

    @Test
    fun sameArtifactIdentityDeduplicatesCardsAndReplyCopyOmitsInternalFileUrlEndpoint() {
        val uploadedNamed = "/api/web/file-url?file_id=file-9&filename=diagram.png"
        val uploadedBare = "/api/web/file-url?file_id=file-9"
        val pageOne = "/f/reader/id/spec.pdf#page=1"
        val pageTwo = "/f/reader/id/spec.pdf#page=2"
        val inlineOpened = mutableListOf<ConversationLink>()
        setMarkdown(
            "dedupe-identity",
            {
                "$uploadedNamed\n\n$uploadedBare\n\n$pageOne\n\n$pageTwo\n\n[Open spec again]($pageOne)"
            },
            links = linkActions { link, _ -> inlineOpened += link },
        )
        compose.onAllNodes(hasText("diagram.png") and isButtonCard).assertCountEquals(1)
        compose.onAllNodes(hasText("spec.pdf") and isButtonCard).assertCountEquals(1)
        // Duplicate artifact identities stay inline links instead of promoting extra block cards
        compose.onAllNodes(isButtonCard).assertCountEquals(2)
        for (target in listOf(uploadedBare, pageTwo, "Open spec again")) {
            compose.onNodeWithText(target).performFirstLinkClick()
        }
        assertEquals(3, inlineOpened.size)
        assertTrue(inlineOpened.all { it is ConversationLink.Web })

        val copyCases =
            listOf(
                Triple(
                    "Architecture",
                    "![Architecture]($uploadedNamed)",
                    mapOf(uploadedNamed to "diagram.png"),
                ),
                Triple(
                    "Cover [https://cdn.vm0.io/artifacts/user_reader/id/report.pdf]",
                    "[![Cover](/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png)](/f/reader/id/report.pdf)",
                    mapOf("/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png" to "cover.png"),
                ),
                Triple(
                    "sproutpop-launch-deck [https://welcome-sproutpop-20261125.okou.app/]",
                    "![sproutpop-launch-deck](https://welcome-sproutpop-20261125.okou.app)",
                    emptyMap(),
                ),
                Triple(
                    "01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.pdf\n\nreport.pdf",
                    "![](/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.pdf)\n\n![](/api/web/file-url?file_id=file-9&filename=report.pdf)",
                    emptyMap(),
                ),
            )
        for ((expected, markdown, names) in copyCases) {
            assertEquals(
                "Copy mismatch for $markdown",
                expected,
                conversationMarkdownForCopy(markdown, "Image", names),
            )
        }
    }

    @Test
    fun inlineMarkdownActionLinkRetainsCustomLabelWhileStandaloneActionOmitsIt() {
        val retired = "/connectors/accounts/11111111-1111-4111-8111-111111111111/select"
        val precedingImage = "https://a.okou.io/j0cekeay38.png"
        val galleryOpened = mutableListOf<Pair<String, String>>()
        var source by
            mutableStateOf(
                "$precedingImage\n\n[Approve GitHub]($retired) next.\n\n[Standalone label]($retired)",
            )
        var streaming by mutableStateOf(false)
        setMarkdown(
            "msg-mixed/0",
            { source },
            artifacts =
                artifactActions(openInlineImage = { link, key -> galleryOpened += link to key }),
            links = null,
            requireUrlTerminator = { streaming },
        )
        assertUnavailableCards(2)
        val precedingBottom = compose.onNode(clickableText("j0cekeay38.png")).bounds().bottom
        val retainedLabelTop = compose.onNodeWithText("Approve GitHub").bounds().top
        val actionCards = compose.onAllNodesWithTag("conversation_unavailable_action_card")
        assertEquals(12f, retainedLabelTop - precedingBottom, 1.5f)
        compose.onNodeWithText("next.", substring = true).assertIsDisplayed()
        assertTrue(actionCards[1].bounds().top > actionCards[0].bounds().bottom)
        assertNoText("Standalone label")

        // An action and a pending bare link must not move focus away from the intervening card.
        val mixedMessage =
            assistantMessage(
                "msg-mixed",
                "[Approve GitHub]($retired) and $precedingImage and https://a.okou.io/bbbbbbbbbb.png",
                streaming = true,
            )
        val streamingPages =
            ReplyMarkdown(
                    mixedMessage.blocks,
                    interactiveLinks = false,
                    requireUrlTerminator = mixedMessage.streaming,
                    actionContext = actionContext,
                )
                .previewPages(mixedMessage.id, mixedMessage.id) { false }
        assertEquals(listOf(precedingImage), streamingPages.map { it.second.source })
        compose.runOnIdle {
            source = mixedMessage.blocks.single().text
            streaming = mixedMessage.streaming
        }
        compose.waitUntilExactlyOneExists(hasText("bbbbbbbbbb.png", substring = true), 5_000)
        compose.onNode(clickableText("j0cekeay38.png")).performClick()
        assertEquals(listOf(precedingImage to streamingPages.single().first), galleryOpened)

        val earlier =
            earlierReplyArtifacts(
                listOf(assistantMessage("earlier-1", "https://a.okou.io/bbbbbbbbbb.png")),
            )
        val streamingGroup =
            ReplyMarkdown(
                    mixedMessage.blocks,
                    earlier = earlier,
                    interactiveLinks = true,
                    requireUrlTerminator = true,
                    actionContext = actionContext,
                )
                .footer
        assertEquals(1, streamingGroup.cards.size)

        val actionTailGroup =
            ReplyMarkdown(
                    listOf(HistoryBlock(HistoryBlockKind.Text, retired)),
                    earlier = earlier,
                    interactiveLinks = true,
                    actionContext = actionContext,
                )
                .footer
        assertTrue(actionTailGroup.followsCard)
    }

    @Test
    fun tableCellWithEscapedPipeSlicesBareUrlCleanly() {
        val url = "https://example.com/docs"
        val quotedUrl = "https://example.com/quoted-table"
        val tailPipeUrl = "https://example.com/tail-pipe"
        val opened = mutableListOf<ConversationLink>()
        val source =
            """
            <img alt="unclosed

            | Col | Value |
            | --- | --- |
            | Note | A \| B $url |

            > | Quoted |
            > | --- |
            > | $quotedUrl |

            | Tail |
            | --- |
            | X \| Y $tailPipeUrl"""
                .trimIndent()
        setMarkdown(
            "table-pipe",
            { source },
            artifacts = null,
            links = linkActions { link, _ -> opened += link },
        )
        compose.onNodeWithText("A | B $url").assertIsDisplayed().performFirstLinkClick()
        compose.onNodeWithText(quotedUrl, substring = true).performFirstLinkClick()
        compose.onNodeWithText("X | Y $tailPipeUrl").assertIsDisplayed().performFirstLinkClick()
        assertEquals(3, opened.size)
        assertEquals(listOf(url, quotedUrl, tailPipeUrl), opened.webUrls())
    }

    @Test
    fun welcomeImageSyntaxForWebsitePromotesToCardAndCodeComparisonDoesNotBreakFollowingUrls() {
        val welcomeDeck = "https://welcome-sproutpop-20261125.okou.app"
        val invalidPermission = "/connectors/permissions?permission=read&orgId=org_1&userId=user_1"
        val inlineOpened = mutableListOf<ConversationLink>()
        val source =
            """
            ```kotlin
            if (a <b) println("ok")
            ```

            For <p90: https://a.okou.io/j0cekeay38.png

            ![sproutpop-launch-deck](<$welcomeDeck>)

            $welcomeDeck

            $invalidPermission
            """
                .trimIndent()
        setMarkdown(
            "welcome-and-lt",
            { source },
            links = linkActions { link, _ -> inlineOpened += link },
        )
        compose.onNode(hasText("j0cekeay38.png") and isButtonCard).assertIsDisplayed()
        compose.onNode(hasText("sproutpop-launch-deck") and isButtonCard).assertIsDisplayed()
        assertUnavailableCards(1)
        compose.onNodeWithText(welcomeDeck).performFirstLinkClick()
        assertEquals(1, inlineOpened.size)
    }

    @Test
    fun missingInlineLinkFocusClearsRestoreKeyInTouchMode() =
        verifyMissingInlineLinkFocus("msg_focus_touch", keyboardMode = false)

    @Test
    fun missingInlineLinkFocusFallsBackToReplyBodyInKeyboardMode() =
        verifyMissingInlineLinkFocus("msg_focus_keyboard", keyboardMode = true)

    private fun verifyMissingInlineLinkFocus(messageId: String, keyboardMode: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (keyboardMode) instrumentation.setInTouchMode(false)
        try {
            if (keyboardMode) compose.activityRule.scenario.recreate()
            var replyText by
                mutableStateOf("/artifacts/artifacts2.md\n\n[Open again](/artifacts/artifacts2.md)")
            var linkRestoreKey by mutableStateOf<String?>(null)
            var clickedLinkKey: String? = null
            compose.setContent {
                OkouTheme(dark = false) {
                    val row: @Composable () -> Unit = {
                        ConversationMessageRow(
                            ConversationMessage(
                                assistantMessage(messageId, replyText, runId = "run_1"),
                            ),
                            artifactActions = artifactActions(),
                            links =
                                ConversationLinkActions(
                                    { _, key -> clickedLinkKey = key },
                                    linkRestoreKey,
                                    { linkRestoreKey = null },
                                ),
                            actionContext = actionContext,
                        )
                    }
                    if (keyboardMode) Box(Modifier.width(360.dp)) { row() } else row()
                }
            }
            compose.onNodeWithText("Open again").performFirstLinkClick()
            val savedKey = checkNotNull(clickedLinkKey)
            compose.runOnIdle {
                replyText = "Updated reply without inline links."
                linkRestoreKey = savedKey
            }
            compose.waitUntilExactlyOneExists(hasText("Updated reply without inline links."), 5_000)
            compose.waitForIdle()
            assertNull(linkRestoreKey)
            if (keyboardMode) {
                compose
                    .onNode(
                        isFocused() and hasAnyAncestor(hasTestTag("message_$messageId")),
                        useUnmergedTree = true,
                    )
                    .assertIsFocused()
            }
        } finally {
            if (keyboardMode) instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun imageWrappedInvalidActionFailsClosedWithoutLaunchingOuterLink() {
        val imageRef = "/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png"
        val pngBytes =
            ByteArrayOutputStream()
                .also {
                    Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                        .compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                .toByteArray()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val openedLinks = mutableListOf<ConversationLink>()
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
        try {
            ChatListApiFixture().use { api ->
                val imgUrl = api.server.url("/files/banner.png").toString()
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifact-references/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png" ->
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(
                                    """{"url":"$imgUrl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$imgUrl","downloadAllowed":true,"filename":"banner.png","contentType":"image/png","previewImageUrl":"$imgUrl","target":{"kind":"file","id":"file-banner"}}""",
                                )
                        "/files/banner.png" ->
                            MockResponse()
                                .setHeader("Content-Type", "image/png")
                                .setBody(Buffer().write(pngBytes))
                        else -> null
                    }
                }
                val images =
                    InlineArtifactImages(api.service.artifacts, scope) { ArtifactProblem.Temporary }
                setMarkdown(
                    "img-action",
                    { source },
                    artifacts =
                        artifactActions(
                            images,
                            threadId,
                            openInlineImage = { link, _ -> openedImages += link },
                        ),
                    links = linkActions { link, _ -> openedLinks += link },
                    scrollable = true,
                )
                assertUnavailableCards(3)
                compose.onNodeWithText("Approve", substring = true).assertIsDisplayed()
                compose.onNodeWithText("now", substring = true).assertIsDisplayed()
                val bannerImage =
                    hasContentDescription("Banner", substring = true) and hasClickAction()
                compose.waitUntilExactlyOneExists(bannerImage, 5_000)
                compose.onNode(bannerImage).performScrollTo().performClick()
                compose.runOnIdle { source = table }
                val tableImage = hasContentDescription("Table banner") and hasClickAction()
                compose.waitUntilExactlyOneExists(tableImage, 5_000)
                assertUnavailableCards(0)
                compose.onNode(tableImage).performClick()
                assertTrue(openedLinks.isEmpty())
                assertEquals(listOf(imageRef, imageRef), openedImages)

                val passages =
                    conversationMarkdownFindPassages(
                        source = paragraph,
                        artifactCards = true,
                        imageNames = mapOf(imageRef to "banner.png"),
                        actionContext = actionContext,
                    )
                assertTrue(passages.any { it.text.contains("Banner") })
            }
        } finally {
            scope.cancel()
        }
    }
}
