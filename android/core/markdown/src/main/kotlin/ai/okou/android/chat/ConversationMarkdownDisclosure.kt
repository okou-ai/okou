package ai.okou.android.chat

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Document
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.Text
import org.commonmark.parser.InlineParser
import org.commonmark.parser.SourceLine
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
        """(?:($OpeningTag)\s*)?(?:$SummaryTag(.*$ClosingTag)?)?|$ClosingTag""",
        RegexOption.IGNORE_CASE,
    )

private val disclosureTag = Regex("""</?(?:details|summary)(?=[\s/>])""", RegexOption.IGNORE_CASE)
private val inlineCloser = Regex(ClosingTag, RegexOption.IGNORE_CASE)

// Remain literal HTML until both ends and a label have been found at document level.
private class DisclosureLine(val opening: Boolean?, val label: Text?) : HtmlBlock() {
    var closes = opening == null && label == null
        private set

    fun parseBody(parser: InlineParser, tail: SourceLine) {
        val body = Paragraph()
        parser.parse(SourceLines.of(tail), body)
        // A suffix inside an escape, code or another HTML token cannot close the section.
        val end = body.lastChild as? HtmlInline
        if (end != null && inlineCloser.matches(end.literal)) {
            closes = true
            val length = tail.content.length - end.literal.length
            if (tail.content.indexOfFirst { !it.isWhitespace() } == length) return
            tail.sourceSpan?.subSpan(0, length)?.let(body::addSourceSpan)
            end.unlink()
            (body.lastChild as? BareConversationLink)?.terminate()
        }
        // Keep inline formatting and any nested tags available until the group is resolved.
        appendChild(body)
    }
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
                        val tail = line.substring(start + range.first, start + literal.length)
                        node.parseBody(inlineParser, tail)
                    }
                },
            )
            .atIndex(start)
    }
}

// Keep body blocks as siblings. Find, Copy and the code reader address the same blocks
// whether or not the reader has expanded the summary.
internal fun Node.resolveDisclosures() {
    val resolver = DisclosureResolver()
    var child = firstChild
    while (child != null) {
        val block = child
        child = block.next
        resolver.accept(block)
    }
}

private class DisclosureResolver : AbstractVisitor() {
    private var depth = 0
    private var opener: DisclosureLine? = null
    private var header: DisclosureLine? = null
    private var bodySize = 0

    fun accept(line: Node) {
        if (line !is DisclosureLine) {
            readBodyBlock(line)
            return
        }

        if (line.opening != null) open(line)
        if (line.label != null) {
            if (header != null || (line !== opener && line.previous !== opener)) opener = null
            header = line
            bodySize = 0
        }

        // Literal examples must not contribute images or footnotes to the reply.
        val body = line.firstChild
        if (body != null) {
            body.unlink()
            readBodyBlock(body)
            if (!line.closes) opener = null
        }
        if (line.closes && close()) replaceMarkers(line, body)
    }

    private fun readBodyBlock(block: Node) {
        if (depth == 0) return
        bodySize++
        if (block is Paragraph) block.accept(this)
    }

    // Tags inside the body make it ambiguous. Balance them so a later sibling
    // cannot fold until the real outer closer has been reached.
    override fun visit(node: HtmlInline) {
        val tag = disclosureTag.matchAt(node.literal, 0)?.value ?: return
        opener = null
        when {
            tag.equals("<details", ignoreCase = true) -> open(null)
            tag.equals("</details", ignoreCase = true) -> close()
        }
    }

    private fun open(line: DisclosureLine?) {
        depth++
        opener = if (depth == 1) line else null
        header = null
    }

    private fun close(): Boolean {
        if (depth == 0) return false
        depth--
        return depth == 0
    }

    private fun replaceMarkers(line: DisclosureLine, body: Node?) {
        val start = opener ?: return
        val title = header ?: return
        val label = title.label?.takeIf { it.literal.isNotBlank() } ?: return
        val summary =
            MarkdownSummary(label, MarkdownDisclosure(checkNotNull(start.opening), bodySize))
        start.insertBefore(summary)
        if (body != null) summary.insertAfter(body)
        start.unlink()
        if (title !== start) title.unlink()
        if (line !== title) line.unlink()
    }
}
