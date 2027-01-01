package ai.okou.android.chat

import java.util.IdentityHashMap
import org.commonmark.Extension
import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnotesExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Block
import org.commonmark.node.BlockQuote
import org.commonmark.node.CustomNode
import org.commonmark.node.Emphasis
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.SourceSpan
import org.commonmark.node.SourceSpans
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.parser.PostProcessor
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.block.BlockParserFactory
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.text.Characters

internal val conversationMarkdownStrikethroughExtension: Extension =
    StrikethroughExtension.builder().requireTwoTildes(true).build()

internal val conversationMarkdownTaskListExtension: Extension = TaskListItemsExtension.create()

internal val conversationMarkdownExtensions: List<Extension> =
    listOf(
        TablesExtension.create(),
        conversationMarkdownStrikethroughExtension,
        conversationMarkdownTaskListExtension,
    )

private val readingExtensions =
    conversationMarkdownExtensions +
        Parser.ParserExtension { it.customBlockParserFactory(NestedFootnoteFactory) } +
        FootnotesExtension.create()

private val cjkEmphasisInlineParserFactory =
    CjkDelimiterInlineParserFactory(includeStrikethrough = false)
private val cjkEmphasisAndStrikeInlineParserFactory =
    CjkDelimiterInlineParserFactory(includeStrikethrough = true)

internal class CachedCjkMarkdownParsers(
    private val extensions: List<Extension>,
    private val includeSourceSpans: IncludeSourceSpans,
    private val normalizeInlineHtml: Boolean = false,
    private val supportMath: Boolean = false,
) {
    private val supportsFootnotes = extensions.any { it is FootnotesExtension }
    private val standard: Parser by lazy { builder().build() }

    private val cjkEmphasis: Parser by lazy {
        builder()
            .customInlineContentParserFactory(cjkEmphasisInlineParserFactory)
            .postProcessor(CjkDelimiterPostProcessor)
            .build()
    }

    private val cjkEmphasisAndStrike: Parser by lazy {
        builder()
            .customInlineContentParserFactory(cjkEmphasisAndStrikeInlineParserFactory)
            .postProcessor(CjkDelimiterPostProcessor)
            .build()
    }

    private fun builder(
        sourceSpans: IncludeSourceSpans = includeSourceSpans,
        boundaries: DisclosureBoundaries? = null,
    ): Parser.Builder {
        val active =
            if (boundaries == null || boundaries.replay) extensions
            else extensions.map { if (it is TablesExtension) DisclosureTables(boundaries) else it }
        return Parser.builder().extensions(active).includeSourceSpans(sourceSpans).also {
            if (normalizeInlineHtml) it.customBlockParserFactory(ConversationLineBreakBlockFactory)
        }
    }

    fun parse(
        source: String,
        inlineParser: InlineContentParserFactory? = null,
        paragraphContext: BlockParserFactory? = null,
    ): Node {
        val repairCjk = mayNeedCjkEmphasisRepair(source)
        val parseMath = supportMath && source.mayContainMarkdownMath()
        val parseHtml = normalizeInlineHtml && '<' in source
        val sections =
            if (
                paragraphContext == null &&
                    parseHtml &&
                    source.contains("<details", ignoreCase = true)
            )
                DisclosureBoundaries(source)
            else null
        val mathTableEscapes = parseMath && "\\|" in source
        val parseNotes = supportsFootnotes && "[^" in source
        val checkLabels = parseNotes && source.mayHaveFootnoteInLabel()
        val spans =
            when {
                mathTableEscapes || sections != null -> IncludeSourceSpans.BLOCKS_AND_INLINES
                parseMath && includeSourceSpans == IncludeSourceSpans.NONE ->
                    IncludeSourceSpans.BLOCKS
                else -> includeSourceSpans
            }
        fun parserFor(input: String, disclosures: DisclosureBlockFactory?): Parser {
            val factory = paragraphContext ?: disclosures
            val boundaries = disclosures?.boundaries
            return when {
                parseMath || inlineParser != null || checkLabels || factory != null ->
                    builder(spans, boundaries)
                        .apply {
                            if (factory != null) customBlockParserFactory(factory)
                            if (parseMath) supportMath(input, boundaries)
                            if (checkLabels) inlineParserFactory(::FootnoteInlineParser)
                            if (inlineParser != null) customInlineContentParserFactory(inlineParser)
                            if (repairCjk) repairCjkDelimiters(source)
                        }
                        .build()
                !repairCjk -> standard
                "~~" in source -> cjkEmphasisAndStrike
                else -> cjkEmphasis
            }
        }

        fun parseDocument(input: String, boundaries: DisclosureBoundaries?): Node {
            val disclosures = boundaries?.let { DisclosureBlockFactory(input, it) }
            val document = parserFor(input, disclosures).parse(input)
            if (spans == IncludeSourceSpans.BLOCKS_AND_INLINES) {
                fixTaskListSourceSpans(document, source)
            }
            if (mathTableEscapes) restoreMathTableSource(document, source)
            if (parseHtml) normalizeSafeInlineHtml(document)
            if (disclosures == null && !parseNotes) return document
            val resolver = disclosures?.let { DisclosureResolver(it) }
            val notes = if (parseNotes) FootnoteCollector() else null
            // Keep the original order even when a definition removes its whole block.
            var child = document.firstChild
            while (child != null) {
                val block = child
                child = block.next
                if (block is FootnoteDefinition) resolver?.acceptNote(block)
                if (notes != null) block.accept(notes)
                if (block.parent != null) resolver?.accept(block)
            }
            if (notes != null && boundaries?.needsReplay != true)
                document.resolveFootnotes(notes.definitions)
            return document
        }

        fun parseSections(boundaries: DisclosureBoundaries?): Node {
            val document = parseDocument(source, boundaries)
            if (boundaries == null || !boundaries.needsReplay) return document
            return parseDocument(boundaries.replayInput(), boundaries)
                .also(boundaries::restoreLineNumbers)
        }

        val document = parseSections(sections)
        val resolved = sections?.withShortcutDefinitions(document) ?: return document
        return parseSections(resolved)
    }
}

