package ai.okou.android.chat

import org.commonmark.node.AbstractVisitor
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

private val disclosureTag = Regex("""</?(?:details|summary)(?=[\s/>])""", RegexOption.IGNORE_CASE)
private val openingTag =
    Regex(
        """<details(?:\s+(open)(?:\s*=\s*(?:"[^"]*"|'[^']*'|open))?)?\s*>\s*""",
        RegexOption.IGNORE_CASE,
    )
private val summaryTag = Regex("""<summary\s*>([^<]+)</summary\s*>""", RegexOption.IGNORE_CASE)
private val closingTag = Regex("""</details\s*>""", RegexOption.IGNORE_CASE)

// Remain literal HTML until both ends and a label have been found at document level.
private class DisclosureLine(
    val opening: Boolean?,
    val label: Text?,
    val closes: Boolean,
    text: String,
) : HtmlBlock() {
    init {
        literal = text
    }

    // Tags inside containers affect pairing, but their inline content stays out of Copy and notes.
    var nestedInlines: Paragraph? = null
}

// Leave fenced code, lists and the rest of the body to their normal block parsers.
internal object DisclosureBlockFactory : BlockParserFactory {
    override fun tryStart(state: ParserState, matchedBlockParser: MatchedBlockParser): BlockStart? {
        val start = state.nextNonSpaceIndex
        val line = state.line
        if (
            state.indent >= 4 ||
                line.content.getOrNull(start) != '<' ||
                !disclosureTag.matchesAt(line.content, start)
        )
            return BlockStart.none()
        // Isolate even unsupported wrappers. Their real tags still affect nesting, and
        // CommonMark's HTML block would otherwise take the following section with them.
        val literal = line.content.subSequence(start, line.content.length).trimEnd().toString()
        val opening = openingTag.matchAt(literal, 0)
        val afterOpening = opening?.value?.length ?: 0
        val summary = summaryTag.matchAt(literal, afterOpening)
        val label =
            summary?.groups?.get(1)?.let {
                val raw = it.value.trim()
                val offset = start + it.range.first + it.value.indexOf(raw)
                Text(Entities.unescape(raw)).apply {
                    line.sourceSpan?.subSpan(offset, offset + raw.length)?.let(::addSourceSpan)
                }
            }
        val bodyStart = afterOpening + (summary?.value?.length ?: 0)
        val closes = closingTag.matches(literal.subSequence(bodyStart, literal.length).trimStart())
        val node = DisclosureLine(opening?.let { it.groups[1] != null }, label, closes, literal)
        return BlockStart.of(
                object : AbstractBlockParser() {
                    override fun getBlock() = node

                    override fun tryContinue(state: ParserState): BlockContinue? =
                        BlockContinue.none()

                    override fun parseInlines(inlineParser: InlineParser) {
                        val topLevel = node.parent is Document
                        if (topLevel && (closes || bodyStart == literal.length)) return
                        val offset = if (topLevel) bodyStart else 0
                        val tail = line.substring(start + offset, start + literal.length)
                        val body = Paragraph()
                        inlineParser.parse(SourceLines.of(tail), body)
                        if (topLevel) {
                            tail.sourceSpan?.let(body::addSourceSpan)
                            node.appendChild(body)
                        } else node.nestedInlines = body
                    }
                },
            )
            .atIndex(start)
    }
}

// Keep body blocks as siblings. Find, Copy and the code reader address the same blocks
// whether or not the reader has expanded the summary.
internal fun Node.resolveDisclosures(source: String) {
    val resolver = DisclosureResolver(source)
    var child = firstChild
    while (child != null) {
        val block = child
        child = block.next
        resolver.accept(block)
    }
}

private class DisclosureResolver(private val source: String) : AbstractVisitor() {
    private var depth = 0
    private var opener: DisclosureLine? = null
    private var header: DisclosureLine? = null
    private var firstParagraph: Paragraph? = null
    private var bodySize = 0

    fun accept(line: Node) {
        if (line !is DisclosureLine) {
            if (depth > 0) readBodyBlock(line)
            return
        }

        // Detach provisional content so literal examples cannot contribute images or notes.
        val body = line.firstChild as? Paragraph
        body?.unlink()
        if (line.opening != null) open(line)
        if (line.label != null) {
            if (header != null || (line !== opener && line.previous !== opener)) opener = null
            header = line
            firstParagraph = body
            bodySize = 0
        } else if (body != null) opener = null
        if (body != null) readBodyBlock(body)
        if (line.closes && close()) replaceMarkers(line)
    }

    private fun readBodyBlock(block: Node) {
        bodySize++
        block.accept(this)
    }

    override fun visit(node: HtmlBlock) {
        if (node is DisclosureLine) node.nestedInlines?.accept(this)
    }

    // Tags inside the body make it ambiguous. Balance them so a later sibling
    // cannot fold until the real outer closer has been reached.
    override fun visit(node: HtmlInline) {
        val tag = disclosureTag.matchAt(node.literal, 0)?.value ?: return
        when {
            tag.equals("<details", ignoreCase = true) -> open(null)
            tag.equals("</details", ignoreCase = true) && close() -> replaceMarkers(node)
        }
        opener = null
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

    private fun replaceMarkers(end: Node) {
        val start = opener ?: return
        val title = header ?: return
        val label = title.label?.takeIf { it.literal.isNotBlank() } ?: return
        if (end is HtmlInline && !end.finishParagraph()) return
        val summary =
            MarkdownSummary(label, MarkdownDisclosure(checkNotNull(start.opening), bodySize))
        start.insertBefore(summary)
        firstParagraph?.let(summary::insertAfter)
        start.unlink()
        if (title !== start) title.unlink()
        if (end is DisclosureLine && end !== title) end.unlink()
    }

    // CommonMark can keep the next line in the same paragraph as the closer.
    // Only a real inline tag at the end of a source line separates the two.
    private fun HtmlInline.finishParagraph(): Boolean {
        val body = parent as? Paragraph ?: return false
        if (body !== firstParagraph && body.parent !is Document) return false
        val end = sourceSpans.singleOrNull() ?: return false
        val spans = body.sourceSpans
        val index = spans.indexOfFirst { it.lineIndex == end.lineIndex }
        val line = spans[index]
        if (
            source
                .subSequence(end.inputIndex + end.length, line.inputIndex + line.length)
                .isNotBlank()
        )
            return false
        // Drop trailing spaces and the Markdown line break, which has no source span.
        while (
            next != null &&
                (next.sourceSpans.firstOrNull()?.lineIndex ?: end.lineIndex) == end.lineIndex
        ) next.unlink()
        if (next != null) {
            val after = Paragraph()
            after.sourceSpans = spans.drop(index + 1)
            body.insertAfter(after)
            while (next != null) after.appendChild(next)
        }
        body.sourceSpans = spans.take(index) + line.subSpan(0, end.inputIndex - line.inputIndex)
        (previous as? BareConversationLink)?.terminate()
        unlink()
        return true
    }
}
