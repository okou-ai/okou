package ai.okou.android.chat

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.Document
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SourceSpan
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
    val index: Int,
    val opening: Boolean?,
    val label: Text?,
    val closes: Boolean,
    text: String,
) : HtmlBlock() {
    init {
        literal = text
    }

    // Only for balancing tags in literal examples. Keep these nodes out of the document.
    var literalInlines: Node? = null
}

private open class LiteralLineParser(private val node: HtmlBlock) : AbstractBlockParser() {
    override fun getBlock() = node

    override fun tryContinue(state: ParserState): BlockContinue? = BlockContinue.none()
}

// End the paragraph without consuming any of the new line. CommonMark tries block
// starts again inside a container. This one accepts no children and leaves no node.
private class ParagraphBoundary : AbstractBlockParser() {
    private val marker = object : CustomBlock() {}

    override fun getBlock() = marker

    override fun isContainer() = true

    override fun tryContinue(state: ParserState): BlockContinue? = BlockContinue.none()

    override fun closeBlock() = marker.unlink()
}

// One instance per document. Only CommonMark knows which lines can start blocks.
internal class DisclosureBlockFactory : BlockParserFactory {
    private val candidates = mutableSetOf<Int>()
    private val boundaries = mutableSetOf<Int>()
    private val unpairedBodies = mutableSetOf<Int>()
    private val pairedLines = mutableSetOf<Int>()
    private var replay = false

    fun confirm(line: Int) {
        pairedLines.add(line)
        unpairedBodies.remove(line)
    }

    // Apply all paragraph boundaries and restore rejected headers in a single pass.
    // Reuse the original pairs, since restoring a literal line can expose tags in code.
    fun prepareReparse(): Boolean {
        if (replay) return false
        replay = unpairedBodies.isNotEmpty() || boundaries.isNotEmpty()
        return replay
    }

    fun startBlockAt(line: Int) {
        if (line in candidates) boundaries.add(line)
    }

    override fun tryStart(state: ParserState, matchedBlockParser: MatchedBlockParser): BlockStart? {
        val start = state.nextNonSpaceIndex
        val line = state.line
        val span = checkNotNull(line.sourceSpan)
        val index = span.lineIndex
        val matched = matchedBlockParser.matchedBlockParser.block
        if (matched is Paragraph && matched.parent is Document) {
            if (index in boundaries) return BlockStart.of(ParagraphBoundary()).atIndex(state.index)
            candidates.add(index)
        }
        if (
            state.indent >= 4 ||
                line.content.getOrNull(start) != '<' ||
                !disclosureTag.matchesAt(line.content, start)
        )
            return BlockStart.none()
        // Isolate even unsupported wrappers. Their real tags still affect nesting, and
        // CommonMark's HTML block would otherwise take the following section with them.
        val literal = line.content.subSequence(start, line.content.length).trimEnd().toString()
        if (replay && index !in pairedLines) {
            val raw = HtmlBlock().apply { this.literal = literal }
            return BlockStart.of(LiteralLineParser(raw)).atIndex(start)
        }
        val opening = openingTag.matchAt(literal, 0)
        val afterOpening = opening?.value?.length ?: 0
        val summary = summaryTag.matchAt(literal, afterOpening)
        val label =
            summary?.groups?.get(1)?.let {
                val raw = it.value.trim()
                val offset = start + it.range.first + it.value.indexOf(raw)
                Text(Entities.unescape(raw)).apply {
                    span.subSpan(offset, offset + raw.length)?.let(::addSourceSpan)
                }
            }
        val bodyStart = afterOpening + (summary?.value?.length ?: 0)
        val closes = closingTag.matches(literal.subSequence(bodyStart, literal.length).trimStart())
        val node =
            DisclosureLine(index, opening?.let { it.groups[1] != null }, label, closes, literal)
        // Consume only the prefix on a fresh line. Inside a container or another
        // header, the example stays literal. CommonMark starts the body at its
        // original column and can continue the paragraph on subsequent lines.
        val hasTail = !closes && bodyStart < literal.length
        val startsBody = state.index == 0 && label != null && hasTail
        if (startsBody) unpairedBodies.add(index)
        return BlockStart.of(
                object : LiteralLineParser(node) {
                    override fun isContainer() = startsBody

                    override fun parseInlines(inlineParser: InlineParser) {
                        if (node.parent is Document && (startsBody || !hasTail)) return
                        val raw = line.substring(start, start + literal.length)
                        val inlines = object : CustomNode() {}
                        inlineParser.parse(SourceLines.of(raw), inlines)
                        node.literalInlines = inlines
                    }
                },
            )
            .atIndex(if (startsBody) start + bodyStart else start)
    }
}

// Keep body blocks as siblings. Find, Copy and the code reader address the same blocks
// whether or not the reader has expanded the summary.
internal fun Node.resolveDisclosures(source: String, factory: DisclosureBlockFactory) {
    val resolver = DisclosureResolver(source, factory)
    var child = firstChild
    while (child != null) {
        val block = child
        child = block.next
        resolver.accept(block)
    }
}

private class DisclosureResolver(
    private val source: String,
    private val factory: DisclosureBlockFactory,
) : AbstractVisitor() {
    private var depth = 0
    private var opener: DisclosureLine? = null
    private var header: DisclosureLine? = null
    private var bodySize = 0

    fun accept(line: Node) {
        if (line !is DisclosureLine) {
            if (depth > 0) {
                bodySize++
                line.accept(this)
            }
            return
        }

        line.literalInlines?.let {
            return it.accept(this)
        }
        if (line.opening != null) open(line)
        if (line.label != null) {
            if (header != null || (line !== opener && line.previous !== opener)) opener = null
            header = line
            bodySize = 0
        }
        if (line.closes && close()) replaceMarkers(line)
    }

    override fun visit(node: HtmlBlock) {
        if (node is DisclosureLine) node.literalInlines?.accept(this)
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
        if (end is HtmlInline && !end.finishBlock()) return
        val summary =
            MarkdownSummary(label, MarkdownDisclosure(checkNotNull(start.opening), bodySize))
        start.insertBefore(summary)
        start.consume()
        if (title !== start) title.consume()
        if (end is DisclosureLine && end !== title) end.consume()
    }

    private fun DisclosureLine.consume() {
        factory.confirm(index)
        unlink()
    }

    // Only a real inline tag at the end of a top-level text line can close the section.
    private fun HtmlInline.finishBlock(): Boolean {
        val block = parent
        if (block !is Paragraph && block !is Heading) return false
        if (block.parent !is Document) return false
        val end = sourceSpans.singleOrNull() ?: return false
        val spans = block.sourceSpans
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
        (previous as? BareConversationLink)?.terminate()
        val body = if (index == spans.lastIndex) block else splitBeforeCloser(spans.drop(index + 1))
        body.sourceSpans = spans.take(index) + line.subSpan(0, end.inputIndex - line.inputIndex)
        unlink()
        return true
    }

    // Plain continuation text keeps its paragraph or Setext heading. Where a
    // paragraph could have suppressed a block start (e.g. indented code or a link
    // definition), let CommonMark reconsider the line after the confirmed closer.
    private fun HtmlInline.splitBeforeCloser(following: List<SourceSpan>): Paragraph {
        factory.startBlockAt(following.first().lineIndex)
        val block = parent
        val body = Paragraph()
        block.insertBefore(body)
        while (block.firstChild !== this) body.appendChild(block.firstChild)
        block.sourceSpans = following
        return body
    }
}
