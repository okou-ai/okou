package ai.okou.android.chat

import ai.okou.android.chat.MarkdownBlock as Block
import org.junit.Assert.*
import org.junit.Test

class MarkdownFootnotesTest {
    @Test
    fun nestedIndentedCodeRetainsOnlyTheContentIndentAndOriginalLineEndings() {
        val source =
            "Read[^n]\r\n\r\n10. [^n]: Example\r\n\r\n" + "\t\t\t  hello\r\n\t\t\tworld\r\n\r\nDone"
        val start = source.indexOf("world")
        val path = parseSearchMarkdown(source).workspaceSearchReadingBlock(start until start + 5)
        val code = conversationMarkdownCode(source, checkNotNull(path).first)
        assertEquals("  hello\r\nworld\r\n", code?.text)
    }

    @Test
    fun incompleteNoteCannotUseTheFollowingDisplayFormulaAsItsCloser() {
        val source = "Read[^a]\n\n[^a]: $$\n    partial\n\nBody once\n\n$$\ny = 2\n$$"
        val passages = markdownBlocks(source).markdownFindPassages().map { it.text }
        assertEquals(listOf("Read[1]", "Body once", "$$\ny = 2\n$$", "", "$$ partial"), passages)
    }

    @Test
    fun searchExcerptShowsTheReferenceButHighlightsOnlyVisibleSourceText() {
        val source = "营收[^预估]预估值\n\n[^预估]: 仅供参考"
        val ranges = Regex("预估").findAll(source).map { it.range }.toList()

        val excerpt = workspaceSearchMarkdownExcerpt(source, ranges)

        assertEquals("营收[1]预估值", excerpt.text)
        assertEquals(listOf(5..6), excerpt.ranges)
        assertEquals(ranges[1], excerpt.sourceRange)
    }

    @Test
    fun definitionsWithoutReadableBlocksKeepTheirMarkersLiteral() {
        val source =
            "Read[^a] and [^b] with [the link][site]\n\n" +
                "[^a]: > [^inner]: Nested\n\n[^b]: [site]: https://example.org"
        val body = markdownBlocks(source, interactiveLinks = true).single() as Block.Paragraph
        assertEquals("Read[^a] and [^b] with the link", body.text.text)
        assertEquals("https://example.org", body.text.inlineLinks("body").single().range.item)
    }

    @Test
    fun followsReferencesInsideNotesOnceEvenForACycle() {
        val source = "Read[^a]\n\n[^a]: See [^b].\n[^b]: Also [^a]."
        val notes = markdownBlocks(source).last() as Block.ListItems
        assertEquals(listOf(2, 1), notes.items.map { it.footnote?.references })
        assertEquals("See [2]. Also [1].", listOf(notes).markdownFindPassages().single().text)
    }
}
