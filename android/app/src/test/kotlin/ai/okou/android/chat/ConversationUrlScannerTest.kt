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
    fun browserActionsKeepTheirTrustedDestinationAndRejectCrossChatCallbacks() {
        val inputToken = "vm0_browser_user_action_${"B".repeat(43)}"
        val input = "/browser/actions/$inputToken"
        val callback = "?threadId=$threadId&callbackPrompt=Check+A+%2B+B"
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
        assertEquals(card, action("$url?utm_source=chatgpt.com"))
        assertEquals(card, action("$url#approve"))
        assertEquals(card.copy(threadId = null), classifyStandaloneConversationAction(url))
        assertEquals(
            card.copy(threadId = null),
            classifyStandaloneConversationAction("$url?utm_source=chatgpt.com"),
        )
        for (invalid in
            listOf(
                "https://other.example$path",
                "https://user@app.okou.ai$path",
                "$path/",
                "/actions/not-a-uuid",
                ".$path",
            )) {
            assertNull(invalid, action(invalid))
            assertNull(invalid, classifyStandaloneConversationAction(invalid))
        }
    }
}
