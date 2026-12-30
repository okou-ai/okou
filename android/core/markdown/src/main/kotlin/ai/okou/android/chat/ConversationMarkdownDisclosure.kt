package ai.okou.android.chat

import org.commonmark.node.Document
import org.commonmark.node.HtmlBlock
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.Text
import org.commonmark.parser.InlineParser
import org.commonmark.parser.SourceLines
import org.commonmark.parser.block.AbstractBlockParser
import org.commonmark.parser.block.BlockContinue
import org.commonmark.parser.block.BlockParserFactory
import org.commonmark.parser.block.BlockStart
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.parser.block.ParserState
import org.jsoup.nodes.Entities

data class MarkdownDisclosure(val initiallyOpen: Boolean, val bodySize: Int)

internal class MarkdownSummary(val label: Text, val disclosure: MarkdownDisclosure) : Paragraph() {
    init {
        sourceSpans = label.sourceSpans
        appendChild(label)
    }
}

private const val OpeningTag = """<details(?:\s+(open)(?:\s*=\s*(?:"[^"]*"|'[^']*'|open))?)?\s*>"""
private const val SummaryTag = """<summary\s*>([^<]+)</summary\s*>"""
private const val ClosingTag = """</details\s*>"""

// A header may share a line with the opener, or with a whole single-line section.
private val disclosureLine =
    Regex(
        """(?:($OpeningTag)\s*)?(?:$SummaryTag(?:([^<]*)$ClosingTag)?)?|$ClosingTag""",
        RegexOption.IGNORE_CASE,
    )

// Remain literal HTML until both ends and a label have been found at document level.
private class DisclosureLine(val opening: Boolean?, val label: Text?) : HtmlBlock() {
    val isCloser
        get() = opening == null && label == null

    val isBareOpener
        get() = opening != null && label == null
}

// CommonMark's built-in HTML block would eat everything up to the next blank line.
// Recognize one boundary at a time so fenced code, lists and paragraphs keep their own parsers.
internal object DisclosureBlockFactory : BlockParserFactory {
    override fun tryStart(state: ParserState, matchedBlockParser: MatchedBlockParser): BlockStart? {
        val start = state.nextNonSpaceIndex
        val line = state.line
        if (state.indent >= 4 || line.content.getOrNull(start) != '<') return BlockStart.none()
        val literal = line.content.subSequence(start, line.content.length).trimEnd().toString()
        val groups = disclosureLine.matchEntire(literal)?.groups ?: return BlockStart.none()
        val opening = groups[1]?.let { groups[2] != null }
        val label =
            groups[3]?.let {
                Text(Entities.unescape(it.value.trim())).apply {
                    line.sourceSpan
                        ?.subSpan(start + it.range.first, start + it.range.last + 1)
                        ?.let(::addSourceSpan)
                }
            }
        val node = DisclosureLine(opening, label).also { it.literal = literal }
        return BlockStart.of(
                object : AbstractBlockParser() {
                    override fun getBlock() = node

                    override fun tryContinue(state: ParserState): BlockContinue? =
                        BlockContinue.none()

                    override fun parseInlines(inlineParser: InlineParser) {
                        val range = groups[4]?.range ?: return
                        // An unmatched summary is literal HTML. Its text cannot introduce a note.
                        if (node.parent !is Document || label?.literal.isNullOrBlank()) return
                        if (
                            opening == null &&
                                (node.previous as? DisclosureLine)?.isBareOpener != true
                        )
                            return
                        val body = line.substring(start + range.first, start + range.last + 1)
                        // Keep the paragraph in the tree for CJK emphasis and footnote processing.
                        val paragraph = Paragraph()
                        node.appendChild(paragraph)
                        body.sourceSpan?.let(paragraph::addSourceSpan)
                        inlineParser.parse(SourceLines.of(body), paragraph)
                    }
                },
            )
            .atIndex(start)
    }
}

// Keep body blocks as siblings. Find, Copy and the code reader address the same blocks
// whether or not the reader has expanded the summary.
internal fun Node.resolveDisclosures() {
    var child = firstChild
    while (child != null) {
        val start = child
        child = start.next
        if (start !is DisclosureLine || start.opening == null) continue
        val header = if (start.isBareOpener) child as? DisclosureLine ?: continue else start
        val label = header.label?.takeIf { it.literal.isNotBlank() } ?: continue
        if (header !== start && header.opening != null) continue

        val compact = header.firstChild as? Paragraph
        var bodySize = 0
        if (compact == null) {
            // Only a standalone closer can end this section. Leave nested or duplicate
            // headers literal instead of collapsing unrelated blocks.
            child = header.next
            while (child != null && child !is DisclosureLine) {
                bodySize++
                child = child.next
            }
            val end = child ?: break
            child = end.next
            if (!end.isCloser) continue
            end.unlink()
        } else {
            bodySize = 1
            child = header.next
        }
        val summary = MarkdownSummary(label, MarkdownDisclosure(start.opening, bodySize))
        start.insertBefore(summary)
        if (compact != null) summary.insertAfter(compact)
        start.unlink()
        if (header !== start) header.unlink()
    }
}