private val historyMarkdownParsers =
    CachedCjkMarkdownParsers(
        readingExtensions,
        IncludeSourceSpans.NONE,
        normalizeInlineHtml = true,
        supportMath = true,
    )

private val codeMarkdownParsers =
    CachedCjkMarkdownParsers(
        readingExtensions,
        IncludeSourceSpans.BLOCKS,
        normalizeInlineHtml = true,
        supportMath = true,
    )

private val workspaceSearchMarkdownParsers =
    CachedCjkMarkdownParsers(
        readingExtensions,
        IncludeSourceSpans.BLOCKS_AND_INLINES,
        normalizeInlineHtml = true,
        supportMath = true,
    )

private val optionsPreviewMarkdownParsers =
    CachedCjkMarkdownParsers(
        conversationMarkdownExtensions,
        IncludeSourceSpans.BLOCKS_AND_INLINES,
        normalizeInlineHtml = false,
        supportMath = true,
    )

fun parseHistoryMarkdownDocument(source: String): Node = historyMarkdownParsers.parse(source)

fun parseCodeMarkdownDocument(source: String): Node = codeMarkdownParsers.parse(source)

// Inspect the original paragraph without discovering disclosure boundaries recursively.
internal fun parseDisclosureParagraph(
    source: String,
    containers: List<Node> = emptyList(),
): Node {
    val start = disclosureParagraphStart(containers)
    val document = workspaceSearchMarkdownParsers.parse(source, paragraphContext = start)
    return if (containers.isEmpty()) document else document.firstChild
}

fun parseWorkspaceSearchMarkdownDocument(source: String): Node =
    workspaceSearchMarkdownParsers.parse(source)

fun parseOptionsPreviewMarkdownDocument(source: String): Node =
    optionsPreviewMarkdownParsers.parse(source)

fun parseConversationMarkdownDocumentWithLinks(
    source: String,
    relativePrefixes: List<String> = emptyList(),
    normalizeInlineHtml: Boolean = true,
    allowUrlAfterIdeograph: Boolean = false,
): Node {
    val parsers =
        if (normalizeInlineHtml) workspaceSearchMarkdownParsers else optionsPreviewMarkdownParsers
    val links =
        ConversationMarkdownLinks(
            source,
            relativePrefixes,
            allowUrlAfterIdeograph,
        ) {
            parsers.parse(source)
        }
    return parsers.parse(source, links)
}

private fun Parser.Builder.supportMath(
    source: String,
    boundaries: DisclosureBoundaries?,
): Parser.Builder =
    customBlockParserFactory(MarkdownMathBlockParserFactory(source, boundaries))
        .customInlineContentParserFactory(MarkdownMathInlineParserFactory)

