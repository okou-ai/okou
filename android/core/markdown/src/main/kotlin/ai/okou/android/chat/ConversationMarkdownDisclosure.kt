package ai.okou.android.chat

import java.util.BitSet
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.gfm.tables.internal.TableBlockParser
import org.commonmark.internal.BlockStartImpl
import org.commonmark.internal.DocumentBlockParser
import org.commonmark.internal.HtmlBlockParser
import org.commonmark.internal.IndentedCodeBlockParser
import org.commonmark.internal.ListBlockParser
import org.commonmark.internal.ParagraphParser
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Block
import org.commonmark.node.Code
import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.DefinitionMap
import org.commonmark.node.Document
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SourceSpan
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.InlineParser
import org.commonmark.parser.Parser
import org.commonmark.parser.SourceLine
import org.commonmark.parser.SourceLines
import org.commonmark.parser.beta.LinkResult
import org.commonmark.parser.block.AbstractBlockParser
import org.commonmark.parser.block.BlockContinue
import org.commonmark.parser.block.BlockParser
import org.commonmark.parser.block.BlockParserFactory
import org.commonmark.parser.block.BlockStart
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.parser.block.ParserState
import org.commonmark.text.Characters

data class MarkdownDisclosure(val initiallyOpen: Boolean, val bodySize: Int)

internal class MarkdownSummary(val label: SummaryLabel, val disclosure: MarkdownDisclosure) :
    Paragraph() {
    init {
        sourceSpans = label.content.sourceSpans
        appendChild(label.content)
    }
}

// A tag in a link label or image description cannot open or close a section.
// Apply the same rule when reading a title and when pairing the remaining tags.
internal abstract class DisclosureMarkerVisitor : AbstractVisitor() {
    final override fun visit(node: Link) = Unit

    final override fun visit(node: Image) = Unit
}

private val disclosureTag = Regex("""</?(?:details|summary)(?=[\s/>])""", RegexOption.IGNORE_CASE)
internal val HtmlInline.disclosureName: String?
    get() = disclosureTag.matchAt(literal, 0)?.value

internal val SourceSpan.inputRange: IntRange
    get() = inputIndex until inputIndex + length

private val openingTag =
    Regex(
        """<details(?:\s+(open)(?:\s*=\s*(?:"[^"]*"|'[^']*'|open))?)?\s*>\s*""",
        RegexOption.IGNORE_CASE,
    )
private val closingTag = Regex("""</details\s*>""", RegexOption.IGNORE_CASE)
private val summaryStart = Regex("""<summary[ \t]*>""", RegexOption.IGNORE_CASE)

private val blankLine = Regex("""^[ \t]*$""", RegexOption.MULTILINE)
private val bracket = Regex("""[\[\]]""")
private val linkTitleStart = Regex("""\s["'(]""")
private val linkEnd = Regex("""\s*\)""")
private val definitionEnd = Regex("""[ \t]*$""", RegexOption.MULTILINE)
// Do not let an independent [label](url) keep an earlier unfinished label open.
// Other possible endings are only hints. CommonMark decides which ones are links.
private val inlineEndOrBlank =
    Regex(
        """-->|\]\]>|\?>|(?<!\\)\[[^\[\]\\<>`\r\n]*\]|\](?=[(:\[])|${blankLine.pattern}""",
        RegexOption.MULTILINE,
    )

// A bare opening tag in a literal block cannot start a section without a summary.
private val paragraphBreak =
    Regex(
        """${blankLine.pattern}|^ {0,3}(?:${openingTag.pattern}(?=<summary[\s>])|${closingTag.pattern}[ \t]*$)""",
        disclosureTag.options + RegexOption.MULTILINE,
    )

private val compactEnd = Regex("""${closingTag.pattern}[ \t]*$""", paragraphBreak.options)

private fun Regex.findUnescaped(text: String, from: Int) =
    findAll(text, from).firstOrNull { !text.isEscaped(it.range.first) }

private fun CharSequence.trailingCloser(before: Int = length): Int? {
    var end = before
    while (end > 0 && this[end - 1].isWhitespace()) end--
    if (end == 0 || this[end - 1] != '>') return null
    val start = lastIndexOfAny(charArrayOf('<', '\r', '\n'), end - 1)
    // Stopping at an escaped marker exposes the rest of a literal block as Markdown.
    if (start < 0 || isEscaped(start)) return null
    return start.takeIf { closingTag.matches(subSequence(it, end)) }
}

