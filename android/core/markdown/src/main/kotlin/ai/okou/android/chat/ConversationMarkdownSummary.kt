package ai.okou.android.chat

import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.HtmlInline
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import org.commonmark.node.SourceSpan
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.beta.Scanner
import org.jsoup.nodes.Entities

internal class SummaryText(value: String) : Text(value)

internal class SummaryCode : CustomNode()

internal class SummaryReference : CustomNode()

internal class SummaryLabel(val content: Node, val literal: String)

// Input offsets survive disclosure replay. The label is built only from a complete
// range, so rejecting a style never shortens the literal title.
internal class SummaryHeader(val end: Int, private val content: IntRange? = null) {
    fun label(source: String, line: SourceSpan) = content?.let { source.readLabel(line, it) }
}

private val summaryEnd = Regex("""</summary[ \t]*>""", RegexOption.IGNORE_CASE)
private const val SummaryTagPattern = """(/?)([A-Za-z]+)[ \t]*>"""
private val summaryPart = Regex("""<$SummaryTagPattern|[^<\r\n]+|\r\n?|\n""")
// A complete plain label such as [Android] needs no more input.
private val linkStart = Regex("""\][(:]|\[(?![^\[\]\\]*\])""")
private val requiresLookahead = Regex("""`|\]:|<(?!$SummaryTagPattern)""")

// Use the same style and nesting rules when locating a literal key and
// when building the visible label.
private fun ArrayDeque<String>.acceptTag(name: String, closing: Boolean): Boolean {
    if (closing) return removeLastOrNull() == name
    if (size >= MaxInlineNesting || (name != "code" && name !in safeStyles)) return false
    addLast(name)
    return true
}

// A literal key can contain a bracket or backtick whose apparent partner is
// in the body. Read the complete inline as HTML, keeping its original spans.
// CommonMark still owns spans and links that start before the key.
private class LiteralKeys(private val source: String) : InlineContentParserFactory {
    override fun getTriggerCharacters() = setOf('<')

    override fun create() = InlineContentParser { state ->
        val scanner = state.scanner()
        val start = scanner.position()
        if (!scanner.consumeKey()) return@InlineContentParser ParsedInline.none()
        val end = scanner.position()
        val html = HtmlInline().apply { literal = scanner.getSource(start, end).content }
        ParsedInline.of(html, end)
    }

    private fun Scanner.consumeKey(): Boolean {
        val tags = ArrayDeque<String>()
        do {
            val start = position()
            next()
            val offset = getSource(start, position()).sourceSpans.first().inputIndex
            if (source.isEscaped(offset)) return false
            val tag = summaryPart.matchAt(source, offset) ?: return false
            val name = tag.groupValues[2].lowercase()
            if (tags.isEmpty() && name != "code" && name != "kbd") return false
            if (!tags.acceptTag(name, tag.groupValues[1] == "/")) return false
            if (tags.isEmpty()) return next(tag.value.drop(1))
        } while (find('<') >= 0)
        return false
    }
}

// HTML in a title is inline. A standalone tag must not open an HTML block and
// consume a later closer, or split a multiline attribute, comment or code span.
private val titleBlocks =
    setOf(
        BlockQuote::class.java,
        Heading::class.java,
        FencedCodeBlock::class.java,
        ThematicBreak::class.java,
        ListBlock::class.java,
        IndentedCodeBlock::class.java,
    )

private class SummaryMarkers(
    private val content: Int,
    private val source: String,
    private val canContinue: (Text) -> Boolean,
) : DisclosureMarkerVisitor() {
    var wrapper: HtmlInline? = null
    var containerEnd: Int? = null
    var possibleLink = false
    var lastHtmlLine = -1
    val literalSpans = mutableListOf<Node>()
    val blocks = mutableListOf<Int>()
    private var unfinishedInline = false

    val needsMoreInput: Boolean
        get() = containerEnd == null && blocks.isEmpty() && (wrapper == null || unfinishedInline)

    override fun visit(node: HtmlInline) {
        if (wrapper != null || node.sourceSpans.first().inputIndex < content) return
        if (node.disclosureName != null) wrapper = node
        else lastHtmlLine = node.sourceSpans.last().lineIndex
    }

    override fun visit(node: Text) {
        // Inside a possible link, code or HTML after the apparent closer may
        // quote a bracket on a later line. Keep the current inline context.
        if (unfinishedInline || (wrapper != null && !possibleLink)) return
        if (!possibleLink && ('[' in node.literal || ']' in node.literal)) {
            possibleLink =
                node.sourceSpans.any {
                    linkStart.containsMatchIn(source.subSequence(it.inputRange))
                }
        }
        unfinishedInline = canContinue(node)
    }

    override fun visit(node: LinkReferenceDefinition) {
        if (wrapper == null && node.title == null) possibleLink = true
    }

    override fun visit(node: Code) = literal(node)

    override fun visit(node: CustomNode) {
        if (node is SummaryReference) literal(node)
    }

    private fun literal(node: Node) {
        if (wrapper == null && blocks.isEmpty()) literalSpans.add(node)
    }

    override fun visit(node: FencedCodeBlock) = block(node)

    override fun visit(node: IndentedCodeBlock) = block(node)

    private fun block(node: Node) {
        if (wrapper != null) return
        // Release the whole line, including its list or quote marker.
        val first = node.sourceSpans.first()
        blocks.add(first.inputIndex - first.columnIndex)
    }
}