internal fun CharSequence.isEscaped(offset: Int): Boolean {
    var slash = offset
    while (slash > 0 && this[slash - 1] == '\\') slash--
    return (offset - slash) % 2 != 0
}

internal fun MatchedBlockParser.markdownContainers(): List<Node> =
    generateSequence<Node>(matchedBlockParser.block) { it.parent }
        .filter { it is BlockQuote || it is ListItem || it is FootnoteDefinition }
        .toList()
        .asReversed()

// Match the container prefixes before looking for a closer on a continuation line.
// A closing delimiter in a sibling cannot claim this block.
internal fun String.containerContent(containers: List<Node>): MarkdownLinePosition? {
    var cursor = MarkdownLinePosition(this, 0, 0)
    for (container in containers) {
        val nonSpace = cursor.skipIndent()
        cursor =
            when (container) {
                is BlockQuote -> {
                    if (nonSpace.column - cursor.column >= 4 || getOrNull(nonSpace.index) != '>')
                        return null
                    val after = nonSpace.advanceTo(nonSpace.column + 1)
                    if (getOrNull(after.index)?.let { it == ' ' || it == '\t' } == true)
                        after.advanceTo(after.column + 1)
                    else after
                }
                is ListItem,
                is FootnoteDefinition -> {
                    val indent =
                        if (container is ListItem) container.contentIndent ?: return null
                        else FootnoteIndent
                    if (nonSpace.index == length) nonSpace
                    else if (nonSpace.column - cursor.column >= indent)
                        cursor.advanceTo(cursor.column + indent)
                    else return null
                }
                else -> error("Unexpected Markdown container")
            }
    }
    return cursor
}

internal data class MarkdownLinePosition(val line: String, val index: Int, val column: Int) {
    fun skipIndent(): MarkdownLinePosition {
        var cursor = this
        while (line.getOrNull(cursor.index)?.let { it == ' ' || it == '\t' } == true) {
            cursor = cursor.advanceTo(cursor.nextColumn())
        }
        return cursor
    }

    fun advanceTo(target: Int): MarkdownLinePosition {
        var cursor = this
        while (cursor.column < target && cursor.index < line.length) {
            val next = cursor.nextColumn()
            if (next > target) return cursor.copy(column = target)
            cursor = cursor.copy(index = cursor.index + 1, column = next)
        }
        return cursor
    }

    private fun nextColumn(): Int = if (line[index] == '\t') column + 4 - column % 4 else column + 1
}

// Stop before the next disclosure marker and return its offset. A block parser can
// finish earlier (e.g. at a blank line for HTML or a matching delimiter for math).
internal inline fun String.scanBlockLines(
    first: SourceSpan,
    boundaries: DisclosureBoundaries?,
    visit: (Int, String) -> Unit,
): Int? {
    var end = first.inputIndex + first.length
    while (end < length) {
        val start = end + if (startsWith("\r\n", end)) 2 else 1
        end = Characters.findLineBreak(this, start).let { if (it < 0) length else it }
        val text = substring(start, end)
        val content = boundaries?.blockContent(start, text) ?: text
        if (text.isNotEmpty() && content.isEmpty()) return start
        visit(start, content)
        if (content.length != text.length) return start
    }
    return null
}

private fun Parser.Builder.repairCjkDelimiters(source: String): Parser.Builder =
    customInlineContentParserFactory(
            if ("~~" in source) cjkEmphasisAndStrikeInlineParserFactory
            else cjkEmphasisInlineParserFactory,
        )
        .postProcessor(CjkDelimiterPostProcessor)

fun Node.listItemContentBlocks(): Sequence<Node> =
    generateSequence(firstChild) { it.next }.filterNot { it is TaskListItemMarker }

fun Node.taskListCheckedState(): Boolean? = (firstChild as? TaskListItemMarker)?.isChecked

internal fun mayNeedCjkEmphasisRepair(source: String): Boolean {
    if ('*' !in source && "~~" !in source) return false
    var index = 0
    while (index < source.length) {
        val codePoint = Character.codePointAt(source, index)
        if (isCjkCodePoint(codePoint) || isCjkPunctuation(codePoint)) return true
        index += Character.charCount(codePoint)
    }
    return false
}

private fun isCjkCodePoint(codePoint: Int): Boolean =
    when (Character.UnicodeScript.of(codePoint)) {
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL -> true
        else -> false
    }

