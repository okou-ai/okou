package ai.okou.android.chat

import ai.okou.android.chat.ExternalConversationActionBlock as ExternalBlock
import ai.okou.android.settings.CodexResetRequest
import org.commonmark.node.*
import org.junit.Assert.*
import org.junit.Test

internal class ConversationUrlScannerTest : ConversationLinkFixture() {

    @Test
    fun streamingTableLinkRecognizesAClosingSpaceAfterAnEscapedPipe() {
        val source = "| Link |\n| --- |\n| A \\| B https://example.com/file"
        assertFalse(bareLinks(source).single().terminated)
        assertTrue(bareLinks("$source ").single().terminated)

        val adjacent = "$source。https://example.org/next"
        assertEquals(listOf(false, false), bareLinks(adjacent).map { it.terminated })
        assertEquals(listOf(false, true), bareLinks("$adjacent ").map { it.terminated })
        assertEquals(listOf(false, true), bareLinks("$adjacent|").map { it.terminated })
    }

    @Test
    fun enclosingMarkdownEmphasisLeavesLiteralUrlSuffixesIntact() {
        val url = "https://example.com/report.md_"
        val nodes = markdownNodes("**Read $url**\n\n| Link |\n| --- |\n| A \\| B **$url**|")
        assertEquals(
            listOf(url, url),
            nodes.filterIsInstance<BareConversationLink>().map { it.destination },
        )
        assertEquals(2, nodes.filterIsInstance<StrongEmphasis>().size)
    }

    @Test
    fun adjacentWrappedUrlsKeepInternalBracketsAndIndependentBoundaries() {
        val url = "https://[2001:db8::1]/report.md?filter=items[0]"
        val inputs = listOf("[$url]", "{$url}", "【$url】", "「$url」", "[**$url**]")
        val destinations = bareLinks(inputs.joinToString("").repeat(32))
        assertEquals(List(160) { url }, destinations.map { it.destination })
        assertTrue(destinations.all { it.terminated })
    }

    @Test
    fun mailReviewUsesTrustedStoredBatchIdsAndSingleDraftPaths() {
        val shortLink = "/mail/drafts/batch?batch=$actionId"
        assertEquals(MailReviewLink.Batch(actionId), mailReviewLink(shortLink))
        assertNull(mailReviewLink("$shortLink&batch=$actionId"))
        assertNull(mailReviewLink("$shortLink&title=Other"))
        assertNull(mailReviewLink("$shortLink#frag"))
        assertNull(mailReviewLink("/mail/drafts/batch?batch=not-a-uuid"))
        assertNull(mailReviewLink("https://example.com$shortLink"))
        assertNull(mailReviewLink("https://example.com/mail/drafts/$actionId"))
        assertEquals(MailReviewLink.Single(actionId), mailReviewLink("/mail/drafts/$actionId/"))
    }

    @Test
    fun browserActionsKeepTheirTrustedDestinationAndRejectCrossChatCallbacks() {
        val token = "vm0_browser_authorization_request_${"A".repeat(43)}"
        val inputToken = "vm0_browser_user_action_${"B".repeat(43)}"
        val authorization = "/browser/authorize/$token"
        val input = "/browser/actions/$inputToken"
        val callback = "?threadId=$threadId&callbackPrompt=Check+A+%2B+B"
        val target = BrowserAuthorizationTarget(token, threadId, null)
        assertEquals(
            ExternalBlock.BrowserAuthorization(authorization, target),
            action(authorization),
        )
        val url = "https://app.okou.ai$authorization$callback"
        assertEquals(
            ExternalBlock.BrowserAuthorization(url, target.copy(prompt = "Check A + B")),
            action(url),
        )
        val request = BrowserUserActionRequest(inputToken, threadId, "Check A + B")
        assertEquals(
            ExternalBlock.BrowserUserAction(input + callback, request),
            action(input + callback),
        )
        for (path in listOf(authorization, input)) {
            assertUnavailable(path + callback.replace(threadId, otherThreadId))
            assertNull(action("https://other.example$path$callback"))
            assertNull(action("https://app.okou.ai/other/..$path$callback"))
        }
    }

    @Test
    fun resetLinksForwardTheOriginalKeyOnlyInTrustedConversationContext() {
        val reset = "/subscriptions/$accountId/reset?idempotencyKey=$requestId"
        val request = CodexResetRequest(accountId, requestId)
        assertEquals(ExternalBlock.WorkspaceAction(reset, request), action(reset))
        assertUnavailable("/subscriptions/$accountId/reset")
        assertNull(action("https://other.example$reset"))
        assertNull(classifyConversationActionUrl(reset, null))
    }

    @Test
    fun remoteDeviceApprovalDispatchesOnlyTrustedSameChatRequests() {
        val query = "remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Diagnose+build"
        val path = "/chats/$threadId?$query"
        val request = RemoteDeviceRequest(threadId, deviceId, actionId, "Diagnose build", null)
        assertRemoteRequest(path, request)
        assertRemoteRequest("https://app.okou.ai$path", request)
        assertNull(action("https://example.org$path"))
        assertNull(action("/chats/$threadId"))
        assertUnavailable("/chats/$otherThreadId?$query")
        assertUnavailable("/chats/$threadId?remoteDeviceApproval=$deviceId")
    }
}
