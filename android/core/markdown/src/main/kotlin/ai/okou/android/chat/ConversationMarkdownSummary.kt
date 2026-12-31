package ai.okou.android.chat

import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Node
import org.commonmark.node.SourceSpan
import org.commonmark.node.Text
import org.jsoup.nodes.Entities

internal class SummaryText(value: String) : Text(value)

internal class SummaryCode : CustomNode()

internal class SummaryLabel(val content: Node, val literal: String, val end: Int)

private val summaryStart = Regex("""<summary[ \t]*>""", RegexOption.IGNORE_CASE)
private val possibleCode = Regex("""`|~~~|^ {4}|^ {0,3}\t""")
private val summaryPart = Regex("""<(/?)([A-Za-z]+)[ \t]*>|[^<\r\n]+|\r\n?|\n""")

private fun Node.codeContainsTitleMarkup(end: Int): Boolean {
    if ((sourceSpans.firstOrNull()?.inputIndex ?: 0) >= end) return false
    return when (this) {
        is Code -> '<' in literal
        is FencedCodeBlock,
        is IndentedCodeBlock -> true
        else -> generateSequence(firstChild) { it.next }.any { it.codeContainsTitleMarkup(end) }
    }
}

// A code span can close after the apparent end of the title. Include the continuation
// up to the next wrapper, but ignore code starting in the body.
private fun String.hasCodeMarkup(start: Int, end: Int): Boolean {
    val limit = disclosureTag.find(this, end)?.range?.first ?: length
    return parseDisclosureParagraph(substring(start, limit)).codeContainsTitleMarkup(end - start)
}

// Read just the inert HTML allowed inside the button. A Markdown inline parser would also
// interpret links, footnotes and escapes in previously plain titles.
internal fun String.readSummary(line: SourceSpan, column: Int): SummaryLabel? {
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
    var checkCode = false
    var offset = start.range.last + 1
    while (offset < length) {
        val part = summaryPart.matchAt(this, offset) ?: return null
        val from = offset
        offset = part.range.last + 1
        when (this[from]) {
            '<' -> {
                if (isEscaped(from)) return null
                val name = part.groupValues[2].lowercase()
                if (part.groupValues[1] == "/") {
                    if (name == "summary" && tags.isEmpty()) {
                        if (checkCode && hasCodeMarkup(start.range.first, offset)) return null
                        space?.unlink()
                        return SummaryLabel(root, text.toString(), offset)
                    }
                    if (tags.removeLastOrNull() != name) return null
                    parent = parent.parent
                } else {
                    if (tags.size >= MaxInlineNesting) return null
                    val span =
                        if (name == "code") SummaryCode()
                        else SafeHtmlSpanNode(safeStyles[name] ?: return null)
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
                if (!checkCode && parent !is SummaryCode && possibleCode.containsMatchIn(raw)) {
                    checkCode = true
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
    return null
}