private fun isCjkPunctuation(codePoint: Int): Boolean =
    codePoint == 0x00B7 ||
        codePoint in 0x2010..0x2027 ||
        codePoint in 0x3000..0x303F ||
        codePoint in 0xFF00..0xFFEF

private val taskListPrefixRegex = Regex("""^\\?\[[xX\s]\\?]\s+""")

internal fun fixTaskListSourceSpans(document: Node, source: String): Node =
    TaskListSourceSpanPostProcessor(source).process(document)

/**
 * CommonMark's `TaskListItemPostProcessor` strips `[x] ` / `[ ] ` from the first `Text` node's
 * literal without updating `sourceSpans` and prepends a span-less `TaskListItemMarker`. Re-align
 * both nodes' `SourceSpan`s so search excerpts and editor styling stay offset-accurate.
 */
internal class TaskListSourceSpanPostProcessor(private val source: String) : PostProcessor {
    override fun process(node: Node): Node {
        node.accept(
            object : AbstractVisitor() {
                override fun visit(listItem: ListItem) {
                    val marker = listItem.firstChild as? TaskListItemMarker
                    val paragraph = marker?.next as? Paragraph
                    val firstText = paragraph?.firstChild as? Text
                    if (marker != null && firstText != null) {
                        alignTaskListSpans(marker, firstText)
                    }
                    visitChildren(listItem)
                }
            },
        )
        return node
    }

    private fun alignTaskListSpans(marker: TaskListItemMarker, firstText: Text) {
        val spans = firstText.sourceSpans
        val firstSpan = spans.firstOrNull() ?: return
        val start = firstSpan.inputIndex
        val end = start + firstSpan.length
        if (start < 0 || end > source.length) return
        val prefixLength =
            taskListPrefixRegex.find(source.substring(start, end))?.value?.length ?: return
        if (prefixLength <= 0 || prefixLength > firstSpan.length) return
        marker.sourceSpans = listOf(firstSpan.subSpan(0, prefixLength))
        val remaining =
            if (prefixLength < firstSpan.length) {
                buildList(spans.size) {
                    add(firstSpan.subSpan(prefixLength))
                    for (index in 1 until spans.size) add(spans[index])
                }
            } else {
                spans.drop(1)
            }
        firstText.sourceSpans = remaining
        if (firstText.literal.isEmpty() && remaining.isEmpty()) {
            firstText.unlink()
        }
    }
}

private class CjkDelimiter(
    val marker: Char,
    val originalLength: Int,
    var length: Int,
    val canOpen: Boolean,
    val canClose: Boolean,
) : CustomNode()

private class CjkDelimiterInlineParserFactory(private val includeStrikethrough: Boolean) :
    InlineContentParserFactory {
    private val triggers = if (includeStrikethrough) setOf('*', '~') else setOf('*')

    override fun getTriggerCharacters(): Set<Char> = triggers

    override fun create(): InlineContentParser = InlineContentParser { state ->
        val scanner = state.scanner()
        val marker = scanner.peek()
        if (marker != '*' && (!includeStrikethrough || marker != '~')) {
            return@InlineContentParser ParsedInline.none()
        }
        val before = scanner.peekPreviousCodePoint().let { if (it == 0) '\n'.code else it }
        val start = scanner.position()
        val count = scanner.matchMultiple(marker)
        if (marker == '~' && count != 2) {
            scanner.setPosition(start)
            return@InlineContentParser ParsedInline.none()
        }
        val after = scanner.peekCodePoint().let { if (it == 0) '\n'.code else it }
        val (canOpen, canClose) = computeCjkDelimiterFlanking(before, after)
        ParsedInline.of(
            CjkDelimiter(marker, count, count, canOpen, canClose),
            scanner.position(),
        )
    }
}

private fun computeCjkDelimiterFlanking(before: Int, after: Int): Pair<Boolean, Boolean> {
    val beforeIsWhitespace = before == '\n'.code || Characters.isWhitespaceCodePoint(before)
    val afterIsWhitespace = after == '\n'.code || Characters.isWhitespaceCodePoint(after)
    val beforeIsPunctuation = Characters.isPunctuationCodePoint(before)
    val afterIsPunctuation = Characters.isPunctuationCodePoint(after)

    val standardLeft =
        !afterIsWhitespace && (!afterIsPunctuation || beforeIsWhitespace || beforeIsPunctuation)
    val standardRight =
        !beforeIsWhitespace && (!beforeIsPunctuation || afterIsWhitespace || afterIsPunctuation)

    val cjkLeft =
        !afterIsWhitespace &&
            afterIsPunctuation &&
            !beforeIsWhitespace &&
            !beforeIsPunctuation &&
            (isCjkCodePoint(before) || isCjkPunctuation(after))
    val cjkRight =
        !beforeIsWhitespace &&
            beforeIsPunctuation &&
            !afterIsWhitespace &&
            !afterIsPunctuation &&
            (isCjkCodePoint(after) || isCjkPunctuation(before))

    return (standardLeft || cjkLeft) to (standardRight || cjkRight)
}