internal class SummaryReader(
    private val content: Int,
    private val containers: List<Node>,
    private val boundaries: DisclosureBoundaries,
) {
    private var quoted = false

    // Leave code, complex HTML and possible reference definitions to the paragraph reader.
    // For wrapped titles and inline links, try CommonMark without including the body.
    fun readCandidate(source: String, start: Int, limit: Int): SummaryHeader? {
        val close = summaryEnd.matchAt(source, limit) ?: return null
        val title = source.subSequence(content, limit)
        if (requiresLookahead.containsMatchIn(title)) return null
        val end = close.range.last + 1
        val possibleLink = linkStart.containsMatchIn(title)
        if (!possibleLink && '\n' !in title && '\r' !in title)
            return SummaryHeader(end, content until limit)
        // Check brackets before styles split a complete label into separate text nodes.
        return read(start, source.substring(start, end), truncated = possibleLink)
    }

    fun read(start: Int, text: String, truncated: Boolean = false): SummaryHeader? {
        if (text.isBlank()) return null
        val markers = titleMarkers(text, start, truncated) ?: return null
        for (node in markers.literalSpans) {
            val first = node.sourceSpans.first()
            boundaries.recordTitleLiteralSpan(start, first, node.sourceSpans.last())
            if (node !is Code || containers.isNotEmpty() || '<' !in node.literal) continue
            quoted = true
            // Releasing a code line must not expose later title markup as Markdown.
            if (first.lineIndex > markers.lastHtmlLine && summaryEnd.containsMatchIn(node.literal))
                boundaries.recordTitleCodeLine(start + first.inputIndex - first.columnIndex)
        }
        if (containers.isEmpty()) {
            for (line in markers.blocks) boundaries.recordTitleCodeLine(start + line)
        }
        markers.blocks.firstOrNull()?.let {
            return SummaryHeader(start + it)
        }
        val wrapper =
            markers.wrapper ?: return markers.containerEnd?.let { SummaryHeader(start + it) }
        val span = wrapper.sourceSpans.first()
        val offset = start + span.inputIndex
        if (!summaryEnd.matches(wrapper.literal))
            return SummaryHeader(boundaries.literalParagraphEnd(content, offset, span.columnIndex))
        return SummaryHeader(offset + span.length, (content until offset).takeUnless { quoted })
    }

    private fun titleMarkers(text: String, start: Int, truncated: Boolean): SummaryMarkers? {
        val markers = parseMarkers(text, start, truncated)
        for (code in markers.literalSpans) {
            if (code !is Code || !summaryEnd.containsMatchIn(code.literal)) continue
            val end = boundaries.compactTitleEnd(text, code.sourceSpans, containers) ?: continue
            return parseMarkers(text.substring(0, end), start)
        }
        if (!truncated) return markers
        if (markers.needsMoreInput) return null
        if (!markers.possibleLink) return markers
        val wrapper = markers.wrapper ?: return markers
        val end = start + text.length
        if (text.endsWith('>') || boundaries.canFinishLinkTitle(text, end)) return null
        // Only an opener before the apparent closer can keep its label open.
        val inReference = text.lastIndexOf("][", wrapper.sourceSpans.first().inputIndex) >= 0
        if (boundaries.canFinishLinkLabel(end, inReference)) return null
        return markers
    }

    private fun String.canContinue(offset: Int, end: Int): Boolean {
        val marker = this[offset]
        if ((marker != '<' && marker != '`') || isEscaped(offset)) return false
        return when {
            marker == '`' -> true
            startsWith("<!--", offset) -> boundaries.hasHtmlEnd(end, "-->")
            startsWith("<![CDATA[", offset) -> boundaries.hasHtmlEnd(end, "]]>")
            startsWith("<?", offset) -> boundaries.hasHtmlEnd(end, "?>")
            else -> endsInQuotedHtmlAttribute(offset)
        }
    }

    private fun parseMarkers(text: String, start: Int, truncated: Boolean = false): SummaryMarkers {
        // Check the source spans because CommonMark decodes escapes and entities in Text.
        val markers =
            SummaryMarkers(content - start, text) { node ->
                truncated &&
                    node.sourceSpans.any { span ->
                        span.inputRange.any { text.canContinue(it, start + text.length) }
                    }
            }
        val parser =
            Parser.builder()
                .enabledBlockTypes(titleBlocks)
                .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
                .customBlockParserFactory(
                    disclosureParagraphStart(containers) { markers.containerEnd = it },
                )
        if ('[' in text) boundaries.protectReferenceLabels(parser)
        if ('`' in text || '[' in text) parser.customInlineContentParserFactory(LiteralKeys(text))
        val document = parser.build().parse(text)
        val scope = if (containers.isEmpty()) document else document.firstChild
        scope.accept(markers)
        return markers
    }
}

// Keep plain Markdown punctuation inert. Only balanced, attribute-free styles
// can contribute nodes to the button.
private fun String.readLabel(line: SourceSpan, content: IntRange): SummaryLabel? {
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
    var offset = content.first
    while (offset in content) {
        val part = summaryPart.matchAt(this, offset) ?: return null
        val from = offset
        offset = part.range.last + 1
        when (this[from]) {
            '<' -> {
                if (isEscaped(from)) return null
                val name = part.groupValues[2].lowercase()
                val closing = part.groupValues[1] == "/"
                if (!tags.acceptTag(name, closing)) return null
                if (closing) {
                    parent = parent.parent
                } else {
                    val span =
                        if (name == "code") SummaryCode()
                        else SafeHtmlSpanNode(safeStyles.getValue(name))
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
    if (tags.isNotEmpty()) return null
    space?.unlink()
    return SummaryLabel(root, text.toString())
}
