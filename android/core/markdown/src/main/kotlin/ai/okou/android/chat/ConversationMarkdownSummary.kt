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
import org.commonmark.text.Characters
import org.jsoup.nodes.Entities

internal class SummaryText(value: String) : Text(value)

internal class SummaryCode : CustomNode()

internal class SummaryLabel(val content: Node, val literal: String, val end: Int)

private val summaryStart = Regex("""<summary[ \t]*>""", RegexOption.IGNORE_CASE)
private val possibleCode = Regex("""`|~~~|^ {4}|^ {0,3}\t""")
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

// A code span can close after the apparent end of the title. For a rejected
// prefix, finish just the current line since a backtick can invalidate a fence.
private fun String.recordTitleCode(
    start: Int,
    end: Int,
    closed: Boolean,
    literals: LiteralBackticks?,
    boundaries: DisclosureBoundaries,
): Boolean {
    val limit =
        if (closed) disclosureTag.find(this, end)?.range?.first ?: length
        else Characters.findLineBreak(this, end).let { if (it < 0) length else it }
    val summaryEnd = end - start
    val document = parseDisclosureParagraph(substring(start, limit), literals, summaryEnd)
    var inlineMarkup = false
    var hasBlock = false
    fun recordBlock(node: Node) {
        val span = node.sourceSpans.first()
        if (span.inputIndex >= summaryEnd) return
        boundaries.recordTitleCodeBlock(start, span)
        hasBlock = true
    }
    document.accept(
        object : AbstractVisitor() {
            override fun visit(node: Code) {
                if (!closed || '<' !in node.literal) return
                if (node.sourceSpans.first().inputIndex < summaryEnd) inlineMarkup = true
            }

            override fun visit(node: FencedCodeBlock) = recordBlock(node)

            override fun visit(node: IndentedCodeBlock) = recordBlock(node)
        },
    )
    // An inline span needs the original paragraph context, including its indentation.
    if (inlineMarkup && !hasBlock) boundaries.keepTitleInline(start, end)
    return inlineMarkup || hasBlock
}

// Read just the inert HTML allowed inside the button. A Markdown inline parser would also
// interpret links, footnotes and escapes in previously plain titles.
internal fun String.readSummary(
    line: SourceSpan,
    column: Int,
    boundaries: DisclosureBoundaries,
): SummaryLabel? {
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
                if (possibleCode.containsMatchIn(raw)) {
                    mayContainCode = true
                    if ('`' in raw && ("code" in tags || "kbd" in tags)) {
                        if (literals == null) literals = LiteralBackticks()
                        literals.positions.set(from - start.range.first, offset - start.range.first)
                    }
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
    val hasCodeMarkup =
        mayContainCode && recordTitleCode(start.range.first, offset, closed, literals, boundaries)
    if (!closed || hasCodeMarkup) return null
    space?.unlink()
    return SummaryLabel(root, text.toString(), offset)
}