private const val MaxCjkInlineNesting = 100

private object CjkDelimiterPostProcessor : PostProcessor {
    private class Entry(
        val node: CjkDelimiter,
        val order: Int,
        var prev: Entry? = null,
        var next: Entry? = null,
    )

    private data class OpenerBottomKey(
        val marker: Char,
        val lengthMod3: Int,
        val canOpen: Boolean,
    )

    override fun process(node: Node): Node {
        processContainer(node)
        return node
    }

    private fun processContainer(parent: Node): Int {
        var child = parent.firstChild
        var head: Entry? = null
        var tail: Entry? = null
        var nextOrder = 0
        var maxChildDepth = 0
        var nestingDepths: IdentityHashMap<Node, Int>? = null
        while (child != null) {
            val next = child.next
            if (child.firstChild != null) {
                val depth = processContainer(child)
                if (child !is Block) {
                    val containerDepth = depth + 1
                    (nestingDepths ?: IdentityHashMap<Node, Int>().also { nestingDepths = it })[
                        child] = containerDepth
                    if (containerDepth > maxChildDepth) maxChildDepth = containerDepth
                }
            }
            if (child is CjkDelimiter) {
                val entry = Entry(child, order = nextOrder++, prev = tail)
                if (tail != null) tail.next = entry else head = entry
                tail = entry
            }
            child = next
        }
        if (head == null) return if (parent is Block) 0 else maxChildDepth

        val depths = nestingDepths ?: IdentityHashMap()
        val openersBottom = mutableMapOf<OpenerBottomKey, Int>()
        var closer: Entry? = head
        while (closer != null) {
            if (!closer.node.canClose) {
                closer = closer.next
                continue
            }
            val closerNode = closer.node
            val key =
                OpenerBottomKey(
                    closerNode.marker,
                    closerNode.originalLength % 3,
                    closerNode.canOpen,
                )
            val bottomOrder = openersBottom[key] ?: -1
            var opener = closer.prev
            var scanEnd: Node = closerNode
            var maxInnerDepth = 0
            var matched: Entry? = null
            while (opener != null && opener.order > bottomOrder) {
                maxInnerDepth =
                    maxOf(maxInnerDepth, nestingDepthOfSiblings(opener.node.next, scanEnd, depths))
                scanEnd = opener.node
                if (maxInnerDepth >= MaxCjkInlineNesting) break
                val openerNode = opener.node
                if (
                    openerNode.marker == closerNode.marker &&
                        openerNode.canOpen &&
                        canMatchDelimiters(openerNode, closerNode)
                ) {
                    matched = opener
                    break
                }
                opener = opener.prev
            }

            if (matched == null) {
                closer.prev?.let { prev -> openersBottom[key] = maxOf(bottomOrder, prev.order) }
                val nextCloser = closer.next
                if (!closerNode.canOpen) {
                    head = removeEntry(head, closer)
                }
                closer = nextCloser
                continue
            }

            val openerNode = matched.node
            val useDelims =
                if (openerNode.marker == '~') 2
                else if (openerNode.length >= 2 && closerNode.length >= 2) 2 else 1

            val openerUsedSpan = takeTrailingSpan(openerNode, useDelims)
            val closerUsedSpan = takeLeadingSpan(closerNode, useDelims)
            val wrapper: Node =
                when {
                    openerNode.marker == '~' -> Strikethrough("~~")
                    useDelims == 2 -> StrongEmphasis("**")
                    else -> Emphasis("*")
                }

            val spans = SourceSpans()
            openerUsedSpan?.let { spans.addAll(listOf(it)) }
            var current = openerNode.next
            while (current != null && current !== closerNode) {
                val nextNode = current.next
                val moved =
                    if (current is CjkDelimiter) {
                        val literal = current.toLiteralText()
                        current.unlink()
                        literal
                    } else {
                        current
                    }
                wrapper.appendChild(moved)
                spans.addAll(moved.sourceSpans)
                current = nextNode
            }
            closerUsedSpan?.let { spans.addAll(listOf(it)) }
            wrapper.sourceSpans = spans.sourceSpans
            mergeAdjacentTextChildren(wrapper)
            openerNode.insertAfter(wrapper)
            val wrapperDepth = maxInnerDepth + 1
            depths[wrapper] = wrapperDepth
            if (wrapperDepth > maxChildDepth) maxChildDepth = wrapperDepth

            removeEntriesBetween(matched, closer)
            openerNode.length -= useDelims
            closerNode.length -= useDelims

            if (openerNode.length == 0) {
                openerNode.unlink()
                head = removeEntry(head, matched)
            }
            if (closerNode.length == 0) {
                val nextCloser = closer.next
                closerNode.unlink()
                head = removeEntry(head, closer)
                closer = nextCloser
            }
        }

        // Convert any remaining unmatched CjkDelimiter children back to literal Text nodes.
        var remaining = parent.firstChild
        while (remaining != null) {
            val next = remaining.next
            if (remaining is CjkDelimiter) {
                val text = remaining.toLiteralText()
                remaining.insertBefore(text)
                remaining.unlink()
            }
            remaining = next
        }
        mergeAdjacentTextChildren(parent)
        return if (parent is Block) 0 else maxChildDepth
    }

