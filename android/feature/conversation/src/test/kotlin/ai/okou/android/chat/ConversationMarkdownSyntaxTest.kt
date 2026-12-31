package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.okouColors
import android.util.AndroidRuntimeException
import android.webkit.WebView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

internal class ConversationMarkdownSyntaxTest : ContentComposeFixture() {
    private val verification =
        "Build complete.\n\n<details>\n<summary>Verification details</summary>\n\n" +
            "SHA-256: `abc123`\n\nBuild ID: `example`\n\n</details>\nKeep this line visible."

    @Test
    fun disclosuresToggleIndependentlyAndKeepTheirStateAcrossScrolling() {
        renderMarkdown(
            verification + "\n<details open><summary>Notes</summary>Ready</details>",
            "reply",
            wrapper = { content ->
                LazyColumn {
                    item(key = "reply") { content() }
                    items(30) { Spacer(Modifier.height(80.dp)) }
                }
            },
        )
        val summary = text("Verification details")
        summary.assertHasClickAction().assert(hasStateDescription("Collapsed"))
        text("Notes").assert(hasStateDescription("Expanded"))
        assertDisplayed("Build complete.", "Keep this line visible.", "Ready")
        assertMissing("SHA-256: abc123", "Build ID: example")
        summary.performClick()
        assertDisplayed("SHA-256: abc123", "Build ID: example", "Ready")
        val value = text("SHA-256: abc123").annotatedText()
        val code =
            value.getStringAnnotations(ConversationInlineCodeAnnotation, 0, value.length).single()
        assertEquals("abc123", value.text.substring(code.start, code.end))
        text("Notes").performClick()
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(30)
        list.performScrollToIndex(0)
        summary.assert(hasStateDescription("Expanded"))
        assertDisplayed("Build ID: example", "Keep this line visible.")
        assertMissing("Ready")
        summary.performClick()
        assertDisplayedWithout("Keep this line visible.", "Build ID: example")
    }