// Blocks looking ahead must leave possible markers for CommonMark to parse. If a marker
// was escaped, in code or part of a rejected group, replay with only the confirmed pairs.
// Use input offsets throughout so inserted line breaks cannot move the boundaries.
internal class DisclosureBoundaries(
    private val source: String,
    private val shortcuts: DefinitionMap<String>? = null,
) {
    private val pending = mutableSetOf<Int>()
    private val confirmed = mutableSetOf<Int>()
    private val splits = mutableListOf<Int>()
    private val summaries = mutableMapOf<Int, SummaryHeader>()
    private var inlineParagraph = IntRange.EMPTY
    private val htmlEnds = mutableMapOf<String, Int>()
    private val labelContinuations = BitSet()
    // Preserve literal markers across replay, even when a rejected opener
    // disappears and a raw HTML block now starts earlier.
    private val titleCodeLines = mutableSetOf<Int>()
    private val titleLiteralSpans = BitSet()
    var replay = false
        private set

    // Only [text] needs a matching definition to distinguish it from plain brackets.
    // Use the document's actual blocks, including definitions next to </details>.
    private var possibleShortcut = false

    fun withShortcutDefinitions(document: Node): DisclosureBoundaries? {
        if (!possibleShortcut || "]:" !in source) return null
        val labels = DefinitionMap(String::class.java)
        document.accept(
            object : AbstractVisitor() {
                override fun visit(node: LinkReferenceDefinition) {
                    if (disclosureTag.containsMatchIn(node.label))
                        labels.putIfAbsent(node.label, node.label)
                }
            },
        )
        return if (labels.keySet().isEmpty()) null else DisclosureBoundaries(source, labels)
    }

    fun accepts(offset: Int) = !replay || offset in confirmed

    // A replay can split the body. Reuse the original title offsets, never its mutable nodes.
    fun summaryAt(start: Int, nested: MatchedBlockParser?): SummaryHeader? {
        val opening = summaryStart.matchAt(source, start) ?: return null
        return summaries.getOrPut(start) {
            readSummary(start, opening.range.last + 1, nested?.markdownContainers().orEmpty())
        }
    }

    private fun readSummary(start: Int, content: Int, containers: List<Node>): SummaryHeader {
        var hint = disclosureTag.findUnescaped(source, content)
        val reader = SummaryReader(content, containers, this)
        if (hint != null) {
            reader.readCandidate(source, start, hint.range.first)?.let {
                return it
            }
        }
        var offset = start
        while (offset < source.length) {
            // A wrapper can interrupt an inline token. Grow the lookahead geometrically
            // at section boundaries, without crossing a blank line.
            var end = source.length
            var inspected = 0
            val from = hint?.let { it.range.last + 1 } ?: source.length
            for (boundary in paragraphBreak.findAll(source, from)) {
                val limit = boundary.range.first
                if (blankLine.matchesAt(source, limit)) {
                    end = limit
                    break
                }
                if (limit - offset < 2L * inspected) continue
                reader.read(offset, source.substring(offset, limit), truncated = true)?.let {
                    return it
                }
                inspected = limit - offset
            }
            reader.read(offset, source.substring(offset, end))?.let {
                return it
            }
            offset = end
            hint = disclosureTag.findUnescaped(source, offset)
        }
        return SummaryHeader(source.length)
    }

    // Only a real section boundary can interrupt the title. Keep its first
    // paragraph literal, leaving subsequent paragraphs to the normal reader.
    fun literalParagraphEnd(content: Int, wrapper: Int, column: Int): Int {
        val line = wrapper - column
        if (!paragraphBreak.matchesAt(source, line)) return wrapper
        val gap =
            blankLine.toPattern().matcher(source).region(content, line).useAnchoringBounds(false)
        return if (gap.find()) gap.start() else line
    }

    fun endsAtBlank(offset: Int) = offset in source.indices && blankLine.matchesAt(source, offset)

    // A destination cannot span a line break. In a multiline link title, the first
    // unescaped delimiter must close the link. A later link has its own delimiters.
    fun canFinishLinkTitle(text: String, end: Int): Boolean {
        val definition = "]:" in text
        if (!definition && "](" !in text) return false
        val openers = linkTitleStart.findAll(text).map { it.value.last() }.distinct()
        return openers.any { opener ->
            val delimiters = if (opener == '(') charArrayOf('(', ')') else charArrayOf(opener)
            var next = source.indexOfAny(delimiters, end)
            while (next >= 0 && source.isEscaped(next)) {
                next = source.indexOfAny(delimiters, next + 1)
            }
            next >= 0 &&
                source[next] != '(' &&
                (linkEnd.matchesAt(source, next + 1) ||
                    definition && definitionEnd.matchesAt(source, next + 1))
        }
    }

    fun hasHtmlEnd(from: Int, token: String): Boolean {
        scanInlineEnds(from)
        return (htmlEnds[token] ?: -1) >= from
    }

    // An explicit [text][id] or [text][] may precede its definition in a
    // streaming reply. Keep wrapper tags in either part opaque until pairing.
    fun protectReferenceLabels(parser: Parser.Builder) {
        parser.linkProcessor { info, scanner, _ ->
            if (info.destination() != null) return@linkProcessor LinkResult.none()
            val text = info.text(scanner)
            val ref = info.label()
            if (
                !disclosureTag.containsMatchIn(text) &&
                    !disclosureTag.containsMatchIn(ref.orEmpty())
            )
                return@linkProcessor LinkResult.none()
            if (ref == null) {
                possibleShortcut = true
                if (shortcuts?.get(text) == null) return@linkProcessor LinkResult.none()
            }
            LinkResult.replaceWith(SummaryReference(), scanner.position())
        }
    }

    fun canFinishLinkLabel(from: Int, inReference: Boolean): Boolean {
        scanInlineEnds(from)
        if (labelContinuations[from - inlineParagraph.first]) return true
        // A bare ']' may end a reference label or a defined shortcut. Neither
        // can cross another unescaped bracket, even in a later section.
        possibleShortcut = true
        if (!inReference && shortcuts == null) return false
        val next = bracket.findUnescaped(source, from) ?: return false
        return next.value == "]" && next.range.first in inlineParagraph
    }

    // A missing terminator is common in a partial reply. Scan the rest of this
    // paragraph once, even when several sections contain the same opener.
    private fun scanInlineEnds(from: Int) {
        if (from in inlineParagraph) return
        htmlEnds.clear()
        labelContinuations.clear()
        val labels = BitSet()
        var end = source.length
        for (match in inlineEndOrBlank.findAll(source, from)) {
            if (match.value.isBlank()) {
                end = match.range.first
                break
            }
            val at = match.range.first
            when {
                match.value.startsWith('[') -> continue
                match.value == "]" -> if (!source.isEscaped(at)) labels.set(at - from)
                else -> htmlEnds[match.value] = at
            }
        }
        inlineParagraph = from until end
        if (!labels.isEmpty) indexLabelEnds(source.substring(from, end), labels)
    }

    // A bracket in a later link, code span or HTML tag cannot close an earlier
    // label. Recheck boundaries inside the token in their own title context.
    private fun indexLabelEnds(text: String, ends: BitSet) {
        // Only inline syntax matters here, even when the next line starts a block.
        val paragraph =
            Parser.builder()
                .enabledBlockTypes(emptySet())
                // Match only the local bracket pair. The next '[' can start a separate link.
                .linkProcessor { info, _, _ ->
                    if (info.destination() != null) LinkResult.none()
                    else LinkResult.replaceWith(SummaryReference(), info.afterTextBracket())
                }
                .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
                .build()
                .parse(text)
        paragraph.accept(
            object : AbstractVisitor() {
                override fun visit(node: Link) = cover(node)

                override fun visit(node: Image) = cover(node)

                override fun visit(node: Code) = cover(node)

                override fun visit(node: CustomNode) = cover(node)

                override fun visit(node: HtmlInline) = cover(node)

                override fun visit(node: LinkReferenceDefinition) = cover(node)

                private fun cover(node: Node) {
                    val start = node.sourceSpans.first().inputIndex
                    val last = ends.previousSetBit(node.sourceSpans.last().inputRange.last)
                    if (last < start) return
                    ends.clear(start, last + 1)
                    labelContinuations.set(start + 1, last + 1)
                }
            },
        )
        // An unpaired end could close a label at any earlier boundary.
        labelContinuations.set(0, ends.length())
    }

    // Only an inline code span crossing the end of a compact section can borrow
    // a later backtick. Nested examples such as `<details>Sample</details>` cannot
    // have closed a summary before the end of that section.
    fun compactTitleEnd(text: String, code: List<SourceSpan>, containers: List<Node>): Int? {
        if (code.size == 1) return null
        val lastLine = code.last().inputRange
        val first = disclosureTag.findUnescaped(text, code.first().inputIndex) ?: return null
        if (first.range.first >= lastLine.first) return null
        if (!first.value.equals("</summary", ignoreCase = true)) return null
        val closer = compactEnd.findUnescaped(text, first.range.first) ?: return null
        if (closer.range.first >= lastLine.first) return null
        if (text.continuesTitle(closer.range.first, lastLine.last, containers)) return null
        return closer.range.last + 1
    }

    // After a complete section, code has its own delimiters. A continuation
    // must leave the exact closing backtick as text, even inside emphasis.
    private fun String.continuesTitle(closer: Int, tick: Int, containers: List<Node>): Boolean {
        if (indexOf("</summary", tick, ignoreCase = true) < 0) return false
        // Include the closer so the next line keeps its paragraph context.
        val paragraph =
            parseDisclosureParagraph(substring(closer), containers = containers).firstChild
                as? Paragraph ?: return false
        val offset = tick - closer
        var unmatchedTick = false
        var wrapper: String? = null
        paragraph.accept(
            object : DisclosureMarkerVisitor() {
                override fun visit(node: Text) {
                    if (node.sourceSpans.any { offset in it.inputRange }) unmatchedTick = true
                }

                override fun visit(node: HtmlInline) {
                    if (unmatchedTick && wrapper == null) wrapper = node.disclosureName
                }
            },
        )
        if (!unmatchedTick) return false
        if (wrapper != null) return wrapper.equals("</summary", ignoreCase = true)
        // A closing tag on its own line starts an HTML block.
        val block = paragraph.next as? HtmlBlock ?: return false
        val tag = disclosureTag.matchAt(block.literal.trimStart(), 0)?.value
        return tag.equals("</summary", ignoreCase = true)
    }

    fun recordTitleLiteralSpan(start: Int, first: SourceSpan, last: SourceSpan) {
        titleLiteralSpans.set(start + first.inputIndex, start + last.inputIndex + last.length)
    }

    fun recordTitleCodeLine(offset: Int) {
        titleCodeLines.add(offset)
    }

    fun inTitleLiteral(offset: Int) = titleLiteralSpans[offset]

    fun startsTitleCode(offset: Int) = offset in titleCodeLines

    fun hasTitleLiteralSpan(line: SourceSpan) =
        titleLiteralSpans.nextSetBit(line.inputIndex) in line.inputRange

    fun consider(offset: Int) {
        if (!replay) pending.add(offset)
    }

    fun considerCloser(line: SourceLine): Int? =
        line.content.trailingCloser()?.also {
            consider(checkNotNull(line.sourceSpan).inputIndex + it)
        }

    fun confirm(offset: Int) {
        if (replay) return
        pending.remove(offset)
        confirmed.add(offset)
    }

    fun blockContent(start: Int, line: String): String {
        if (isSplit(start, line)) return ""
        if ('<' !in line) return line
        val column =
            if (paragraphBreak.matchesAt(source, start)) 0 else line.trailingCloser() ?: return line
        val offset = start + column
        consider(offset)
        return if (accepts(offset)) line.substring(0, column) else line
    }

    // A complete block can end just before a marker. Parse only that suffix as
    // Markdown so tags inside the block itself never participate in pairing.
    fun parseSuffix(block: Node, parser: InlineParser) {
        if (replay || pending.isEmpty()) return
        val line = block.sourceSpans.lastOrNull() ?: return
        val text = source.substring(line.inputIndex, line.inputIndex + line.length)
        val start = text.trailingCloser() ?: return
        val suffix = SourceLine.of(text, line).substring(start, line.length)
        parser.parse(SourceLines.of(suffix), block)
    }

    fun inlineEnd(tag: HtmlInline): SourceSpan? {
        val span = tag.sourceSpans.singleOrNull() ?: return null
        var next = span.inputIndex + span.length
        while (next < source.length && source[next] != '\n' && source[next] != '\r') {
            if (!source[next].isWhitespace()) return null
            next++
        }
        return span.takeIf { accepts(it.inputIndex) }
    }

    // A bare reference destination can absorb the tag and take the next quoted
    // line as its title. Locate the address in the source to respect escapes.
    fun definitionCloser(block: LinkReferenceDefinition): Int? {
        if (replay || !block.destination.endsWith("</details>", ignoreCase = true)) return null
        val lines = block.sourceSpans
        val labelEnd = block.label.count { it == '\n' }
        val line = lines[labelEnd]
        val text = source.substring(line.inputIndex, line.inputIndex + line.length)
        val address = if (text.trimEnd().endsWith("]:")) lines[labelEnd + 1] else line
        return source.trailingCloser(address.inputIndex + address.length)
    }

    fun paragraphEnd(offset: Int): Int =
        paragraphBreak.find(source, offset)?.range?.first ?: source.length

    fun splitBefore(offset: Int) {
        splits.add(offset)
    }

    fun isSplit(start: Int, line: CharSequence) =
        replay && line.startsWith('/') && splits.binarySearch(start - 1) >= 0

    val needsReplay: Boolean
        get() = !replay && (pending.isNotEmpty() || splits.isNotEmpty())

    // Replace only the '<' of an inline closer to preserve the input offsets for Find.
    fun replayInput(): String {
        replay = true
        if (splits.isEmpty()) return source
        val input = StringBuilder(source)
        for (offset in splits) input[offset] = '\n'
        return input.toString()
    }

    // The code reader looks up the original line endings by line number.
    fun restoreLineNumbers(document: Node) {
        if (splits.isEmpty()) return
        document.accept(
            object : AbstractVisitor() {
                override fun visitChildren(parent: Node) {
                    val spans = parent.sourceSpans
                    val first = spans.firstOrNull()
                    if (first != null && first.inputIndex > splits.first()) {
                        val added = -splits.binarySearch(first.inputIndex) - 1
                        parent.sourceSpans = spans.map {
                            SourceSpan.of(
                                it.lineIndex - added,
                                it.columnIndex,
                                it.inputIndex,
                                it.length,
                            )
                        }
                    }
                    super.visitChildren(parent)
                }
            },
        )
    }
}

