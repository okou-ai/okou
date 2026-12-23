package ai.okou.android.chat

import java.util.Locale
import org.commonmark.node.HtmlInline
import org.commonmark.node.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMarkdownRichInlineTest {
    private fun assertCopy(expected: String, source: String, format: MarkdownTimeFormat? = null) =
        assertEquals(
            source,
            expected,
            conversationMarkdownForCopy(source, "Image", timeFormat = format),
        )

    @Test
    fun copyUsesLineBreaksInProseAndSpacesInTableCells() {
        val source =
            "First<br>second<br/>third<BR />fourth.\n\n" +
                "| Name |\n| --- |\n| Top<br>Bottom |\n\n" +
                "Code: `<br>`\n\n```html\n<br>\n```"
        assertCopy(
            "First\nsecond\nthird\nfourth.\n\nName\nTop Bottom\n\nCode: <br>\n\n<br>",
            source,
        )
        assertCopy("\n", "<br />")
        assertCopy("Trailing\n", "Trailing<br>")
        assertCopy("One\ntwo\nthree", "One<br>\ntwo\n<br/>\nthree")
    }

    @Test
    fun leadingBreaksKeepFollowingMarkdownInCopyAndFind() {
        for (padding in listOf("", " ", "  ", "\t", " \t")) {
            val source = "<br>${padding}\n<BR />\r\nHello **world**"
            assertCopy("\n\nHello world", source)
            assertEquals(
                "\n\nHello world",
                conversationMarkdownFindPassages(source, false, emptyMap()).single().text,
            )
        }
        assertCopy("\n\nHello world", "<br>\\\nHello **world**")
        for ((markdown, expected) in
            listOf(
                "# Heading\n<br>\nHello **world**" to "\nHello world",
                "Intro\n\n<br>\nHello **world**" to "\nHello world",
                "- <br>\n  Hello **world**" to "\nHello world",
                "> <br>\n> Hello **world**" to "\nHello world",
            )) {
            assertEquals(
                markdown,
                expected,
                conversationMarkdownFindPassages(markdown, false, emptyMap()).last().text,
            )
        }
    }

    @Test
    fun lineBreakDoesNotAbsorbFencesOrChangeLiteralBlocks() {
        val code = conversationMarkdownCode("<br>\n```html\n<br>\n```", "1")
        assertEquals("html", code?.language)
        assertEquals("<br>", code?.text?.trimEnd())
        for ((source, visible) in
            listOf(
                "    <br>\n    **code**" to "<br>\n**code**",
                "\\<br>\n**example**" to "<br> example",
                "<br class=x>\n**literal**" to "<br class=x>\n**literal**",
                "<div>\n<br>\n**literal**\n</div>" to "<div>\n<br>\n**literal**\n</div>",
            )) {
            assertEquals(source, visible, conversationMarkdownForCopy(source, "Image"))
        }
    }

    @Test
    fun timeUsesTheSameLocalizedLabelInCopyAndFind() {
        val source =
            """At **<TIME data-label="datetime=wrong" DATETIME='2026-02-02T10:30:00+05:30'>scheduled</TIME>**."""
        val german = MarkdownTimeFormat(Locale.GERMANY, "Europe/Berlin", "EEEE dd.MM.yyyy HH:mm")
        val american = MarkdownTimeFormat(Locale.US, "America/Los_Angeles", "MMM d, yyyy h:mm a")

        assertCopy("At Montag 02.02.2026 06:00.", source, german)
        assertEquals(
            "At Feb 1, 2026 9:00 PM.",
            conversationMarkdownFindPassages(source, false, emptyMap(), timeFormat = american)
                .single()
                .text,
        )
    }

    @Test
    fun webTimeOffsetsAndFractionalSecondsProduceTheExpectedUtcInstant() {
        val format = MarkdownTimeFormat(Locale.US, "UTC", "yyyy-MM-dd'T'HH:mm:ss.SSS")
        for ((value, expected) in
            listOf(
                "2026-02-02T18:30:10Z" to "2026-02-02T18:30:10.000",
                "2026-02-02T18:30:10.123456789012+05:30" to "2026-02-02T13:00:10.123",
                "2026-02-02T00:01:02+23:59" to "2026-02-01T00:02:02.000",
                "2026-02-02T00:01:02-23:59" to "2026-02-03T00:00:02.000",
            )) {
            val source = """At <time datetime="$value">scheduled</time>."""
            assertCopy("At $expected.", source, format)
        }
    }

    @Test
    fun invalidTimeKeepsItsMarkdownLabelAndPreservesLiteralExamples() {
        val format = MarkdownTimeFormat(Locale.US, "UTC", "yyyy-MM-dd HH:mm")
        for (attributes in
            listOf(
                "",
                " ".repeat(10_000),
                """ datetime="2026-02-30T12:15:00Z"""",
                """ datetime="2026-02-02T12:15:00"""",
                """ datetime="2026-02-02T12:15Z"""",
                """ datetime="2026-02-02T12:15:00+0530"""",
                """ datetime="2026-02-02T12:15:00-05"""",
                """ datetime="2026-02-02T12:15:00+24:00"""",
                """ datetime="2026-02-02T12:15:00-02:60"""",
                """ datetime="2026-02-02T12:15:60Z"""",
                """ title=' datetime="2026-02-02T12:15:00Z"'""",
            )) {
            assertCopy("At fallback.", "At <time$attributes>**fallback**</time>.", format)
        }
        val tag = """<time datetime="2026-02-02T12:15:00Z">fallback</time>"""
        assertCopy("$tag and $tag", "`$tag` and \\$tag", format)
    }

    @Test
    fun malformedAndUnsafeTagsRemainLiteralWhileValidPairsCanNest() {
        val literal =
            "<b><i>crossed</b></i> <del>unclosed <b id=x>attributed</b> " +
                "<script>x</script> <OrganizationSwitcher> <a href=\"javascript:x\">link</a>"
        assertCopy("Nested x. $literal", "Nested <STRONG><em>x</em></STRONG>. $literal")
    }

    @Test
    fun deeplyNestedHtmlKeepsExcessTagsLiteralAndLeavesLaterPairsUsable() {
        val source = "Start " + "<b>".repeat(300) + "x" + "</b>".repeat(300) + " <em>after</em>"
        val firstBlock = parseHistoryMarkdownDocument(source).firstChild
        var node: Node? = firstBlock.firstChild.next
        var depth = 0
        while (node is SafeHtmlSpanNode) {
            depth++
            node = node.firstChild
        }
        assertEquals(100, depth)
        assertTrue(node is HtmlInline)
        assertTrue(conversationMarkdownForCopy(source, "Image").endsWith(" after"))
    }

    @Test
    fun swatchesMatchOnlyCompleteProseTokensAndLeaveCopyAndFindTextClean() {
        val prose = "#123456 foo#666666 #999999_ #1010101 前#FFffff and (#000000)."
        assertEquals(
            listOf("#123456", "#FFffff", "#000000"),
            findHexRgbColors(prose).map { it.value }.toList(),
        )
        assertTrue(isExactHexRgbColor("#aBcDeF"))
        val source = "$prose `#f0f0f0`"
        val expected = "$prose #f0f0f0"
        assertCopy(expected, source)
        assertEquals(
            expected,
            conversationMarkdownFindPassages(source, false, emptyMap()).single().text,
        )
    }

    @Test
    fun mailtoValidationKeepsRecipientsAndEncodedQuery() {
        val mail =
            "mailto:user%2Btag@example.com,other@example.org?subject=Release%20notes&body=First%0D%0ASecond"
        assertEquals(
            ConversationLink.Mail(mail),
            conversationLink(mail.replace("mailto:", "MAILTO:")),
        )
        for (invalid in
            listOf(
                "mailto:",
                "mailto:missing-domain@",
                "mailto://user@example.org",
                "mailto:user@example.org#fragment",
                "mailto:alice%0Abcc@example.org",
                "mailto:user@example.org?subject=%ZZ",
            )) {
            assertNull(invalid, conversationLink(invalid))
        }
        assertNull(conversationLink("www.example.org"))
    }

    @Test
    fun bareWwwPreservesRawTextAndUsesTheTrimmedHttpsTarget() {
        val source =
            "Site **WWW.example.org/release**; www.under_score.example.org, www.foo, and www.foo."
        val nodes =
            childrenOf(parseConversationMarkdownWithLinks(source))
                .filterIsInstance<BareConversationLink>()
                .toList()
        assertEquals(
            listOf("WWW.example.org/release", "www.under_score.example.org"),
            nodes.map { it.raw },
        )
        assertEquals(nodes.map { "https://${it.raw}" }, nodes.map { it.destination })
        assertCopy(
            "Site WWW.example.org/release; www.under_score.example.org, www.foo, and www.foo.",
            source,
        )
    }

    @Test
    fun bareWwwHonorsQuotedAttributesAndTokenBoundaries() {
        val source =
            """www.invalid_host.org, foo.www.example.org, user@www.example.org, [site](www.example.org) <img title="www.example.org"""
        assertTrue(
            childrenOf(parseConversationMarkdownWithLinks(source)).none {
                it is BareConversationLink
            },
        )
        val streaming =
            childrenOf(parseConversationMarkdownWithLinks("Visit www.example.org."))
                .filterIsInstance<BareConversationLink>()
                .single()
        assertEquals("www.example.org", streaming.raw)
        assertEquals(false, streaming.terminated)
    }

    @Test
    fun bareUrlsWaitAtIncompleteUnknownOrAttributedStyleTags() {
        val url = "https://example.org/path"
        for (suffix in listOf("<br", "<b", "<span>text</span>", "<b id=x>text</b>", "<2")) {
            val link =
                childrenOf(parseConversationMarkdownWithLinks("Open $url$suffix"))
                    .filterIsInstance<BareConversationLink>()
                    .single()
            assertEquals(suffix, url, link.destination)
            assertEquals(suffix, false, link.terminated)
        }
    }

    private fun childrenOf(parent: Node): Sequence<Node> = sequence {
        for (child in generateSequence(parent.firstChild) { it.next }) {
            yield(child)
            yieldAll(childrenOf(child))
        }
    }
}
