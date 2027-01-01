package ai.okou.android.chat

import java.util.BitSet
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Node
import org.commonmark.node.SourceSpan
import org.commonmark.node.Text
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.block.MatchedBlockParser
import org.jsoup.nodes.Entities

internal class SummaryText(value: String) : Text(value)

internal class SummaryCode : CustomNode()

internal class SummaryLabel(val content: Node, val literal: String)

internal class SummaryHeader(val end: Int, val label: SummaryLabel? = null)

private val summaryStart = Regex("""<summary[ \t]*>""", RegexOption.IGNORE_CASE)
private val possibleBlockCode = Regex("""~~~|^ {4}|^ {0,3}\t""")
private val summaryPart = Regex("""<(/?)([A-Za-z]+)[ \t]*>|[^<\r\n]+|\r\n?|\n""")

// A backtick in a key or code label cannot open a Markdown span. Let CommonMark
// consume it normally when it closes a span that started outside the label.
private class LiteralBackticks : InlineContentParserFactory {
    val positions = BitSet()

    override fun getTriggerCharacters() = setOf('`')

    override fun create() = InlineContentParser { state ->
        val scanner = state.scanner()
        val start = scanner.position()
        scanner.matchMultiple('`')
        val run = scanner.getSource(start, scanner.position())
        if (positions[run.sourceSpans.first().inputIndex]) {
            ParsedInline.of(Text(run.content), scanner.position())
        } else {
            scanner.setPosition(start)
            ParsedInline.none()
        }
    }
}

// A code span can close after the apparent end of the title. Keep the full
// range for literal examples even if the title is rejected for another reason.
private fun DisclosureBoundaries.inspectTitleCode(
    start: Int,
    scanned: Int,
    end: Int,
    closed: Boolean,
    literals: LiteralBackticks?,
    nested: MatchedBlockParser?,
): Boolean {
    val summaryEnd = end - start
    val containers = nested?.markdownContainers().orEmpty()
    val document =
        parseDisclosureParagraph(
            titleParagraph(start, end, containers),
            literals,
            summaryEnd,
            containers,
        )
    var invalid = false
    var continuationLine = -1
    fun record(node: Node) {
        val spans = node.sourceSpans
        val first = spans.first()
        if (first.inputIndex >= summaryEnd && first.lineIndex != continuationLine) return
        if (node is Code) {
            // The literal reader consumes whole lines. A second span can start on
            // the line that finished the first.
            val last = spans.last()
            recordTitleCodeSpan(start, first, last)
            if (last.inputIndex + last.length > summaryEnd) continuationLine = last.lineIndex
            if ('<' !in node.literal) return
        }
        // The lookahead can rule out a quoted wrapper after a bad style.
        // Only code inside the parsed prefix can interrupt that prefix.
        if (nested != null || start + first.inputIndex >= scanned) return
        if (node !is Code || closed) recordTitleCodeLine(start, first)
        invalid = true
    }
    document.accept(
        object : AbstractVisitor() {
            override fun visit(node: Code) = record(node)

            override fun visit(node: FencedCodeBlock) = record(node)

            override fun visit(node: IndentedCodeBlock) = record(node)
        },
    )
    return invalid
}

// Read just the inert HTML allowed inside the button. A Markdown inline parser would also
// interpret links, footnotes and escapes in previously plain titles.
// Literal headers also need inline code ranges. CommonMark owns block boundaries
// inside the actual list or quote.
internal fun String.readSummary(
    line: SourceSpan,
    column: Int,
    boundaries: DisclosureBoundaries,
    nested: MatchedBlockParser?,
): SummaryHeader? {
    val start = summaryStart.matchAt(this, line.inputIndex + column) ?: return null
    val root = object : CustomNode() {}
    var parent: Node = root
    val tags = ArrayDeque<String>()
    val text = StringBuilder()
    var space: Text? = null
    // Attach a separator where it occurs so it cannot inherit the next code chip or mark.
    fun separate() {
        if (text.isNotEmpty() && space == null) {
            space = Text(" ").also { parent.appendChild(it) }
        }
    }

    var lineIndex = line.lineIndex
    var lineStart = line.inputIndex
    var literals: LiteralBackticks? = null
    var mayContainCode = false
    var closed = false
    var offset = start.range.last + 1
    while (offset < length) {
        val part = summaryPart.matchAt(this, offset) ?: break
        val from = offset
        offset = part.range.last + 1
        when (this[from]) {
            '<' -> {
                if (isEscaped(from)) break
                val name = part.groupValues[2].lowercase()
                if (part.groupValues[1] == "/") {
                    if (name == "summary" && tags.isEmpty()) {
                        closed = true
                        break
                    }
                    if (tags.removeLastOrNull() != name) break
                    parent = parent.parent
                } else {
                    if (tags.size >= MaxInlineNesting) break
                    val span =
                        if (name == "code") SummaryCode()
                        else SafeHtmlSpanNode(safeStyles[name] ?: break)
                    tags.addLast(name)
                    parent.appendChild(span)
                    parent = span
                }
            }
            '\r',
            '\n' -> {
                lineIndex++
                lineStart = offset
                separate()
            }
            else -> {
                val raw = part.value
                if ('`' in raw) {
                    mayContainCode = true
                    if ("code" in tags || "kbd" in tags) {
                        if (literals == null) literals = LiteralBackticks()
                        literals.positions.set(from - start.range.first, offset - start.range.first)
                    }
                } else if (nested == null && possibleBlockCode.containsMatchIn(raw)) {
                    mayContainCode = true
                }
                val trimmed = raw.trim()
                if (raw.first().isWhitespace()) separate()
                if (trimmed.isEmpty()) continue
                val position = from + raw.indexOf(trimmed)
                if (space != null) text.append(' ')
                space = null
                val span = SourceSpan.of(lineIndex, position - lineStart, position, trimmed.length)
                val decoded = Entities.unescape(trimmed.replace('\u0000', '\uFFFD'))
                parent.appendChild(SummaryText(decoded).apply { addSourceSpan(span) })
                root.addSourceSpan(span)
                text.append(decoded)
                if (raw.last().isWhitespace()) separate()
            }
        }
    }
    val from = start.range.first
    // A rejected style can precede a quoted wrapper. Check through the
    // first apparent boundary in the same CommonMark pass.
    val limit =
        if (closed || offset == length) offset
        else maxOf(offset, boundaries.nextWrapper(from)?.range?.first ?: offset)
    val inCode =
        (mayContainCode || (limit > offset && '`' in subSequence(offset, limit))) &&
            boundaries.inspectTitleCode(from, offset, limit, closed, literals, nested)
    if (!closed || inCode) return literalSummary(from, offset, inCode, boundaries)
    space?.unlink()
    return SummaryHeader(offset, SummaryLabel(root, text.toString()))
}

// Preserve invalid titles as literal text through their own end.
// Without a closer, let CommonMark own any code that interrupted the title.
private fun String.literalSummary(
    start: Int,
    scanned: Int,
    inCode: Boolean,
    boundaries: DisclosureBoundaries,
): SummaryHeader? {
    val tag =
        boundaries.nextWrapper(start) ?: return SummaryHeader(boundaries.paragraphEnd(scanned))
    if (!tag.value.equals("</summary", ignoreCase = true)) {
        if (inCode) return null
        return SummaryHeader(minOf(scanned, tag.range.first))
    }
    val end = summaryPart.matchAt(this, tag.range.first)?.range?.last ?: tag.range.last
    return SummaryHeader(end + 1)
}
