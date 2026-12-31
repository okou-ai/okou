package ai.okou.android.chat

import org.commonmark.node.Document
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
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
        """(?:($OpeningTag)\s*)?(?:$SummaryTag(?:(.*)$ClosingTag)?)?|$ClosingTag""",
        RegexOption.IGNORE_CASE,
    )

private val disclosureTag = Regex("""</?(?:details|summary)(?=[\s/>])""", RegexOption.IGNORE_CASE)
private val compactCloser = Regex(ClosingTag, RegexOption.IGNORE_CASE)

private fun Node.containsDisclosureTag(): Boolean =
    if (this is HtmlInline) disclosureTag.matchesAt(literal, 0)
    else generateSequence(firstChild) { it.next }.any { it.containsDisclosureTag() }

// Remain literal HTML until both ends and a label have been found at document level.
private class DisclosureLine(val opening: Boolean?, val label: Text?) : HtmlBlock() {
    val isCloser
        get() = opening == null && label == null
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
                val raw = it.value.trim()
                val offset = start + it.range.first + it.value.indexOf(raw)
                Text(Entities.unescape(raw)).apply {
                    line.sourceSpan?.subSpan(offset, offset + raw.length)?.let(::addSourceSpan)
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
                        if (node.parent !is Document) return
                        // Let CommonMark distinguish the closer from escaped text and code.
                        // Only the body contributes to the paragraph's source span.
                        val tail = line.substring(start + range.first, start + literal.length)
                        val paragraph = Paragraph()
                        node.appendChild(paragraph)
                        line.sourceSpan
                            ?.subSpan(start + range.first, start + range.last + 1)
                            ?.let(paragraph::addSourceSpan)
                        inlineParser.parse(SourceLines.of(tail), paragraph)
                    }
                },
            )
            .atIndex(start)
    }
}

// Keep body blocks as siblings. Find, Copy and the code reader address the same blocks
// whether or not the reader has expanded the summary.
internal fun Node.resolveDisclosures() {
    var depth = 0
    var opener: DisclosureLine? = null
    var header: DisclosureLine? = null
    var bodySize = 0
    var child = firstChild
    while (child != null) {
        val line = child
        child = line.next
        if (line !is DisclosureLine) {
            bodySize++
            continue
        }

        // A nested opener invalidates the whole group until its outer closer.
        if (line.opening != null) {
            depth++
            opener = if (depth == 1) line else null
            header = null
        }
        if (line.label != null) {
            if (header != null || (line !== opener && line.previous !== opener)) opener = null
            header = line
            bodySize = 0
        }

        // Literal examples must not contribute images or footnotes to the reply.
        val compact = line.firstChild as? Paragraph
        compact?.unlink()
        if (!line.isCloser && compact == null) continue
        if (depth == 0) continue
        depth--
        val start = opener ?: continue
        val title = header ?: continue
        val label = title.label?.takeIf { it.literal.isNotBlank() } ?: continue
        if (compact != null) {
            val closer = compact.lastChild as? HtmlInline ?: continue
            if (!compactCloser.matches(closer.literal)) continue
            closer.unlink()
            if (compact.containsDisclosureTag()) continue
            (compact.lastChild as? BareConversationLink)?.terminate()
        }
        val disclosure =
            MarkdownDisclosure(checkNotNull(start.opening), if (compact == null) bodySize else 1)
        val summary = MarkdownSummary(label, disclosure)
        start.insertBefore(summary)
        if (compact != null) summary.insertAfter(compact)
        start.unlink()
        if (title !== start) title.unlink()
        if (line !== title) line.unlink()
    }
}