// A table may discard an extra cell or take in the next line. Raw HTML, on the other
// hand, owns every character up to its terminator. Offer only a suffix the block
// has released. Rejected candidates get their original text back on replay.
private class DisclosureEndParser(
    private val delegate: BlockParser,
    private val boundaries: DisclosureBoundaries,
    private val canEnd: () -> Boolean,
) : BlockParser by delegate {
    private var ended = false

    override fun addLine(line: SourceLine) {
        val column = boundaries.considerCloser(line) ?: return delegate.addLine(line)
        delegate.addLine(line.substring(0, column))
        ended = canEnd()
        // A literal marker can itself supply the '>' that finishes a declaration.
        // Preserve that decision here. Replay restores the complete literal line.
        if (!ended) delegate.addLine(line.substring(column, line.content.length))
    }

    override fun tryContinue(state: ParserState): BlockContinue? =
        if (!ended) delegate.tryContinue(state) else BlockContinue.none()

    override fun canHaveLazyContinuationLines() = !ended && delegate.canHaveLazyContinuationLines()

    override fun parseInlines(inlineParser: InlineParser) {
        delegate.parseInlines(inlineParser)
        if (ended) boundaries.parseSuffix(block, inlineParser)
    }
}

// Only top-level content can end a section. A definition still belongs to its
// original location until the footnote collector moves it.
private val MatchedBlockParser.inDisclosureScope: Boolean
    get() {
        val block = matchedBlockParser.block
        val scope = if (block is Paragraph || block is DisclosureLine) block.parent else block
        return scope is Document || (scope is FootnoteDefinition && scope.parent is Document)
    }