    @Test
    fun findingAStyledSummaryKeepsOneCollapsedButton() {
        val source =
            "<details>\n<summary>\n<strong><mark>Build</mark></strong>\n" +
                "<code>app.apk</code>\n</summary>\nReady\n</details>\nAfter"
        val target = ConversationFindTarget("reply", "0")
        renderMarkdown(
            source,
            "reply",
            links = recordingLinks(),
            highlight = ConversationFindHighlight(target, reveal = { target.finishPositioning() }),
        )
        val button = text("Build app.apk")
        button.assertHasClickAction().assert(hasStateDescription("Collapsed"))
        val label = button.annotatedText()
        val mark = label.spanStyles.single { it.item.background != Color.Unspecified }
        assertEquals("Build", label.text.substring(mark.start, mark.end))
        assertTrue(label.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
        val code =
            label.getStringAnnotations(ConversationInlineCodeAnnotation, 0, label.length).single()
        assertEquals("app.apk", label.text.substring(code.start, code.end))
        assertTrue(label.getLinkAnnotations(0, label.length).isEmpty())
        assertDisplayedWithout("After", "Ready")
        button.performClick()
        assertDisplayed("Ready", "After")
    }

    @Test
    fun openingAFindResultRevealsTheMatchedParagraphAndStillAllowsClosing() {
        val match =
            conversationMarkdownFindPassages(verification, false, emptyMap()).single {
                it.text.contains("abc123")
            }
        val target = ConversationFindTarget("reply", match.block.toString())
        val highlight = ConversationFindHighlight(target, reveal = { target.finishPositioning() })
        renderMarkdown(verification, "reply", highlight = highlight)
        tag("conversation_find_hit").assertTextEquals("SHA-256: abc123")
        text("Verification details").assert(hasStateDescription("Expanded")).performClick()
        assertDisplayedWithout("Keep this line visible.", "SHA-256: abc123")
    }

    @Test
    fun returningToARepeatedFootnoteOpensOnlyTheSectionWithThatReference() {
        val source =
            "<details><summary>First</summary>One[^a]</details>\n" +
                "<details>\n<summary>Second</summary>\n\n> Also[^a]\n\n</details>\n\n[^a]: Detail"
        renderMarkdown(source, "reply", links = recordingLinks())
        assertMissing("One[1]", "Also[1]")
        text("Back to reference 2").performClick()
        assertDisplayedWithout("Also[1]", "One[1]")
        text("Second").performClick()
        assertMissing("Also[1]")
        text("Back to reference 1").performClick()
        assertDisplayedWithout("One[1]", "Also[1]")
    }

    @Test
    fun copyingAndFindingAClosedSectionIncludeItsBodyWithoutTheTags() {
        val visible =
            listOf(
                "Build complete.",
                "Verification details",
                "SHA-256: abc123",
                "Build ID: example",
                "Keep this line visible.",
            )
        assertEquals(
            visible.joinToString("\n\n"),
            conversationMarkdownForCopy(verification, "Image"),
        )
        assertEquals(
            visible,
            conversationMarkdownFindPassages(verification, false, emptyMap()).map { it.text },
        )
        val offset = verification.indexOf("example")
        val excerpt = workspaceSearchMarkdownExcerpt(verification, listOf(offset until offset + 7))
        assertEquals("Build ID: example", excerpt.text)
        assertEquals(listOf(10..16), excerpt.ranges)
    }

    @Test
    fun markedLinkKeepsItsEmphasisAndFollowsTheThemeDuringFind() {
        val source = "Ship by <mark>**[Friday](https://example.org)**</mark>."
        var dark by mutableStateOf(false)
        renderMarkdown(
            source,
            "reply",
            links = recordingLinks(),
            highlight = ConversationFindHighlight(ConversationFindTarget("reply", "0"), null),
            wrapper = { content -> OkouTheme(dark = dark, content = content) },
        )

        fun checkMark() {
            val colors = okouColors(dark).scheme
            val reply =
                tag("conversation_find_hit").assertTextEquals("Ship by Friday.").annotatedText()
            val mark = reply.spanStyles.single { it.item.background != Color.Unspecified }
            assertEquals("Friday", reply.text.substring(mark.start, mark.end))
            assertEquals(colors.tertiaryContainer, mark.item.background)
            assertNotEquals(colors.secondaryContainer, mark.item.background)
            assertEquals(Color.Unspecified, mark.item.color)
            assertTrue(reply.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
            assertEquals(1, reply.getLinkAnnotations(mark.start, mark.end).size)
        }

        checkMark()
        compose.runOnIdle { dark = true }
        checkMark()
    }

    @Test
    fun tableUnderlinesAndStrikesCombineOnlyInsideTheirRanges() {
        renderMarkdown(
            "| Target |\n| --- |\n| <del>Monday</del> <ins>Tuesday</ins> |\n" +
                "| <u>Before ~~during~~ after</u> |",
            "edits",
        )
        fun decorations(label: String) =
            text(label).annotatedText().spanStyles.mapNotNull { span ->
                span.item.textDecoration?.let { label.substring(span.start, span.end) to it }
            }

        val underline = TextDecoration.Underline
        val strike = TextDecoration.LineThrough
        assertEquals(
            listOf("Monday" to strike, "Tuesday" to underline),
            decorations("Monday Tuesday"),
        )
        val phrase = "Before during after"
        assertEquals(
            listOf(phrase to underline, "during" to (underline + strike)),
            decorations(phrase),
        )
    }

    @Test
    fun aCompactCloserTerminatesTheStreamingAddressAndStaysOutOfCopy() {
        val url = "https://example.com/check"
        val source = "<details open><summary>Check</summary>$url</details>\nNext"
        renderMarkdown(source, "reply", links = recordingLinks(), requireUrlTerminator = true)
        val address = text(url).annotatedText()
        assertEquals(1, address.getLinkAnnotations(0, address.length).size)
        assertEquals("Check\n\n$url\n\nNext", conversationMarkdownForCopy(source, "Image"))
    }

    @Test
    fun streamingClosedStrikethroughBareUrlPromotesImmediatelyWhileOpenTailWaits() {
        val source = "~~https://example.com/done~~\n\n~~https://example.com/pending"
        val links = recordingLinks()
        renderMarkdown(source, "strike-stream", links = links, requireUrlTerminator = true)
        val closed = text("https://example.com/done").annotatedText()
        assertEquals(1, closed.getLinkAnnotations(0, closed.length).size)
        val pending = text("~~https://example.com/pending").annotatedText()
        assertTrue(pending.getLinkAnnotations(0, pending.length).isEmpty())
    }

    @Test
    fun thematicBreakRendersMaterialHorizontalDividerAndReadableCopy() {
        val source = "Above\n\n---\n\nMiddle\n\n***\n\nBelow"
        renderMarkdown(source, "dividers")
        compose.onAllNodes(hasTestTag("conversation_markdown_divider")).assertCountEquals(2)
        compose.onAllNodes(hasText("────────", substring = true)).assertCountEquals(0)
        for (label in listOf("Above", "Middle", "Below")) text(label).assertIsDisplayed()
        assertTrue(conversationMarkdownForCopy(source, imageLabel = "Image").contains("────────"))
        val passages =
            conversationMarkdownFindPassages(source, artifactCards = false, imageNames = emptyMap())
        assertTrue(passages.none { it.text.contains("────────") })
    }

    private fun renderMarkdown(
        source: String,
        id: String,
        dark: Boolean = false,
        links: ConversationLinkActions? = null,
        requireUrlTerminator: Boolean = false,
        code: ConversationCodeBody? = null,
        highlight: ConversationFindHighlight? = null,
        wrapper: @Composable (@Composable () -> Unit) -> Unit = { it() },
    ) =
        compose.setOkouContent(dark) {
            wrapper {
                HistoryMarkdown(
                    source = source,
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = id,
                    artifactTurnKey = id,
                    highlight = highlight,
                    links = links,
                    code = code,
                    requireUrlTerminator = requireUrlTerminator,
                )
            }
        }

    private fun recordingLinks(opened: MutableList<ConversationLink> = mutableListOf()) =
        testLinkActions { link, _ ->
            opened += link
        }

    private fun SemanticsNodeInteraction.annotatedText(): AnnotatedString =
        fetchSemanticsNode().config[SemanticsProperties.Text].single()
}

@Implements(WebView::class)
class MissingWebViewProvider {
    companion object {
        @JvmStatic
        @Implementation
        fun getWebViewClassLoader(): ClassLoader = throw AndroidRuntimeException("Missing provider")
    }
}