    private fun nestingDepthOfSiblings(
        first: Node?,
        exclusiveEnd: Node,
        depths: IdentityHashMap<Node, Int>,
    ): Int {
        var maxDepth = 0
        var current = first
        while (current != null && current !== exclusiveEnd) {
            val depth = depths[current] ?: 0
            if (depth > maxDepth) maxDepth = depth
            current = current.next
        }
        return maxDepth
    }

    private fun canMatchDelimiters(opener: CjkDelimiter, closer: CjkDelimiter): Boolean {
        if (opener.marker == '~') return opener.length == 2 && closer.length == 2
        // CommonMark rule of 3 for `*` delimiters.
        if (
            (opener.canClose || closer.canOpen) &&
                closer.originalLength % 3 != 0 &&
                (opener.originalLength + closer.originalLength) % 3 == 0
        ) {
            return false
        }
        return true
    }

    private fun takeTrailingSpan(node: CjkDelimiter, count: Int): SourceSpan? {
        val span =
            node.sourceSpans.singleOrNull()?.takeIf { it.length == node.length } ?: return null
        val split = node.length - count
        val taken = span.subSpan(split, node.length)
        node.sourceSpans = if (split > 0) listOf(span.subSpan(0, split)) else emptyList()
        return taken
    }

    private fun takeLeadingSpan(node: CjkDelimiter, count: Int): SourceSpan? {
        val span =
            node.sourceSpans.singleOrNull()?.takeIf { it.length == node.length } ?: return null
        val taken = span.subSpan(0, count)
        node.sourceSpans = if (count < node.length) listOf(span.subSpan(count)) else emptyList()
        return taken
    }

    private fun CjkDelimiter.toLiteralText(): Text =
        Text(marker.toString().repeat(length)).also { it.sourceSpans = sourceSpans }

    private fun removeEntry(head: Entry?, entry: Entry): Entry? {
        val prev = entry.prev
        val next = entry.next
        if (prev != null) prev.next = next
        if (next != null) next.prev = prev
        entry.prev = null
        entry.next = null
        return if (entry === head) next else head
    }

    private fun removeEntriesBetween(opener: Entry, closer: Entry) {
        var current = opener.next
        while (current != null && current !== closer) {
            val next = current.next
            current.prev = null
            current.next = null
            current = next
        }
        opener.next = closer
        closer.prev = opener
    }

    private fun mergeAdjacentTextChildren(parent: Node) {
        var current = parent.firstChild
        while (current != null) {
            val next = current.next
            if (current is Text && next is Text) {
                val mergedLiteral = StringBuilder(current.literal)
                val mergedSpans = SourceSpans()
                mergedSpans.addAll(current.sourceSpans)
                var cursor: Node? = next
                while (cursor is Text) {
                    val after = cursor.next
                    mergedLiteral.append(cursor.literal)
                    mergedSpans.addAll(cursor.sourceSpans)
                    cursor.unlink()
                    cursor = after
                }
                current.literal = mergedLiteral.toString()
                current.sourceSpans = mergedSpans.sourceSpans
                current = cursor
            } else {
                current = next
            }
        }
    }
}
