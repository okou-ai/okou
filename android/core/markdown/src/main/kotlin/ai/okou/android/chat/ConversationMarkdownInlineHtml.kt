package ai.okou.android.chat

import kotlin.time.Instant
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.internal.ParagraphParser
import org.commonmark.node.Block
import org.commonmark.node.CustomNode
import org.commonmark.node.HardLineBreak
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.parser.block.AbstractBlockParserFactory
import org.commonmark.parser.block.BlockStart
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.parser.block.ParserState

enum class SafeHtmlKind {
    Bold,
    Italic,
    Strikethrough,
    Underline,
    Highlight,
    Superscript,
    Subscript,
    Keyboard,
}

class SafeHtmlSpanNode(val kind: SafeHtmlKind) : CustomNode()

class MarkdownTimeNode(val epochMillis: Long?) : CustomNode()

internal val safeStyles =
    mapOf(
        "b" to SafeHtmlKind.Bold,
        "strong" to SafeHtmlKind.Bold,
        "i" to SafeHtmlKind.Italic,
        "em" to SafeHtmlKind.Italic,
        "s" to SafeHtmlKind.Strikethrough,
        "del" to SafeHtmlKind.Strikethrough,
        "u" to SafeHtmlKind.Underline,
        "ins" to SafeHtmlKind.Underline,
        "mark" to SafeHtmlKind.Highlight,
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
        """([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})(?:\.([0-9]+))?(Z|[+-](?:[01][0-9]|2[0-3]):[0-5][0-9])""",
    )

// Links and disclosure titles can both encounter a tag before CommonMark has
// enough input to recognize it. Only a quoted value may contain another '<'.
internal enum class HtmlAttributeState {
    Attributes,
    AfterEquals,
    SingleQuoted,
    DoubleQuoted,
    Closed;

    val isQuoted: Boolean
        get() = this == SingleQuoted || this == DoubleQuoted

    fun scan(text: CharSequence, start: Int = 0): HtmlAttributeState {
        var state = this
        for (index in start until text.length) {
            state = state.advance(text[index])
            if (state == Closed) break
        }
        return state
    }

    private fun advance(character: Char): HtmlAttributeState =
        when {
            this == SingleQuoted -> if (character == '\'') Attributes else SingleQuoted
            this == DoubleQuoted -> if (character == '"') Attributes else DoubleQuoted
            character == '<' || character == '>' -> Closed
            character == '=' -> AfterEquals
            character == '\'' && this == AfterEquals -> SingleQuoted
            character == '"' && this == AfterEquals -> DoubleQuoted
            character.isWhitespace() -> this
            else -> Attributes
        }
}

internal fun String.endsInQuotedHtmlAttribute(start: Int): Boolean {
    val tag = tagPrefix.matchAt(this, start) ?: return false
    if (tag.groupValues[1].isNotEmpty()) return false
    return HtmlAttributeState.Attributes.scan(this, tag.range.last + 1).isQuoted
}

internal object ConversationLineBreakBlockFactory : AbstractBlockParserFactory() {
    override fun tryStart(state: ParserState, matchedBlockParser: MatchedBlockParser): BlockStart? {
        val start = state.nextNonSpaceIndex
        val line = state.line.content
        if (
            line.getOrNull(start) != '<' ||
                state.indent >= 4 ||
                matchedBlockParser.matchedBlockParser.block is Paragraph ||
                state.activeBlockParser.canHaveLazyContinuationLines() ||
                !lineBreakTag.matches(line.subSequence(start, line.length).trimEnd())
        ) {
            return BlockStart.none()
        }
        // Keep a standalone break in the normal paragraph flow, before Type 7 can consume
        // subsequent lines. CommonMark retains source spans and handles block interruptions.
        return BlockStart.of(ParagraphParser()).atIndex(start)
    }
}

// The renderer and search visitors should stay within CommonMark's inline nesting limit.
internal const val MaxInlineNesting = 100

private data class HtmlSpanTag(
    val name: String,
    val closing: Boolean,
    val attributes: String,
) {
    val supportsFormatting: Boolean
        get() = name == "time" || attributes.isBlank()

    fun wrap(): Node? {
        if (!supportsFormatting) return null
        return if (name == "time") MarkdownTimeNode(parseTimeAttribute(attributes))
        else safeStyles[name]?.let(::SafeHtmlSpanNode)
    }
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
            is HtmlInline -> {
                val literal = child.literal
                val previousLink = child.previous as? BareConversationLink
                if (lineBreakTag.matches(literal)) {
                    previousLink?.terminate()
                    // Fold the source line ending into the explicit HTML break.
                    (child.previous as? SoftLineBreak)?.unlink()
                    val lineEnding =
                        when (val following = next) {
                            is SoftLineBreak -> following
                            is Text -> following.breakAfterPadding()
                            else -> null
                        }
                    if (lineEnding != null) {
                        (next as? Text)?.unlink()
                        next = lineEnding.next
                        lineEnding.unlink()
                    }
                    val breakNode = HardLineBreak()
                    breakNode.sourceSpans = child.sourceSpans
                    child.insertBefore(breakNode)
                    child.unlink()
                } else {
                    val tag = htmlSpanTag(literal)
                    if (tag != null) {
                        if (tag.supportsFormatting) previousLink?.terminate()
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

private fun Text.breakAfterPadding(): Node? = next.takeIf { lineEnding ->
    when (lineEnding) {
        is SoftLineBreak -> literal.all { it == ' ' || it == '\t' }
        // A two-space Markdown break leaves empty text. A backslash break does not.
        is HardLineBreak -> literal.isEmpty()
        else -> false
    }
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
    // Web accepts offsets beyond Kotlin Instant's ±18:00 limit. Parse the calendar at UTC
    // and apply the validated offset separately. JavaScript Date also uses milliseconds.
    val utc = buildString {
        append(parts.groupValues[1])
        parts.groups[2]?.let {
            append('.')
            append(value, it.range.first, minOf(it.range.last + 1, it.range.first + 3))
        }
        append('Z')
    }
    val millis = Instant.parseOrNull(utc)?.toEpochMilliseconds() ?: return null
    val offset = parts.groupValues[3]
    if (offset == "Z") return millis
    val offsetMillis = (offset.substring(1, 3).toInt() * 60 + offset.substring(4).toInt()) * 60_000L
    return if (offset[0] == '+') millis - offsetMillis else millis + offsetMillis
}
