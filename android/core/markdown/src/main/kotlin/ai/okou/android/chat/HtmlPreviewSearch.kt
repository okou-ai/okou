package ai.okou.android.chat

import org.commonmark.node.FencedCodeBlock
import org.jsoup.nodes.CDataNode
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

internal class SearchPreview(val text: String, val copies: List<LiteralCopy>)

internal fun FencedCodeBlock.searchPreview(source: String): SearchPreview? {
    val labels = mutableMapOf<Element, List<TextNode>>()
    val body = htmlPreviewBody(literal, labels) ?: return null
    val text = body.text()
    if (text.isEmpty()) return SearchPreview(text, emptyList())
    val lines = sourceLines()
    val positions = IntArray(text.length) { -1 }
    var cursor = 0

    // Jsoup may join inline nodes, collapse whitespace and insert block separators.
    // Walk the surviving characters in DOM order so equal words cannot trade positions.
    fun read(node: TextNode) {
        val decoded = node.wholeText
        val range = node.sourceRange()
        val copies =
            when {
                !range.isTracked -> emptyList()
                // Jsoup tracks the delimiters too. Everything between them is literal.
                node is CDataNode -> {
                    val start = "<![CDATA[".length
                    listOf(LiteralCopy(start until start + decoded.length, 0))
                }
                else -> {
                    val raw = literal.substring(range.startPos(), range.endPos())
                    copiedText(raw, decoded, html = true)
                }
            }
        var part = 0
        var line = range.start().lineNumber() - 1
        for ((index, char) in decoded.withIndex()) {
            if (char.isPreviewSpace()) continue
            while (cursor < text.length && text[cursor].isPreviewSpace()) cursor++
            if (cursor == text.length) return
            if (text[cursor] != char) {
                // Once alignment is lost no later duplicate can safely supply an offset.
                cursor = text.length
                return
            }
            while (part < copies.size && index >= copies[part].visibleEnd) part++
            val copy = copies.getOrNull(part)
            if (copy != null && index >= copy.visibleStart) {
                val raw = range.startPos() + copy.source.first + index - copy.visibleStart
                while (raw >= lines[line].visibleEnd) line++
                val span = lines[line]
                val indexInSource = span.source.first + raw - span.visibleStart
                if (indexInSource in span.source && source[indexInSource] == char) {
                    positions[cursor] = indexInSource
                }
            }
            cursor++
        }
    }

    body.nodeStream(TextNode::class.java).forEachOrdered { node ->
        val chart = labels[node.parent()]
        if (chart == null) read(node) else chart.forEach(::read)
    }
    val copies = buildList {
        var start = 0
        while (start < positions.size) {
            val raw = positions[start]
            var end = start + 1
            if (raw >= 0) {
                while (end < positions.size && positions[end] == raw + end - start) end++
                add(LiteralCopy(raw until raw + end - start, start))
            }
            start = end
        }
    }
    return SearchPreview(text, copies)
}

private fun Char.isPreviewSpace() = isWhitespace() || this == '\u200B' || this == '\u00AD'

// CommonMark strips container prefixes and converts each source line ending to LF.
// Align each line at its end so even a large inline image needs only one entry.
private fun FencedCodeBlock.sourceLines(): List<LiteralCopy> {
    val spans = sourceSpans
    val first = spans.first().lineIndex + 1
    var spanIndex = 1
    var end = -1
    return List(spans.last().lineIndex - first) { index ->
        end = literal.indexOf('\n', end + 1)
        val span = spans[spanIndex]
        if (span.lineIndex != first + index) LiteralCopy(IntRange.EMPTY, end)
        else {
            spanIndex++
            LiteralCopy(span.inputIndex until span.inputIndex + span.length, end - span.length)
        }
    }
}