internal class DisclosureTables(private val boundaries: DisclosureBoundaries) :
    Parser.ParserExtension, BlockParserFactory {
    private val tables = TableBlockParser.Factory(TablesExtension.DEFAULT_MAX_CELLS)

    override fun extend(builder: Parser.Builder) {
        builder.customBlockParserFactory(this)
    }

    override fun tryStart(state: ParserState, matched: MatchedBlockParser): BlockStart? {
        val start = tables.tryStart(state, matched) as? BlockStartImpl ?: return BlockStart.none()
        if (!matched.inDisclosureScope) return start
        if (boundaries.considerCloser(matched.paragraphLines.lines.last()) != null)
            return BlockStart.none()
        val parser = DisclosureEndParser(start.blockParsers.single(), boundaries) { true }
        return BlockStart.of(parser).atIndex(start.newIndex).replaceParagraphLines(1)
    }
}

// Remain literal HTML until both ends and a label have been found at document level.
private class DisclosureLine(
    val line: SourceSpan,
    val opening: Boolean?,
    val label: SummaryLabel?,
    val closes: Boolean,
    text: String,
) : HtmlBlock() {
    init {
        literal = text
    }

    // Only for balancing tags in literal examples. Keep these nodes out of the document.
    var literalInlines: LiteralInlines? = null
}

