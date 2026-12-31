package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.chat.ExternalConversationActionBlock as ExternalBlock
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
        assertNull(action(authorization))
        assertNull(action("https://app.okou.ai$authorization$callback"))
        val request = BrowserUserActionRequest(inputToken, threadId, "Check A + B")
        assertEquals(
            ExternalBlock.BrowserUserAction(input + callback, request),
            action(input + callback),
        )
        assertUnavailable(input + callback.replace(threadId, otherThreadId))
        assertNull(action("https://other.example$input$callback"))
        assertNull(action("https://app.okou.ai/other/..$input$callback"))
    }

    @Test
    fun confirmationRetainsTheWholeLabelOnceAndWaitsForStreamingBoundaries() {
        val url = BuildConfig.WEB_ORIGIN.trimEnd('/') + "/actions/$actionId"
        val label = "Choose **Drive** account second@example.invalid"
        val hooks =
            MarkdownParseHooks(
                classifyAction = { destination, _, _ -> action(destination) },
                standaloneParagraphAction = ::classifyStandaloneConversationAction,
            )
        fun parse(source: String, streaming: Boolean = false) =
            (markdownBlocks(
                        source,
                        interactiveLinks = true,
                        requireUrlTerminator = streaming,
                        parseHooks = hooks,
                    )
                    .single() as MarkdownBlock.Paragraph)
                .content
        val labeled = parse("[$label]($url)", streaming = true)
        val card = labeled.actions.single()
        assertEquals(ExternalBlock.Approval(url, actionId, threadId), card.payload)
        assertEquals(
            "Choose Drive account second@example.invalid",
            labeled.text.text.substring(0, card.start),
        )
        assertTrue(card.retainsLabel)
        assertEquals(card.start, card.end)
        val bare = parse(url).actions.single()
        assertEquals(0, bare.start)
        assertEquals(url.length, bare.end)
        assertFalse(bare.retainsLabel)
        assertTrue(parse(url, streaming = true).actions.isEmpty())
        assertTrue(parse("[Select]($url", streaming = true).actions.isEmpty())
        assertTrue(parse("[$label]($url.)").actions.isEmpty())
    }

    @Test
    fun onlyCanonicalActionUrlsBecomeApprovals() {
        val path = "/actions/$actionId"
        val url = BuildConfig.WEB_ORIGIN.trimEnd('/') + path
        val card = ExternalBlock.Approval(url, actionId, threadId)
        assertEquals(card, action(path))
        assertEquals(card, action(url))
        assertEquals(card.copy(threadId = null), classifyStandaloneConversationAction(url))
        for (legacy in
            listOf(
                "/subscriptions/$accountId/reset?idempotencyKey=$requestId",
                "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Build",
                "/mail/drafts/$actionId",
                "/mail/drafts/batch?batch=$actionId",
                "/connectors/github/connect?threadId=$threadId",
                "/connectors/permissions?permission=search",
                "https://other.example$path",
                "https://user@app.okou.ai$path",
                "$url?duration=1h",
                "$url#approve",
                "$path/",
                "/actions/not-a-uuid",
                "/connectors/oauth/confirm?attemptId=$actionId",
                ".$path",
            )) {
            assertNull(legacy, action(legacy))
            assertNull(legacy, classifyStandaloneConversationAction(legacy))
        }
    }
}
