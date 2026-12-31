package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.failedEventWire
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.testHistoryEvent
import org.junit.Assert.*
import org.junit.Test

class PlayConversationTest {
    private val context = ConversationActionContext(CHAT_PERSONAL)
    private val plans = "/?settings=billing&billingView=plans"
    private val banking =
        "/banking/access?reason=Review+spending&threadId=$CHAT_PERSONAL&callbackPrompt=Continue"

    private fun project(type: String, payload: String) =
        project(testHistoryEvent(type = type, payload = payload, run = null))

    private fun project(event: HistoryEvent): HistoryMessage {
        val checkpoint =
            HistoryCheckpoint(CHAT_PERSONAL, listOf(event), HistoryCursor(event.id, event.seqId))
        return projectHistory(checkpoint, allowCreditAdvice = financialActions != null)
            .messages
            .single()
    }

    private fun paragraph(blocks: List<HistoryBlock>, streaming: Boolean = false): MarkdownContent {
        val reply =
            ReplyMarkdown(
                blocks,
                interactiveLinks = true,
                requireUrlTerminator = streaming,
                actionContext = context,
                externalActions = WorkspaceExternalActions(),
            )
        return (reply.parsed.single().single() as MarkdownBlock.Paragraph).content
    }

    private fun MarkdownContent.destinations() =
        text.getStringAnnotations(ConversationLinkAnnotation, 0, text.length).map { it.item }

    @Test
    fun restoredRepliesKeepFinancialLinksAndLabelsWithoutCreatingNativeActions() {
        val state = "a".repeat(43)
        for (url in
            listOf(
                plans,
                "https://app.okou.ai$plans&presentationPaywallRun=$CHAT_PERSONAL",
                "https://checkout.stripe.com/c/pay/example?ref=a%2Bb",
                "https://login.link.com/auth?scope=payment_methods.agentic&state=$state",
                "https://app.link.com/activity/approve/request?token=a%2Bb",
                "https://hooks.stripe.com/3d_secure_2/hosted/verify",
                banking,
                "https://example.org/path?q=ordinary",
            )) {
            val restored = project("output.message", """{"content":"[Review]($url) and $url"}""")
            val content = paragraph(restored.blocks)
            assertTrue(url, content.actions.isEmpty())
            assertEquals("Review and $url", content.text.text)
            assertEquals(listOf(url, url), content.destinations())
            val link = conversationLink(content.destinations().first()) as ConversationLink.Web
            assertEquals(
                if (url.startsWith("/")) TrustedPlatformUrls.defaultWebOrigin + url else url,
                link.url.toString(),
            )
        }
    }

    @Test
    fun relativePlanLinksKeepTheirQueryRegardlessOfParameterOrder() {
        for (url in
            listOf(
                "/?billingView=plans&settings=billing",
                "/?source=chat&settings=billing&ref=a%2Bb&billingView=plans#compare",
            )) {
            val block = HistoryBlock(HistoryBlockKind.Text, "[Plans]($url) and $url")
            val destination = TrustedPlatformUrls.defaultWebOrigin + url
            val streaming = paragraph(listOf(block), streaming = true)
            assertEquals(listOf(destination), streaming.destinations())
            val content = paragraph(listOf(block))
            assertEquals("Plans and $url", content.text.text)
            assertEquals(listOf(destination, destination), content.destinations())
            assertTrue(content.actions.isEmpty())
            val image =
                HistoryBlock(HistoryBlockKind.Text, "[![Plans](https://example.org/a.png)]($url)")
            assertEquals(destination, paragraph(listOf(image)).images.single().outerLink)
        }
        val unrelated = "/?source=chat&billingView=plans&settings=other"
        val block = HistoryBlock(HistoryBlockKind.Text, "[Other]($unrelated) and $unrelated")
        assertTrue(paragraph(listOf(block)).destinations().isEmpty())
    }

    @Test
    fun streamingWaitsForTheWholeBareUrl() {
        fun parse(text: String) =
            paragraph(listOf(HistoryBlock(HistoryBlockKind.Text, text)), streaming = true)
        assertTrue(parse(plans).destinations().isEmpty())
        assertEquals(listOf(plans), parse("$plans next").destinations())
        assertEquals(listOf(banking), parse("[Review]($banking)").destinations())
    }

    @Test
    fun bankingLinksStayOrdinaryWithoutNativeFinancialControls() {
        for (url in
            listOf(
                banking.replace(CHAT_PERSONAL, "22222222-2222-4222-8222-222222222222"),
                banking + "&reason=again",
            )) {
            val content = paragraph(listOf(HistoryBlock(HistoryBlockKind.Text, url)))
            assertEquals(listOf(url), content.destinations())
            assertTrue(content.actions.isEmpty())
        }
    }

    @Test
    fun browserInteractionsAndAuthenticatedReviewLinksRemainAvailableOnPlay() {
        val suffix = "A".repeat(43)
        val key = "44444444-4444-4444-8444-444444444444"
        fun action(path: String) = classifyConversationActionUrl(path, context)

        assertTrue(
            action("/browsers/$CHAT_PERSONAL") is ExternalConversationActionBlock.BrowserSession,
        )
        val review = action("/actions/$key") as ExternalConversationActionBlock.Approval
        assertEquals(key, review.id)
        assertEquals(CHAT_PERSONAL, review.threadId)
        assertNull(action("/actions/$key?duration=always"))
        val input = "/browser/actions/vm0_browser_user_action_$suffix"
        assertTrue(
            action("$input?threadId=$CHAT_PERSONAL&callbackPrompt=Continue")
                is ExternalConversationActionBlock.BrowserUserAction,
        )
    }

    @Test
    fun opaqueFinancialRequestsKeepOnlyTheirOrdinaryLinkOnPlay() {
        for (type in listOf("bank.access", "wallet.connect", "wallet.approval")) {
            assertFalse(allowNativeApproval(type))
        }
        assertTrue(allowNativeApproval("browser.authorize"))
        assertTrue(allowNativeApproval("subscription.reset"))
    }

    @Test
    fun creditErrorsOmitServerAdviceWithoutEditingIdenticalAgentText() {
        val advice = "Upgrade to Pro to get more credits: https://app.okou.ai$plans"
        val error =
            project("output.error", """{"content":"$advice","error":"insufficient_credits"}""")
        val failed = project(HistoryEvent.decode(failedEventWire("insufficient_credits")))
        for (message in listOf(error, failed)) {
            assertEquals("insufficient_credits", message.failureReason)
            assertTrue(message.blocks.isEmpty())
            val copy =
                assistantRunFailureCopy(
                    message.failureReason,
                    allowCreditGuidance = financialActions != null,
                )
            assertEquals(ConversationR.string.run_failure_insufficient_credits_title, copy.title)
            assertNull(copy.description)
        }
        assertEquals(
            advice,
            project("output.message", """{"content":"$advice"}""").blocks.single().text,
        )
        val other = project("output.error", """{"content":"Try again","error":"other"}""")
        assertEquals("Try again", other.blocks.first().text)
    }
}