private class LiteralInlines : CustomNode()

// Consume the title prefix and let CommonMark start the body at its original column.
private class DisclosureParser(
    private val node: DisclosureLine,
    private val end: Int,
    private val startsBody: Boolean = false,
) : AbstractBlockParser() {
    override fun getBlock() = node

    override fun isContainer() = startsBody

    override fun tryContinue(state: ParserState): BlockContinue? {
        val offset = checkNotNull(state.line.sourceSpan).inputIndex
        if (offset >= end) return BlockContinue.none()
        return BlockContinue.atIndex(minOf(end - offset, state.line.content.length))
    }
}

private fun MatchedBlockParser.withParser(parser: BlockParser) =
    object : MatchedBlockParser by this {
        override fun getMatchedBlockParser() = parser
    }

// Preserve the raw HTML prefix. Reinterpreting it as a paragraph would turn
// literal image and link examples into active Markdown.
private class HtmlBeforeCode(private val html: BlockParser, private val end: Int) :
    BlockParser by html {
    override fun tryContinue(state: ParserState): BlockContinue? =
        if (checkNotNull(state.line.sourceSpan).inputIndex == end) BlockContinue.none()
        else html.tryContinue(state)
}

// Lookahead starts after the container markers on the first line. Consume them
// on subsequent lines so they never count as indentation inside the paragraph.
private class TitleContainer(
    private val containers: List<Node>,
    private val onEnd: (Int) -> Unit,
) : AbstractBlockParser() {
    private val node = object : CustomBlock() {}

    override fun getBlock() = node

    override fun isContainer() = true

    override fun canContain(childBlock: Block) = true

    override fun tryContinue(state: ParserState): BlockContinue {
        val content = state.line.content.toString().containerContent(containers)
        if (content != null) return BlockContinue.atColumn(content.column)
        onEnd(checkNotNull(state.line.sourceSpan).inputIndex)
        return BlockContinue.finished()
    }
}

