package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.InlineArtifactImages
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        ConversationActionContext(threadId = threadId, orgId = "org_1", userId = "user_1")

    private fun artifactActions(open: (String, String) -> Unit = { _, _ -> }) =
        ChatArtifactActions(open = open, restoreKey = null, restored = {})

    private fun linkActions(open: (ConversationLink, String) -> Unit = { _, _ -> }) =
        ConversationLinkActions(open = open, restoreKey = null, restored = {})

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
            val render: @Composable () -> Unit = {
                OkouTheme(dark = dark) {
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
                    } else {
                        content()
                    }
                }
            }
            if (fontScale != null) {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) { render() }
            } else {
                render()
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
        compose.onNodeWithText("j0cekeay38.png").assertIsDisplayed().performClick()
        compose.onNodeWithText("Image").assertIsDisplayed()
        compose.onNodeWithText("demo.mp4").assertIsDisplayed().performClick()
        compose.onNodeWithText("Video").assertIsDisplayed()
        compose.onNodeWithText("launch.okou.app").assertIsDisplayed().performClick()
        compose.onNodeWithText("Website").assertIsDisplayed()
        compose.onNodeWithText("slidesdeck.html").assertIsDisplayed().performClick()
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
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(0)
        // Artifact card shows "Image" subtitle only when promoted; table cell has text "Image" so
        // check click action absent for j0cekeay38.png card
        compose.onAllNodes(hasText("j0cekeay38.png") and hasClickAction()).assertCountEquals(0)
        for (label in listOf("Retired: $badAction", "Connect from the other chat")) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue(it(layouts))
            }
            val text = layouts.single().layoutInput.text
            assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
        }
        compose.onNodeWithText("Connect from this chat").performFirstLinkClick()
        assertEquals(allowedLink, (openedLinks.single() as ConversationLink.Web).url.toString())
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
        compose.onAllNodes(hasText("j0cekeay38.png") and hasClickAction()).assertCountEquals(0)

        // Complete URL still at tail while streaming -> must stay plain text
        text = "Result: $url"
        compose.waitForIdle()
        compose.onAllNodes(hasText("j0cekeay38.png") and hasClickAction()).assertCountEquals(0)

        // Durable persistence replaces streaming message with IDENTICAL text -> must promote
        // immediately
        streaming = false
        compose.waitUntilExactlyOneExists(hasText("j0cekeay38.png") and hasClickAction(), 5_000)
        compose.onNode(hasText("j0cekeay38.png") and hasClickAction()).performClick()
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
        compose.onAllNodes(hasText("j0cekeay38.png") and hasClickAction()).assertCountEquals(0)

        text = "($url)"
        compose.waitUntilExactlyOneExists(hasText("j0cekeay38.png") and hasClickAction(), 5_000)
        // Standalone outer parentheses around the single card are omitted
        compose.onAllNodes(hasText("(")).assertCountEquals(0)
        compose.onAllNodes(hasText(")")).assertCountEquals(0)

        val wrappedUrl = "https://a.okou.io/bbbbbbbbbb.png"
        text = "【$wrappedUrl】"
        compose.waitUntilExactlyOneExists(hasText("bbbbbbbbbb.png") and hasClickAction(), 5_000)
        compose.onAllNodes(hasText("【")).assertCountEquals(0)
        compose.onAllNodes(hasText("】")).assertCountEquals(0)

        val bracketedUrl = "https://a.okou.io/cccccccccc.png"
        text = "[$bracketedUrl]Next"
        compose.waitUntilExactlyOneExists(hasText("cccccccccc.png") and hasClickAction(), 5_000)
        compose.onNodeWithText("]Next", substring = true).assertIsDisplayed()

        val ipv6 = "https://[2001:db8::1]"
        text = "{$wrappedUrl}[$ipv6]"
        compose.waitUntilExactlyOneExists(hasText("bbbbbbbbbb.png") and hasClickAction(), 5_000)
        compose.onNodeWithText(ipv6, substring = true).performFirstLinkClick()
        assertEquals("$ipv6/", (opened.single() as ConversationLink.Web).url.toString())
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
        compose.onNode(hasText("j0cekeay38.png") and hasClickAction()).performClick()
        assertEquals(listOf(url), opened)
    }

    @Test
    fun unavailableActionCardRendersAtNarrowWidthHighFontScaleAndDarkTheme() {
        val retired =
            "https://app.okou.ai/connectors/accounts/11111111-1111-4111-8111-111111111111/select"
        val crossChat = "/connectors/github/connect?threadId=$otherThreadId&callbackPrompt=Continue"
        val validAction = "https://app.okou.ai/browsers/$threadId"
        val source = "Before\n\n$retired\n\n$crossChat\n\n$validAction"
        val opened = mutableListOf<ConversationLink>()
        setMarkdown(
            "action-narrow",
            { source },
            links = linkActions { link, _ -> opened += link },
            dark = true,
            scrollable = true,
            width = 320.dp,
            fontScale = 2.0f,
        )
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(2)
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
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(3)
        compose
            .onAllNodes(hasText("threadId=$otherThreadId", substring = true))
            .assertCountEquals(0)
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
        for (file in expectedCards) {
            compose.onNode(hasText(file) and hasClickAction()).performScrollTo().performClick()
        }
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
        for (absent in
            listOf("**", "*ItalicTail*", "*HostNote*", "_Italic", "_Summary", "__Bold")) {
            compose.onAllNodes(hasText(absent, substring = true)).assertCountEquals(0)
        }
        for (linkText in
            listOf(
                dunderUrl,
                dotDunderUrl,
                stemDotUnderscoreUrl,
                intrawordStarPathUrl,
                underscorePathUrl,
                "Host emphasis link: $hostEmphasisUrl HostNote",
                storedBatchUrl,
                walletDotUnderscore,
            )) {
            compose
                .onNodeWithText(linkText, substring = true)
                .performScrollTo()
                .performFirstLinkClick()
        }
        assertEquals(
            listOf(
                dunderUrl,
                dotDunderUrl,
                stemDotUnderscoreUrl,
                intrawordStarPathUrl,
                underscorePathUrl,
                "$hostEmphasisUrl/",
                storedBatchUrl,
                walletDotUnderscore,
            ),
            inlineOpened.map { (it as ConversationLink.Web).url.toString() },
        )
    }

    @Test
    fun earlierReplyBareArtifactsDeduplicateAndKeepCopyReplyAndSearchAligned() {
        val a1 = "https://a.okou.io/aaaaaaaaaa.png"
        val a2 = "https://a.okou.io/bbbbbbbbbb.pdf"
        val first =
            HistoryMessage(
                "earlier-1",
                "run-1",
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, "Created $a1 and $a2")),
            )
        val latest =
            HistoryMessage(
                "latest-1",
                "run-1",
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, "Updated $a1")),
            )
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
        val copied = conversationMarkdownForCopy("Check $a1", "Image")
        assertEquals("Check $a1", copied)

        // Workspace search block indices remain aligned when bare URLs are present
        val multi = "Intro $a1\n\nTarget paragraph here."
        val targetStart = multi.indexOf("Target")
        val target =
            HistoryMessage(
                    "search-1",
                    null,
                    HistoryRole.Assistant,
                    listOf(HistoryBlock(HistoryBlockKind.Text, multi)),
                )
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
                HistoryMessage(
                    "earlier",
                    "run",
                    HistoryRole.Assistant,
                    listOf(HistoryBlock(HistoryBlockKind.Text, "$ready and $pending")),
                    streaming = true,
                ),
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
                    artifactActions =
                        ChatArtifactActions(
                            open = { link, _ -> opened += link },
                            restoreKey = null,
                            restored = {},
                        ),
                )
            }
        }
        val readyCard = hasText("aaaaaaaaaa.pdf") and hasClickAction()
        val pendingCard = hasText("bbbbbbbbbb.pdf") and hasClickAction()
        compose.onNode(readyCard).assertIsDisplayed()
        compose.onAllNodes(pendingCard).assertCountEquals(0)

        compose.runOnIdle { earlier = earlier.copy(sourceSeqId = 1L, streaming = false) }
        compose.waitUntilExactlyOneExists(pendingCard, 5_000)
        compose.onNode(pendingCard).performClick()
        compose.onAllNodes(readyCard).assertCountEquals(1)
        assertEquals(listOf(pending), opened)
    }

    @Test
    fun boldWrappedStandaloneBareUrlPromotesCleanlyWithoutOrphanEmphasis() {
        val url = "https://a.okou.io/j0cekeay38.png"
        setMarkdown("bold-url", { "**$url**" }, requireUrlTerminator = { true })
        compose.onNode(hasText("j0cekeay38.png") and hasClickAction()).assertIsDisplayed()
        compose.onAllNodes(hasText("**")).assertCountEquals(0)
    }

    @Test
    fun escapedProseAndHtmlEntitiesNextToBareUrlDecodeCleanly() {
        val url = "https://a.okou.io/j0cekeay38.png"
        setMarkdown(
            "escaped-prose",
            { "Q&amp;A \\*note\\*: type \\<img src=\" then open $url &amp; done." },
        )
        compose.onNode(hasText("j0cekeay38.png") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("Q&A *note*:", substring = true).assertIsDisplayed()
        compose.onNodeWithText("& done.", substring = true).assertIsDisplayed()
        compose.onAllNodes(hasText("&amp;", substring = true)).assertCountEquals(0)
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
        compose.onNode(hasText("j0cekeay38.png") and hasClickAction()).assertIsDisplayed()
        compose.onAllNodes(hasText("bbbbbbbbbb.png") and hasClickAction()).assertCountEquals(0)
    }

    @Test
    fun standaloneBlockquoteCardOmitsOrphanQuoteRailWhileProseQuoteKeepsIt() {
        val a1 = "https://a.okou.io/j0cekeay38.png"
        val a2 = "https://a.okou.io/bbbbbbbbbb.png"
        setMarkdown("quote-cards", { "> $a1\n\n> Quoted prose $a2" })
        compose.onNode(hasText("j0cekeay38.png") and hasClickAction()).assertIsDisplayed()
        compose.onNode(hasText("bbbbbbbbbb.png") and hasClickAction()).assertIsDisplayed()
        // Only the second quote (which has prose) renders the structured quote border container
        compose.onNode(hasText("Quoted prose", substring = true)).assertIsDisplayed()
        compose.onAllNodes(hasTestTag("conversation_markdown_quote")).assertCountEquals(1)
        compose.onAllNodes(hasText("│", substring = true)).assertCountEquals(0)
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
        val isButtonCard = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        compose.onAllNodes(hasText("diagram.png") and isButtonCard).assertCountEquals(1)
        compose.onAllNodes(hasText("spec.pdf") and isButtonCard).assertCountEquals(1)
        // Duplicate artifact identities stay inline links instead of promoting extra block cards
        compose.onAllNodes(isButtonCard).assertCountEquals(2)
        compose.onNodeWithText(uploadedBare).performFirstLinkClick()
        compose.onNodeWithText(pageTwo).performFirstLinkClick()
        compose.onNodeWithText("Open spec again").performFirstLinkClick()
        assertEquals(3, inlineOpened.size)
        assertTrue(inlineOpened.all { it is ConversationLink.Web })

        val copied =
            conversationMarkdownForCopy(
                "![Architecture]($uploadedNamed)",
                "Image",
                mapOf(uploadedNamed to "diagram.png"),
            )
        assertEquals("Architecture", copied)

        val linkedLegacyCopy =
            conversationMarkdownForCopy(
                "[![Cover](/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png)](/f/reader/id/report.pdf)",
                "Image",
                mapOf("/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.png" to "cover.png"),
            )
        assertEquals(
            "Cover [https://cdn.vm0.io/artifacts/user_reader/id/report.pdf]",
            linkedLegacyCopy,
        )

        val copiedWelcomeCard =
            conversationMarkdownForCopy(
                "![sproutpop-launch-deck](https://welcome-sproutpop-20261125.okou.app)",
                "Image",
            )
        assertEquals(
            "sproutpop-launch-deck [https://welcome-sproutpop-20261125.okou.app/]",
            copiedWelcomeCard,
        )

        val copiedBlankAltNonMedia =
            conversationMarkdownForCopy(
                "![](/artifacts/01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.pdf)\n\n![](/api/web/file-url?file_id=file-9&filename=report.pdf)",
                "Image",
            )
        assertEquals(
            "01937f5e1a2b7c3d8e4f5a6b7c8d9e0f.pdf\n\nreport.pdf",
            copiedBlankAltNonMedia,
        )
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
                ChatArtifactActions(
                    open = { _, _ -> },
                    openInlineImage = { link, key -> galleryOpened += link to key },
                    restoreKey = null,
                    restored = {},
                ),
            links = null,
            requireUrlTerminator = { streaming },
        )
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(2)
        val precedingBottom =
            compose
                .onNode(hasText("j0cekeay38.png") and hasClickAction())
                .fetchSemanticsNode()
                .boundsInRoot
                .bottom
        val retainedLabelTop =
            compose.onNodeWithText("Approve GitHub").fetchSemanticsNode().boundsInRoot.top
        val firstActionBottom =
            compose
                .onAllNodesWithTag("conversation_unavailable_action_card")[0]
                .fetchSemanticsNode()
                .boundsInRoot
                .bottom
        val secondActionTop =
            compose
                .onAllNodesWithTag("conversation_unavailable_action_card")[1]
                .fetchSemanticsNode()
                .boundsInRoot
                .top
        assertEquals(12f, retainedLabelTop - precedingBottom, 1.5f)
        compose.onNodeWithText("next.", substring = true).assertIsDisplayed()
        assertTrue(secondActionTop > firstActionBottom)
        compose.onAllNodes(hasText("Standalone label")).assertCountEquals(0)

        // An action and a pending bare link must not move focus away from the intervening card.
        val mixedMessage =
            HistoryMessage(
                "msg-mixed",
                "run-1",
                HistoryRole.Assistant,
                listOf(
                    HistoryBlock(
                        HistoryBlockKind.Text,
                        "[Approve GitHub]($retired) and $precedingImage and https://a.okou.io/bbbbbbbbbb.png",
                    ),
                ),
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
        compose.onNode(hasText("j0cekeay38.png") and hasClickAction()).performClick()
        assertEquals(listOf(precedingImage to streamingPages.single().first), galleryOpened)

        val earlier =
            earlierReplyArtifacts(
                listOf(
                    HistoryMessage(
                        "earlier-1",
                        "run-1",
                        HistoryRole.Assistant,
                        listOf(
                            HistoryBlock(
                                HistoryBlockKind.Text,
                                "https://a.okou.io/bbbbbbbbbb.png",
                            ),
                        ),
                    ),
                ),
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
        assertEquals(
            listOf(url, quotedUrl, tailPipeUrl),
            opened.map { (it as ConversationLink.Web).url.toString() },
        )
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
        val isButtonCard = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        compose.onNode(hasText("j0cekeay38.png") and isButtonCard).assertIsDisplayed()
        compose.onNode(hasText("sproutpop-launch-deck") and isButtonCard).assertIsDisplayed()
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(1)
        compose.onNodeWithText(welcomeDeck).performFirstLinkClick()
        assertEquals(1, inlineOpened.size)
    }

    @Test
    fun missingInlineLinkFocusClearsRestoreKeyInTouchMode() {
        var replyText by
            mutableStateOf("/artifacts/artifacts2.md\n\n[Open again](/artifacts/artifacts2.md)")
        var linkRestoreKey by mutableStateOf<String?>(null)
        var clickedLinkKey: String? = null
        compose.setContent {
            OkouTheme(dark = false) {
                ConversationMessageRow(
                    entry =
                        ConversationMessage(
                            HistoryMessage(
                                "msg_focus_touch",
                                "run_1",
                                HistoryRole.Assistant,
                                listOf(HistoryBlock(HistoryBlockKind.Text, replyText)),
                            ),
                        ),
                    artifactActions =
                        ChatArtifactActions(
                            open = { _, _ -> },
                            restoreKey = null,
                            restored = {},
                        ),
                    links =
                        ConversationLinkActions(
                            open = { _, key -> clickedLinkKey = key },
                            restoreKey = linkRestoreKey,
                            restored = { linkRestoreKey = null },
                        ),
                    actionContext = actionContext,
                )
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
    }

    @Test
    fun missingInlineLinkFocusFallsBackToReplyBodyInKeyboardMode() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            var replyText by
                mutableStateOf("/artifacts/artifacts2.md\n\n[Open again](/artifacts/artifacts2.md)")
            var linkRestoreKey by mutableStateOf<String?>(null)
            var clickedLinkKey: String? = null
            compose.setContent {
                OkouTheme(dark = false) {
                    Box(Modifier.width(360.dp)) {
                        ConversationMessageRow(
                            entry =
                                ConversationMessage(
                                    HistoryMessage(
                                        "msg_focus_keyboard",
                                        "run_1",
                                        HistoryRole.Assistant,
                                        listOf(HistoryBlock(HistoryBlockKind.Text, replyText)),
                                    ),
                                ),
                            artifactActions =
                                ChatArtifactActions(
                                    open = { _, _ -> },
                                    restoreKey = null,
                                    restored = {},
                                ),
                            links =
                                ConversationLinkActions(
                                    open = { _, key -> clickedLinkKey = key },
                                    restoreKey = linkRestoreKey,
                                    restored = { linkRestoreKey = null },
                                ),
                            actionContext = actionContext,
                        )
                    }
                }
            }
            compose.onNodeWithText("Open again").performFirstLinkClick()
            val savedKey = checkNotNull(clickedLinkKey)
            compose.runOnIdle {
                replyText = "Updated reply without inline links."
                linkRestoreKey = savedKey
            }
            compose.waitUntilExactlyOneExists(
                hasText("Updated reply without inline links."),
                5_000,
            )
            compose.waitForIdle()
            assertNull(linkRestoreKey)
            compose
                .onNode(
                    isFocused() and hasAnyAncestor(hasTestTag("message_msg_focus_keyboard")),
                    useUnmergedTree = true,
                )
                .assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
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
                    InlineArtifactImages(api.service.artifacts, scope) {
                        ArtifactProblem.Temporary
                    }
                setMarkdown(
                    "img-action",
                    { source },
                    artifacts =
                        ChatArtifactActions(
                            threadId = threadId,
                            open = { _, _ -> },
                            openInlineImage = { link, _ -> openedImages += link },
                            restoreKey = null,
                            restored = {},
                            images = images,
                        ),
                    links = linkActions { link, _ -> openedLinks += link },
                    scrollable = true,
                )
                compose
                    .onAllNodesWithTag("conversation_unavailable_action_card")
                    .assertCountEquals(3)
                compose.onNodeWithText("Approve", substring = true).assertIsDisplayed()
                compose.onNodeWithText("now", substring = true).assertIsDisplayed()
                val bannerImage =
                    hasContentDescription("Banner", substring = true) and hasClickAction()
                compose.waitUntilExactlyOneExists(bannerImage, 5_000)
                compose.onNode(bannerImage).performScrollTo().performClick()
                compose.runOnIdle { source = table }
                val tableImage = hasContentDescription("Table banner") and hasClickAction()
                compose.waitUntilExactlyOneExists(tableImage, 5_000)
                compose
                    .onAllNodesWithTag("conversation_unavailable_action_card")
                    .assertCountEquals(0)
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
