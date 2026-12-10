package ai.okou.android.chat

import java.util.Locale
import org.commonmark.node.HtmlInline
import org.commonmark.node.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationMarkdownRichInlineTest {
    @Test
    fun copyUsesLineBreaksInProseAndSpacesInTableCells() {
        val source =
            "First<br>second<br/>third<BR />fourth.\n\n" +
                "| Name |\n| --- |\n| Top<br>Bottom |\n\n" +
                "Code: `<br>`\n\n```html\n<br>\n```"
        assertEquals(
            "First\nsecond\nthird\nfourth.\n\nName\nTop Bottom\n\nCode: <br>\n\n<br>",
            conversationMarkdownForCopy(source, "Image"),
        )
        assertEquals("\n", conversationMarkdownForCopy("<br />", "Image"))
        assertEquals("Trailing\n", conversationMarkdownForCopy("Trailing<br>", "Image"))
        assertEquals(
            "One\ntwo\nthree",
            conversationMarkdownForCopy("One<br>\ntwo\n<br/>\nthree", "Image"),
        )
    }

    @Test
    fun timeUsesTheSameLocalizedLabelInCopyAndFind() {
        val source =
            """At **<TIME data-label="datetime=wrong" DATETIME='2026-02-02T10:30+05:30'>scheduled</TIME>**."""
        val german = MarkdownTimeFormat(Locale.GERMANY, "Europe/Berlin", "EEEE dd.MM.yyyy HH:mm")
        val american = MarkdownTimeFormat(Locale.US, "America/Los_Angeles", "MMM d, yyyy h:mm a")

        assertEquals(
            "At Montag 02.02.2026 06:00.",
            conversationMarkdownForCopy(source, "Image", timeFormat = german),
        )
        assertEquals(
            "At Feb 1, 2026 9:00 PM.",
            conversationMarkdownFindPassages(source, false, emptyMap(), timeFormat = american)
                .single()
                .text,
        )
    }

    @Test
    fun invalidTimeKeepsItsMarkdownLabelAndPreservesLiteralExamples() {
        val format = MarkdownTimeFormat(Locale.US, "UTC", "yyyy-MM-dd HH:mm")
        for (attributes in
            listOf(
                "",
                " ".repeat(10_000),
                """ datetime="2026-02-30T12:15Z"""",
                """ datetime="2026-02-02T12:15:00"""",
                """ datetime="2026-02-02T12:15+20:00"""",
                """ title=' datetime="2026-02-02T12:15Z"'""",
            )) {
            assertEquals(
                "At fallback.",
                conversationMarkdownForCopy(
                    "At <time$attributes>**fallback**</time>.",
                    "Image",
                    timeFormat = format,
                ),
            )
        }
        val tag = """<time datetime="2026-02-02T12:15Z">fallback</time>"""
        assertEquals(
            "$tag and $tag",
            conversationMarkdownForCopy("`$tag` and \\$tag", "Image", timeFormat = format),
        )
    }

    @Test
    fun malformedAndUnsafeTagsRemainLiteralWhileValidPairsCanNest() {
        val literal =
            "<b><i>crossed</b></i> <del>unclosed <b id=x>attributed</b> " +
                "<script>x</script> <OrganizationSwitcher> <a href=\"javascript:x\">link</a>"
        assertEquals(
            "Nested x. $literal",
            conversationMarkdownForCopy("Nested <STRONG><em>x</em></STRONG>. $literal", "Image"),
        )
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
        assertEquals(expected, conversationMarkdownForCopy(source, "Image"))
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
            "Site **WWW.example.org/release**; www.under_score.example.org, and www.invalid_host.org."
        val nodes =
            childrenOf(parseConversationMarkdownWithLinks(source))
                .filterIsInstance<BareConversationLink>()
                .toList()
        assertEquals(
            listOf("WWW.example.org/release", "www.under_score.example.org"),
            nodes.map { it.raw },
        )
        assertEquals(nodes.map { "https://${it.raw}" }, nodes.map { it.destination })
        assertEquals(
            "Site WWW.example.org/release; www.under_score.example.org, and www.invalid_host.org.",
            conversationMarkdownForCopy(source, "Image"),
        )
    }

    @Test
    fun bareWwwHonorsQuotedAttributesAndTokenBoundaries() {
        val source =
            """foo.www.example.org, user@www.example.org, [site](www.example.org) <img title="www.example.org"""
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

    private fun childrenOf(parent: Node): Sequence<Node> = sequence {
        for (child in generateSequence(parent.firstChild) { it.next }) {
            yield(child)
            yieldAll(childrenOf(child))
        }
    }
}