// Lookahead starts inside the paragraph that contains the wrapper.
internal fun disclosureParagraphStart(containers: List<Node>, onEnd: (Int) -> Unit = {}) =
    BlockParserFactory { state, _ ->
        val span = checkNotNull(state.line.sourceSpan)
        if (span.lineIndex != 0) return@BlockParserFactory BlockStart.none()
        val start = state.nextNonSpaceIndex
        if (containers.isEmpty()) BlockStart.of(ParagraphParser()).atIndex(start)
        else BlockStart.of(TitleContainer(containers, onEnd), ParagraphParser()).atIndex(start)
    }

// Parser state is local to a pass. Only the boundary decisions survive a replay.
internal class DisclosureBlockFactory(
    private val source: String,
    val boundaries: DisclosureBoundaries,
) : BlockParserFactory {
    private val htmlBlocks = HtmlBlockParser.Factory()
    private var inlineHtmlThrough = -1
    private var nextParagraph: Int? = null
    private val paragraphClosers = mutableSetOf<Int>()

    // Keep examples literal through the last title line. CommonMark supplies
    // just the content of a list item or quote and stops at its boundary.
    private inner class LiteralHeader(
        private val node: HtmlBlock,
        private val matched: MatchedBlockParser,
        header: SummaryHeader?,
    ) : AbstractBlockParser() {
        private val literal = StringBuilder()
        private val markerLines = SourceLines.empty()
        private var end = header?.end ?: -1

        override fun getBlock() = node

        override fun tryContinue(state: ParserState): BlockContinue? {
            val offset = checkNotNull(state.line.sourceSpan).inputIndex
            // A quoted tag can end the candidate in the middle of an inline code span.
            if (offset >= end && !boundaries.inTitleLiteral(offset - 1)) return BlockContinue.none()
            // A blank line already bounds a standalone HTML block. Let its parser
            // preserve the raw lines and release any subsequent code example.
            if (
                state.index == 0 &&
                    state.line.content.getOrNull(state.nextNonSpaceIndex) == '<' &&
                    boundaries.endsAtBlank(end) &&
                    htmlBlocks.tryStart(state, matched.withParser(DocumentBlockParser())) != null
            )
                return BlockContinue.none()
            // Only the remaining indentation inside the container can start code.
            if (!state.isBlank && state.indent >= 4 && markerLines.lines.last().content.isBlank())
                return BlockContinue.none()
            return BlockContinue.atIndex(state.index)
        }

        override fun addLine(line: SourceLine) {
            if (!markerLines.isEmpty) literal.append('\n')
            literal.append(line.content)
            // A list or quote can consume part of a tab. Keep the expanded spaces
            // for display, but count that tab once when locating inline markers.
            val span = line.sourceSpan
            val input =
                if (span != null && line.content.length > span.length)
                    SourceLine.of(line.content.takeLast(span.length), span)
                else line
            markerLines.addLine(input)
            // Another header can begin right after </summary> on this line.
            if (span == null) return
            val text = input.content
            while (end in span.inputRange) {
                val start = Characters.skipSpaceTab(text, end - span.inputIndex, text.length)
                val opening = openingTag.matchAt(text, start) ?: break
                end =
                    boundaries.summaryAt(span.inputIndex + opening.range.last + 1, matched)?.end
                        ?: break
            }
        }

        override fun closeBlock() {
            node.literal = literal.toString()
        }

        override fun parseInlines(inlineParser: InlineParser) {
            if (node !is DisclosureLine) return
            val inlines = LiteralInlines()
            inlineParser.parse(markerLines, inlines)
            node.literalInlines = inlines
        }
    }

    // Only a real inline tag at the end of a top-level block can close the section.
    fun finishBlock(tag: HtmlInline): Boolean {
        val block = tag.parent
        if (block.parent !is Document) return false
        val end = boundaries.inlineEnd(tag) ?: return false
        val line = block.sourceSpans.first { it.lineIndex == end.lineIndex }
        boundaries.confirm(end.inputIndex)
        // Letter-led lines cannot start blocks. Keep the split when the next
        // block needed a paragraph break so it starts the same way on replay.
        if (
            block is Paragraph &&
                tag.next == null &&
                Characters.isLetter(source, line.inputIndex) &&
                end.inputIndex !in paragraphClosers
        ) {
            (tag.previous as? BareConversationLink)?.terminate()
            block.sourceSpans =
                block.sourceSpans.dropLast(1) + line.subSpan(0, end.inputIndex - line.inputIndex)
            tag.unlink()
        } else boundaries.splitBefore(end.inputIndex)
        return true
    }

    // Indented code and lists starting above 1 cannot interrupt a paragraph.
    // Let them own their examples before pairing any tags on subsequent lines.
    private fun afterParagraph(state: ParserState, matched: MatchedBlockParser): BlockStart? {
        val before = checkNotNull(state.line.sourceSpan).inputIndex
        val end = source.trailingCloser(before) ?: return BlockStart.none()
        val next =
            if (state.indent >= 4)
                BlockStart.of(IndentedCodeBlockParser()).atColumn(state.column + 4)
            else
                ListBlockParser.Factory().tryStart(state, matched.withParser(DocumentBlockParser()))
                    ?: return BlockStart.none()
        // A reference definition consumes all paragraph lines. In that case
        // there is no inline context that could turn the marker into code.
        val lines = matched.paragraphLines.lines
        if (lines.isNotEmpty()) {
            val from = nextParagraph ?: return BlockStart.none()
            if (end >= from) {
                val to = boundaries.paragraphEnd(end)
                findParagraphClosers(checkNotNull(lines.first().sourceSpan).inputIndex, to)
                nextParagraph = to
            }
            if (end !in paragraphClosers) return BlockStart.none()
        }
        boundaries.consider(end)
        return next
    }

    // Read through the continuation once. A code span may cross this line but
    // cannot cross a blank line or another wrapper into a new paragraph.
    private fun findParagraphClosers(from: Int, to: Int) {
        val doc = parseDisclosureParagraph(source.substring(from, to))
        for (block in generateSequence(doc.firstChild) { it.next }) {
            if (block !is Paragraph) continue
            for (node in generateSequence(block.firstChild) { it.next }) {
                if (node is HtmlInline && closingTag.matches(node.literal)) {
                    node.sourceSpans.singleOrNull()?.let {
                        paragraphClosers.add(from + it.inputIndex)
                    }
                }
            }
        }
    }

    // CommonMark lets a standalone inline tag (type 7) start an HTML block only
    // outside a paragraph. Ask its parser so raw blocks and comments stay literal.
    private fun htmlStart(state: ParserState, matched: MatchedBlockParser): BlockStart? {
        val html =
            htmlBlocks.tryStart(state, matched) as? BlockStartImpl ?: return BlockStart.none()
        val paragraph = ParagraphParser()
        if (htmlBlocks.tryStart(state, matched.withParser(paragraph)) != null) {
            if (boundaries.replay) return html
            val raw = html.blockParsers.single()
            // Let CommonMark decide whether the prefix closed this block. A nonblank
            // line never terminates the HTML types that require a blank line.
            val parser = DisclosureEndParser(raw, boundaries) { raw.tryContinue(state) == null }
            return BlockStart.of(parser).atIndex(html.newIndex)
        }

        // A type 7 block would take everything up to the next blank line.
        // Leave confirmed code to CommonMark at its original position.
        val line = checkNotNull(state.line.sourceSpan)
        val paragraphStart = BlockStart.of(paragraph).atIndex(state.nextNonSpaceIndex)
        if (line.inputIndex > inlineHtmlThrough) {
            inlineHtmlThrough =
                source.scanBlockLines(line, boundaries) { offset, text ->
                    if (Characters.isBlank(text)) return html
                    if (boundaries.startsTitleCode(offset)) {
                        val prefix = HtmlBeforeCode(html.blockParsers.single(), offset)
                        return BlockStart.of(prefix).atIndex(html.newIndex)
                    }
                } ?: return html
        }
        return paragraphStart
    }

    override fun tryStart(state: ParserState, matchedBlockParser: MatchedBlockParser): BlockStart? {
        val start = state.nextNonSpaceIndex
        val line = state.line
        val span = checkNotNull(line.sourceSpan)
        val lineStart = span.inputIndex
        val matched = matchedBlockParser.matchedBlockParser.block
        // Releasing a paragraph continuation from raw HTML must not turn its
        // indentation into a new code block.
        if (
            state.indent >= 4 &&
                state.activeBlockParser is HtmlBeforeCode &&
                boundaries.hasTitleLiteralSpan(span)
        )
            return BlockStart.of(ParagraphParser()).atIndex(start)
        if (
            !boundaries.replay &&
                state.index == 0 &&
                matched is Paragraph &&
                matched.parent is Document &&
                (state.indent >= 4 || line.content.getOrNull(start)?.isDigit() == true)
        ) {
            return afterParagraph(state, matchedBlockParser)
        }
        if (boundaries.isSplit(lineStart, line.content)) {
            val end = DisclosureLine(span, null, null, true, "<" + line.content)
            return BlockStart.of(DisclosureParser(end, lineStart + span.length)).atIndex(start)
        }
        if (state.indent >= 4 || line.content.getOrNull(start) != '<') return BlockStart.none()
        if (!disclosureTag.matchesAt(line.content, start)) {
            return if (matchedBlockParser.inDisclosureScope) htmlStart(state, matchedBlockParser)
            else BlockStart.none()
        }
        // Isolate even unsupported wrappers. Their real tags still affect nesting, and
        // CommonMark's HTML block would otherwise take the following section with them.
        val literal = line.content.subSequence(start, line.content.length).trimEnd().toString()
        val opening = openingTag.matchAt(literal, 0)
        val afterOpening = opening?.value?.length ?: 0
        val header =
            boundaries.summaryAt(
                lineStart + start + afterOpening,
                matchedBlockParser.takeIf { state.index != 0 },
            )
        if (header?.end == source.length || !boundaries.accepts(lineStart))
            return BlockStart.of(LiteralHeader(HtmlBlock(), matchedBlockParser, header))
                .atIndex(start)
        val label = header?.label(source, span)
        val bodyStart = if (label != null) header.end else lineStart + start + afterOpening
        val multiline = bodyStart > lineStart + span.length
        val end =
            if (multiline)
                Characters.findLineBreak(source, bodyStart).let {
                    if (it < 0) source.length else it
                }
            else lineStart + span.length
        val tail = source.subSequence(bodyStart, end).trim()
        val closes = closingTag.matches(tail)
        val node =
            DisclosureLine(span, opening?.let { it.groups[1] != null }, label, closes, literal)
        val hasTail = !closes && tail.isNotEmpty()
        if (state.index == 0) nextParagraph = lineStart.takeIf { label != null && !closes }
        if (state.index != 0 || (label == null && hasTail))
            return BlockStart.of(LiteralHeader(node, matchedBlockParser, header)).atIndex(start)
        if (hasTail || multiline) boundaries.consider(lineStart)
        return BlockStart.of(DisclosureParser(node, bodyStart, hasTail))
            .atIndex(if (hasTail) minOf(bodyStart - lineStart, span.length) else start)
    }
}

