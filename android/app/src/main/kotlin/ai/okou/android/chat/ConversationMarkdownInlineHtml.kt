package ai.okou.android.chat

import kotlin.time.Instant
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.node.Block
import org.commonmark.node.CustomNode
import org.commonmark.node.HardLineBreak
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak

internal enum class SafeHtmlKind {
    Bold,
    Italic,
    Strikethrough,
    Superscript,
    Subscript,
    Keyboard,
}

internal class SafeHtmlSpanNode(val kind: SafeHtmlKind) : CustomNode()

internal class MarkdownTimeNode(val epochMillis: Long?) : CustomNode()

private val safeStyles =
    mapOf(
        "b" to SafeHtmlKind.Bold,
        "strong" to SafeHtmlKind.Bold,
        "i" to SafeHtmlKind.Italic,
        "em" to SafeHtmlKind.Italic,
        "s" to SafeHtmlKind.Strikethrough,
        "del" to SafeHtmlKind.Strikethrough,
        "sup" to SafeHtmlKind.Superscript,
        "sub" to SafeHtmlKind.Subscript,
        "kbd" to SafeHtmlKind.Keyboard,
    )

private val lineBreakTag = Regex("""<br[ \t\r\n]*/?>""", RegexOption.IGNORE_CASE)
private val tagPrefix = Regex("""<(/?)([A-Za-z][A-Za-z0-9-]*)(?=[\s>]|/>)""")
private val htmlAttribute =
    Regex(
        """([A-Za-z_:][A-Za-z0-9_.:-]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>\x60]+)))?""",
    )
private val isoInstant =
    Regex(
        """([0-9]{4}-[0-9]{2}-[0-9]{2}T(?:[01][0-9]|2[0-3]):[0-5][0-9])(?::([0-5][0-9])(?:\.([0-9]+))?)?(Z|[+-][0-9]{2}:[0-9]{2})""",
    )

// The renderer and search visitors should stay within CommonMark's inline nesting limit.
private const val MaxInlineNesting = 100

private data class HtmlSpanTag(
    val name: String,
    val closing: Boolean,
    val attributes: String,
) {
    fun wrap(): Node? =
        if (name == "time") MarkdownTimeNode(parseTimeAttribute(attributes))
        else if (attributes.isBlank()) safeStyles[name]?.let(::SafeHtmlSpanNode) else null
}

private data class OpenTag(val tag: HtmlSpanTag, val node: HtmlInline)

internal fun normalizeSafeInlineHtml(document: Node) {
    document.normalizeHtmlChildren(0)
}

private fun Node.normalizeHtmlChildren(depth: Int) {
    val openers = ArrayDeque<OpenTag>()
    var skippedDepth = 0
    var child = firstChild
    while (child != null) {
        var next = child.next
        when (child) {
            is HtmlBlock -> child.replaceLineBreakBlock()
            is HtmlInline -> {
                val literal = child.literal
                if (lineBreakTag.matches(literal)) {
                    // A Markdown soft wrap beside an explicit break should not indent the next
                    // line.
                    (child.previous as? SoftLineBreak)?.unlink()
                    if (next is SoftLineBreak) {
                        val following = next.next
                        next.unlink()
                        next = following
                    }
                    val breakNode = HardLineBreak()
                    breakNode.sourceSpans = child.sourceSpans
                    child.insertBefore(breakNode)
                    child.unlink()
                } else {
                    val tag = htmlSpanTag(literal)
                    if (tag != null) {
                        when {
                            tag.closing && skippedDepth > 0 -> skippedDepth--
                            tag.closing && openers.lastOrNull()?.tag?.name == tag.name ->
                                wrapHtmlSpan(openers.removeLast(), child)
                            // Crossed tags have no unambiguous span.
                            tag.closing -> openers.clear()
                            skippedDepth > 0 || openers.size + depth >= MaxInlineNesting ->
                                skippedDepth++
                            else -> openers.addLast(OpenTag(tag, child))
                        }
                    }
                }
            }
            else -> Unit
        }
        child = next
    }

    child = firstChild
    while (child != null) {
        if (child.firstChild != null && child !is Image) {
            val childDepth = if (child is Block || child is TableCell) 0 else depth + 1
            child.normalizeHtmlChildren(childDepth)
        }
        child = child.next
    }
}

private fun HtmlBlock.replaceLineBreakBlock() {
    if (!literal.trimStart().startsWith("<br", ignoreCase = true)) return
    val lines = literal.trimEnd('\n', '\r').lines()
    if (!lines.all { lineBreakTag.matches(it.trim()) }) return
    val paragraph = Paragraph().also { it.sourceSpans = sourceSpans }
    for (index in lines.indices) {
        val breakNode = HardLineBreak()
        sourceSpans.getOrNull(index)?.let { breakNode.addSourceSpan(it) }
        paragraph.appendChild(breakNode)
    }
    insertBefore(paragraph)
    unlink()
}

private fun wrapHtmlSpan(open: OpenTag, closing: HtmlInline) {
    val wrapper = open.tag.wrap() ?: return
    wrapper.sourceSpans = open.node.sourceSpans + closing.sourceSpans
    open.node.insertBefore(wrapper)
    var child = open.node.next
    while (child != null && child !== closing) {
        val next = child.next
        wrapper.appendChild(child)
        child = next
    }
    open.node.unlink()
    closing.unlink()
}

private fun htmlSpanTag(literal: String): HtmlSpanTag? {
    val prefix = tagPrefix.matchAt(literal, 0) ?: return null
    val name = prefix.groupValues[2].lowercase()
    if (name != "time" && name !in safeStyles) return null
    val attributes = literal.substring(prefix.value.length, literal.length - 1)
    val closing = prefix.groupValues[1].isNotEmpty()
    if (if (closing) attributes.isNotBlank() else attributes.endsWith('/')) return null
    return HtmlSpanTag(name, closing, attributes)
}

private fun dateTimeAttribute(attributes: String): String? {
    var offset = 0
    while (offset < attributes.length) {
        if (attributes[offset].isWhitespace()) {
            offset++
            continue
        }
        val attribute = htmlAttribute.matchAt(attributes, offset) ?: return null
        if (attribute.groupValues[1].equals("datetime", ignoreCase = true)) {
            return (2..4).firstNotNullOfOrNull { attribute.groups[it]?.value }
        }
        offset = attribute.range.last + 1
    }
    return null
}

private fun parseTimeAttribute(attributes: String): Long? {
    val value = dateTimeAttribute(attributes) ?: return null
    val parts = isoInstant.matchEntire(value) ?: return null
    val normalized = buildString {
        append(parts.groupValues[1])
        append(':')
        append(parts.groupValues[2].ifEmpty { "00" })
        parts.groups[3]?.let {
            append('.')
            append(value, it.range.first, minOf(it.range.last + 1, it.range.first + 9))
        }
        append(parts.groupValues[4])
    }
    return try {
        Instant.parse(normalized).toEpochMilliseconds()
    } catch (_: IllegalArgumentException) {
        null
    }
}