// Keep body blocks as siblings. Count only the blocks still present after
// detaching definitions, but let the original note end a disclosure.
internal class DisclosureResolver(private val factory: DisclosureBlockFactory) :
    DisclosureMarkerVisitor() {
    private var depth = 0
    private var opener: DisclosureLine? = null
    private var header: DisclosureLine? = null
    private var bodySize = 0

    // A definition leaves the reading order when footnotes are collected. Inspect it
    // first, balancing examples even when a table cell holds just the opening tag.
    fun acceptNote(note: FootnoteDefinition) {
        if (depth == 0 || factory.boundaries.replay) return
        var nested = 0
        var end: Int? = null
        note.accept(
            object : DisclosureMarkerVisitor() {
                override fun visit(node: HtmlInline) {
                    if (end != null) return
                    if (node.disclosureName.equals("<details", ignoreCase = true)) nested++
                    if (!closingTag.matches(node.literal)) return
                    if (nested > 0) nested--
                    else if (node.parent.parent === note)
                        end = factory.boundaries.inlineEnd(node)?.inputIndex
                }

                override fun visit(node: LinkReferenceDefinition) {
                    if (end == null && nested == 0 && node.parent === note)
                        end = factory.boundaries.definitionCloser(node)
                }
            },
        )
        end?.let { close(note, it) }
    }

    fun accept(line: Node) {
        if (line !is DisclosureLine) {
            if (depth == 0) return
            bodySize++
            line.accept(this)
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
        if (line.closes) close(line)
    }

    override fun visit(node: LinkReferenceDefinition) {
        if (node.parent !is Document) return
        factory.boundaries.definitionCloser(node)?.let { close(node, it) }
    }

    override fun visit(node: HtmlBlock) {
        if (node is DisclosureLine) node.literalInlines?.accept(this) else visitChildren(node)
    }

    // Tags inside the body make it ambiguous. Balance them so a later sibling
    // cannot fold until the real outer closer has been reached.
    override fun visit(node: HtmlInline) {
        // A paragraph can extend past a confirmed closer. Only a wrapper at
        // the start of a literal line can open another group from depth zero.
        if (depth == 0 && node.parent !is LiteralInlines) return
        val tag = node.disclosureName ?: return
        if (factory.boundaries.inTitleLiteral(node.sourceSpans.first().inputIndex)) return
        when {
            tag.equals("<details", ignoreCase = true) -> open(null)
            tag.equals("</details", ignoreCase = true) -> close(node)
        }
        opener = null
    }

    private fun open(line: DisclosureLine?) {
        depth++
        opener = if (depth == 1) line else null
        header = null
    }

    private fun close(end: Node, split: Int? = null) {
        if (depth == 0) return
        depth--
        if (depth != 0) return

        val start = opener ?: return
        val title = header ?: return
        val label = title.label?.takeIf { it.literal.isNotBlank() } ?: return
        if (end is HtmlInline && !factory.finishBlock(end)) return
        if (split != null) factory.boundaries.splitBefore(split)
        val summary =
            MarkdownSummary(label, MarkdownDisclosure(checkNotNull(start.opening), bodySize))
        start.insertBefore(summary)
        start.consume()
        if (title !== start) title.consume()
        if (end is DisclosureLine && end !== title) {
            (end.previous?.lastChild as? BareConversationLink)?.terminate()
            end.consume()
        }
    }

    private fun DisclosureLine.consume() {
        factory.boundaries.confirm(line.inputIndex)
        unlink()
    }
}
