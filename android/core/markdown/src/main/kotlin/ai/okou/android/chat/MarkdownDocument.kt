package ai.okou.android.chat

import ai.okou.android.OkouMonoFontFamily
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.em
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.Document
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text as MarkdownText
import org.commonmark.node.ThematicBreak

class MarkdownArtifactMatch<out T : Any>(
    val identityKey: String,
    val defaultTitle: String,
    val card: (title: String) -> T,
    val isImage: Boolean,
    val mayRenderInlineMedia: Boolean,
    val readOnlyFallbackLabel: String? = null,
    val isMedia: Boolean = isImage,
)

/** Insert the card after the written instructions even when the link occupies a paragraph. */
interface MarkdownActionAfterLabel

class MarkdownParseHooks(
    val parseArtifact: ((String) -> MarkdownArtifactMatch<*>?)? = null,
    val classifyAction: ((destination: String, inTable: Boolean, link: Node) -> Any?)? = null,
    val standaloneParagraphAction: ((destination: String) -> Any?)? = null,
    val resolveRootQuery: ((String) -> String?)? = null,
    val resolveInlineImage: ((String) -> String?)? = null,
    val linkLabelsOnly: Boolean = false,
    val inlineMediaLinks: Boolean = false,
    val optionsFence: ((json: String, index: Int) -> MarkdownContent?)? = null,
) {
    internal val hasActions: Boolean
        get() = classifyAction != null || standaloneParagraphAction != null
}

class MarkdownCopyHooks(
    val imageLabel: String,
    val authorizedNames: Map<String, String> = emptyMap(),
    val formatTarget: (source: String, outer: String?) -> String? = { _, _ -> null },
)

private class MarkdownCopyTracker(val hooks: MarkdownCopyHooks, val htmlPreview: Boolean) {
    var lastContentEnd: Int = 0
    val markers = mutableListOf<Pair<Int, String>>()

    fun finish(text: String): String {
        // Remove block spacing while retaining explicit line breaks and empty table cells.
        val end = maxOf(text.indexOfLast { it != '\n' } + 1, lastContentEnd)
        if (markers.isEmpty()) return text.substring(0, end)
        return buildString {
            var offset = 0
            for ((start, marker) in markers) {
                if (start >= end) break
                append(text, offset, start)
                append(marker)
                offset = start
            }
            append(text, offset, end)
        }
    }
}

// Keep actions bound to the visible parse while a newer streamed layout is being prepared.
class MarkdownSource(
    val text: String,
    val timeFormat: MarkdownTimeFormat?,
    showCode: Boolean,
) {
    internal val lineEndings = if (showCode) lazy { text.markdownLineEndings() } else null
}

sealed interface MarkdownBlock {
    val startsWithCard: Boolean
        get() = false

    val endsWithCard: Boolean
        get() = false

    fun startsWithVisibleCard(showArtifactCards: Boolean): Boolean =
        showArtifactCards && startsWithCard

    fun endsWithVisibleCard(showArtifactCards: Boolean): Boolean = showArtifactCards && endsWithCard

    fun isStandaloneCardOnly(showArtifactCards: Boolean, showInlineImages: Boolean): Boolean = false

    data class Paragraph(
        val content: MarkdownContent,
        val heading: Int,
        val disclosure: MarkdownDisclosure? = null,
    ) : MarkdownBlock {
        val text
            get() = content.text

        val cards
            get() = content.cards

        override val startsWithCard = startsWithInsert(content.cards)
        override val endsWithCard = endsWithInsert(content.cards)

        private val startsWithAction = startsWithInsert(content.actions)
        private val endsWithAction = endsWithInsert(content.actions)

        override fun startsWithVisibleCard(showArtifactCards: Boolean): Boolean =
            startsWithAction || (showArtifactCards && startsWithCard)

        override fun endsWithVisibleCard(showArtifactCards: Boolean): Boolean =
            endsWithAction || (showArtifactCards && endsWithCard)

        override fun isStandaloneCardOnly(
            showArtifactCards: Boolean,
            showInlineImages: Boolean,
        ): Boolean {
            val images = content.images.takeIf { showInlineImages }.orEmpty()
            val visibleCards = content.cards.takeIf { showArtifactCards }.orEmpty()
            val inserts = images + visibleCards + content.actions
            val single = inserts.singleOrNull() ?: return false
            return (single is MarkdownInsert.Card || single is MarkdownInsert.Action) &&
                isStandaloneCardWrapper(
                    text.text.substring(0, single.start),
                    text.text.substring(single.end),
                )
        }

        private fun isStandaloneWrapped(insert: MarkdownInsert): Boolean =
            content.images.isEmpty() &&
                (content.cards.size + content.actions.size) == 1 &&
                isStandaloneCardWrapper(
                    text.text.substring(0, insert.start),
                    text.text.substring(insert.end),
                )

        private fun startsWithInsert(inserts: List<MarkdownInsert>): Boolean {
            val first = inserts.firstOrNull() ?: return false
            if (isStandaloneWrapped(first)) return true
            if (first is MarkdownInsert.Action && first.retainsLabel) return false
            val firstContent = text.text.indexOfFirst { !it.isWhitespace() }
            return firstContent < 0 || firstContent >= first.start
        }

        private fun endsWithInsert(inserts: List<MarkdownInsert>): Boolean {
            val last = inserts.lastOrNull() ?: return false
            return text.text.indexOfLast { !it.isWhitespace() } < last.end ||
                isStandaloneWrapped(last)
        }
    }

    data class Table(
        val rows: List<List<MarkdownCell>>,
        val source: MarkdownSource,
    ) : MarkdownBlock {
        // A short table usually fits in the viewport and its drag buffer. Avoid
        // a lazy layout per table in replies with many small grids.
        val windowRows: Boolean
            get() = rows.size > 16
    }

    data class Code(val source: ConversationCodeSource, val htmlPreview: Boolean = false) :
        MarkdownBlock

    data class Math(val formula: MathFormula, val fenced: Boolean = false) : MarkdownBlock

    data object Divider : MarkdownBlock

    data class Quote(val blocks: List<MarkdownBlock>) : MarkdownBlock {
        override val startsWithCard = blocks.firstOrNull()?.startsWithCard == true
        override val endsWithCard = blocks.lastOrNull()?.endsWithCard == true

        override fun startsWithVisibleCard(showArtifactCards: Boolean): Boolean =
            blocks.firstOrNull()?.startsWithVisibleCard(showArtifactCards) == true

        override fun endsWithVisibleCard(showArtifactCards: Boolean): Boolean =
            blocks.lastOrNull()?.endsWithVisibleCard(showArtifactCards) == true

        override fun isStandaloneCardOnly(
            showArtifactCards: Boolean,
            showInlineImages: Boolean,
        ): Boolean =
            blocks.singleOrNull()?.isStandaloneCardOnly(showArtifactCards, showInlineImages) == true
    }

    data class ListItems(val items: List<MarkdownListItem>) : MarkdownBlock {
        override val startsWithCard = items.firstOrNull()?.startsWithCard == true
        override val endsWithCard = items.lastOrNull()?.endsWithCard == true

        override fun startsWithVisibleCard(showArtifactCards: Boolean): Boolean =
            items.firstOrNull()?.startsWithVisibleCard(showArtifactCards) == true

        override fun endsWithVisibleCard(showArtifactCards: Boolean): Boolean =
            items.lastOrNull()?.endsWithVisibleCard(showArtifactCards) == true
    }
}

sealed interface MarkdownInsert {
    val start: Int
    val end: Int
    val isCardInsert: Boolean
        get() = this is Card || this is Action

    data class Card(
        override val start: Int,
        override val end: Int,
        val payload: Any,
        val inlineKey: String? = null,
    ) : MarkdownInsert

    data class Action(
        override val start: Int,
        override val end: Int,
        val payload: Any,
        val retainsLabel: Boolean = false,
    ) : MarkdownInsert

    data class Image(
        override val start: Int,
        override val end: Int,
        val ordinal: Int,
        val source: String?,
        val description: String,
        val outerLink: String?,
        val title: String? = null,
    ) : MarkdownInsert
}

// The document deduplicates across blocks. Each block binds only its own rendered labels.
private class MarkdownCards(private val seen: MutableSet<String>) {
    private val ranges = mutableListOf<AnnotatedString.Range<MarkdownArtifactMatch<*>>>()

    fun add(
        artifact: MarkdownArtifactMatch<*>,
        start: Int,
        end: Int = start + artifact.defaultTitle.length,
    ): Boolean {
        if (!seen.add(artifact.identityKey)) return false
        ranges.add(AnnotatedString.Range(artifact, start, end))
        return true
    }

    fun resolve(text: String): List<MarkdownInsert.Card> = ranges.mapNotNull { range ->
        // Headings trim trailing newlines, including ones inside the last link label.
        if (range.start >= text.length) return@mapNotNull null
        val end = minOf(range.end, text.length)
        val title = text.substring(range.start, end)
        MarkdownInsert.Card(range.start, end, range.item.card(title))
    }
}

data class MarkdownContent(
    val text: AnnotatedString,
    val images: List<MarkdownInsert.Image> = emptyList(),
    val actions: List<MarkdownInsert.Action> = emptyList(),
    val cards: List<MarkdownInsert.Card> = emptyList(),
) {
    fun startsWithImage() = images.firstOrNull()?.start?.let { text.take(it).isBlank() } == true

    fun endsWithImage() = images.lastOrNull()?.end?.let { text.drop(it).isBlank() } == true

    fun visibleFindSlice(sliceStart: Int = 0, sliceEnd: Int = text.length): String {
        if (actions.isEmpty()) {
            if (
                sliceStart == 0 &&
                    sliceEnd == text.length &&
                    images.isEmpty() &&
                    cards.size == 1 &&
                    isStandaloneCardWrapper(
                        text.text.substring(0, cards[0].start),
                        text.text.substring(cards[0].end),
                    )
            ) {
                return text.text.substring(cards[0].start, cards[0].end)
            }
            return text.text.substring(sliceStart, sliceEnd)
        }
        if (
            sliceStart == 0 &&
                sliceEnd == text.length &&
                actions.size == 1 &&
                images.isEmpty() &&
                cards.isEmpty() &&
                isStandaloneCardWrapper(
                    text.text.substring(0, actions[0].start),
                    text.text.substring(actions[0].end),
                )
        ) {
            return ""
        }
        return buildString(sliceEnd - sliceStart) {
            var cursor = sliceStart
            for (action in actions) {
                if (action.retainsLabel) continue
                if (action.end <= cursor) continue
                if (action.start >= sliceEnd) break
                val cutStart = action.start.coerceIn(cursor, sliceEnd)
                if (cursor < cutStart) append(text.text, cursor, cutStart)
                cursor = action.end.coerceAtMost(sliceEnd)
            }
            if (cursor < sliceEnd) append(text.text, cursor, sliceEnd)
        }
    }
}

data class MarkdownCell(
    val content: MarkdownContent,
    val alignment: TextAlign,
)

data class MarkdownFootnote(val label: String, val references: Int)

data class MarkdownListItem(
    val marker: String,
    val blocks: List<MarkdownBlock>,
    val taskChecked: Boolean? = null,
    val footnote: MarkdownFootnote? = null,
) {
    val startsWithCard = blocks.firstOrNull()?.startsWithCard == true
    val endsWithCard = blocks.lastOrNull()?.endsWithCard == true

    fun startsWithVisibleCard(showArtifactCards: Boolean): Boolean =
        blocks.firstOrNull()?.startsWithVisibleCard(showArtifactCards) == true

    fun endsWithVisibleCard(showArtifactCards: Boolean): Boolean =
        blocks.lastOrNull()?.endsWithVisibleCard(showArtifactCards) == true
}

data class MarkdownFindPassage(
    val block: Int,
    val text: String,
    val imagePath: String? = null,
)

internal fun isStandaloneCardWrapper(before: String, after: String): Boolean {
    var left = before.trim()
    var right = after.trim()
    while (
        left.isNotEmpty() && right.isNotEmpty() && bareUrlWrappers[left.first()] == right.last()
    ) {
        left = left.drop(1).trimStart()
        right = right.dropLast(1).trimEnd()
    }
    return left.isEmpty() && right.isEmpty()
}

internal fun MarkdownBlock.startsWithImage(): Boolean =
    when (this) {
        is MarkdownBlock.Paragraph -> content.startsWithImage()
        is MarkdownBlock.Quote -> blocks.firstOrNull()?.startsWithImage() == true
        is MarkdownBlock.ListItems ->
            items.firstOrNull()?.blocks?.firstOrNull()?.startsWithImage() == true
        is MarkdownBlock.Code,
        is MarkdownBlock.Math,
        is MarkdownBlock.Divider,
        is MarkdownBlock.Table -> false
    }

internal fun MarkdownBlock.endsWithImage(): Boolean =
    when (this) {
        is MarkdownBlock.Paragraph -> content.endsWithImage()
        is MarkdownBlock.Quote -> blocks.lastOrNull()?.endsWithImage() == true
        is MarkdownBlock.ListItems ->
            items.lastOrNull()?.blocks?.lastOrNull()?.endsWithImage() == true
        is MarkdownBlock.Code,
        is MarkdownBlock.Math,
        is MarkdownBlock.Divider,
        is MarkdownBlock.Table -> false
    }

fun List<MarkdownBlock>.indexedImages(
    prefix: String = "",
): Sequence<Pair<String, MarkdownInsert.Image>> =
    asSequence().flatMapIndexed { index, block -> block.indexedImages("$prefix$index") }

fun List<MarkdownBlock>.galleryInserts(
    links: (String, MarkdownContent) -> List<MarkdownInsert.Card> = { _, _ -> emptyList() },
): Sequence<Pair<String, MarkdownInsert>> =
    asSequence().flatMapIndexed { index, block ->
        block.indexedContents(index.toString()).flatMap { (path, content) ->
            (content.images + content.cards + links(path, content))
                .sortedBy { it.start }
                .asSequence()
                .map { path to it }
        }
    }

fun List<MarkdownBlock>.availableBlockPath(path: String): String? {
    val root = path.substringBefore('/')
    val block = root.toIntOrNull()?.let { getOrNull(it) } ?: return null
    return if (
        path == root ||
            block.indexedContents(root).any { (key, _) -> key == path } ||
            codeAt(path) != null
    )
        path
    else root
}

fun List<MarkdownBlock>.codeAt(path: String): MarkdownBlock.Code? {
    val index = path.substringBefore('/').toIntOrNull() ?: return null
    val rest = path.substringAfter('/', "")
    return when (val block = getOrNull(index)) {
        is MarkdownBlock.Code -> block.takeIf { rest.isEmpty() }
        is MarkdownBlock.Quote -> block.blocks.codeAt(rest)
        is MarkdownBlock.ListItems ->
            rest.substringBefore('/').toIntOrNull()?.let { item ->
                block.items.getOrNull(item)?.blocks?.codeAt(rest.substringAfter('/', ""))
            }
        else -> null
    }
}

fun List<MarkdownBlock>.hasHtmlPreview(): Boolean = any { block ->
    when (block) {
        is MarkdownBlock.Code -> block.htmlPreview
        is MarkdownBlock.Quote -> block.blocks.hasHtmlPreview()
        is MarkdownBlock.ListItems -> block.items.any { it.blocks.hasHtmlPreview() }
        else -> false
    }
}

private fun MarkdownBlock.indexedImages(
    path: String,
): Sequence<Pair<String, MarkdownInsert.Image>> =
    indexedContents(path).flatMap { (key, content) ->
        content.images.asSequence().map { "$key/${it.ordinal}" to it }
    }

private fun MarkdownBlock.indexedContents(
    path: String,
    forFind: Boolean = false,
): Sequence<Pair<String, MarkdownContent>> =
    when (this) {
        is MarkdownBlock.Paragraph -> sequenceOf(path to content)
        is MarkdownBlock.Math -> sequenceOf(path to MarkdownContent(AnnotatedString(formula.raw)))
        is MarkdownBlock.Code ->
            if (forFind && htmlPreview)
                sequenceOf(path to MarkdownContent(AnnotatedString(findText())))
            else emptySequence()
        is MarkdownBlock.Divider -> emptySequence()
        is MarkdownBlock.Quote ->
            blocks.asSequence().flatMapIndexed { index, block ->
                block.indexedContents("$path/$index", forFind)
            }
        is MarkdownBlock.ListItems ->
            items.asSequence().flatMapIndexed { itemIndex, item ->
                item.blocks.asSequence().flatMapIndexed { blockIndex, child ->
                    child.indexedContents("$path/$itemIndex/$blockIndex", forFind)
                }
            }
        is MarkdownBlock.Table ->
            if (rows.firstOrNull()?.isNotEmpty() == true) {
                rows.asSequence().flatMapIndexed { index, row ->
                    row.asSequence().mapIndexed { column, cell ->
                        "$path/$index/$column" to cell.content
                    }
                }
            } else emptySequence()
    }

internal fun MarkdownBlock.hasFootnoteReference(target: String): Boolean =
    indexedContents("").any { (_, content) ->
        val text = content.text
        text.getStringAnnotations(MarkdownFootnoteAnnotation, 0, text.length).any {
            it.item == target
        }
    }

/** Checks the actions that survived Markdown parsing, including those in lists and quotes. */
fun List<MarkdownBlock>.hasAction(predicate: (MarkdownInsert.Action) -> Boolean): Boolean =
    any { block ->
        block.indexedContents("").any { (_, content) -> content.actions.any(predicate) }
    }

fun List<MarkdownBlock>.hasRenderedLinkFocusKey(
    messageBlock: String,
    targetKey: String,
    hasActionFocusKey: (MarkdownInsert.Action, String) -> Boolean = { _, _ -> false },
): Boolean =
    asSequence()
        .flatMapIndexed { index, block -> block.indexedContents("$messageBlock/$index") }
        .any { (prefix, content) ->
            content.actions.any { hasActionFocusKey(it, "$prefix/${it.start}") } ||
                content.text.inlineLinks(prefix).any { it.focusKey == targetKey }
        }

fun MarkdownBlock.cardInserts(): Sequence<MarkdownInsert.Card> =
    when (this) {
        is MarkdownBlock.Paragraph -> cards.asSequence()
        is MarkdownBlock.ListItems ->
            items.asSequence().flatMap { item ->
                item.blocks.asSequence().flatMap { it.cardInserts() }
            }
        is MarkdownBlock.Quote -> blocks.asSequence().flatMap { it.cardInserts() }
        is MarkdownBlock.Table ->
            rows.asSequence().flatten().flatMap { it.content.cards.asSequence() }
        is MarkdownBlock.Code,
        is MarkdownBlock.Math,
        is MarkdownBlock.Divider -> emptySequence()
    }

private fun MarkdownBlock.findText(): String =
    when (this) {
        is MarkdownBlock.Paragraph -> content.visibleFindSlice()
        is MarkdownBlock.Code ->
            when {
                !htmlPreview -> source.text
                !source.closed -> ""
                else -> htmlPreviewText(source.text) ?: source.text
            }
        is MarkdownBlock.Math -> formula.raw
        is MarkdownBlock.Divider -> ""
        is MarkdownBlock.Quote -> blocks.joinToString(" ") { it.findText() }
        is MarkdownBlock.Table ->
            rows.joinToString(" ") { row ->
                row.joinToString(" ") { it.content.visibleFindSlice() }
            }
        is MarkdownBlock.ListItems ->
            items.joinToString(" ") { item -> item.blocks.joinToString(" ") { it.findText() } }
    }

fun List<MarkdownBlock>.markdownFindPassages(
    imageNames: Map<String, String> = emptyMap(),
): List<MarkdownFindPassage> = flatMapIndexed { index, block ->
    if (block.indexedImages("$index").none()) {
        listOf(MarkdownFindPassage(index, block.findText()))
    } else {
        block
            .indexedContents("$index", forFind = true)
            .flatMap { (path, content) -> content.findPassages(index, path, imageNames) }
            .toList()
    }
}

private fun MarkdownContent.findPassages(
    index: Int,
    path: String,
    imageNames: Map<String, String>,
): Sequence<MarkdownFindPassage> = sequence {
    var start = 0
    for (image in images) {
        if (start < image.start) {
            yield(MarkdownFindPassage(index, visibleFindSlice(start, image.start)))
        }
        val name = image.source?.let(imageNames::get)
        val description =
            listOfNotNull(image.description.takeIf { it.isNotBlank() }, name)
                .distinct()
                .joinToString(" ")
        yield(MarkdownFindPassage(index, description, "$path/${image.ordinal}"))
        start = image.end
    }
    if (start < text.length) yield(MarkdownFindPassage(index, visibleFindSlice(start, text.length)))
}

fun parseConversationMarkdownWithLinks(
    source: String,
    allowUrlAfterIdeograph: Boolean = false,
    scanRootQueries: Boolean = false,
): Node =
    parseConversationMarkdownDocumentWithLinks(
        source,
        relativePrefixes =
            if (scanRootQueries) TrustedPlatformUrls.relativePrefixes + "/?"
            else TrustedPlatformUrls.relativePrefixes,
        allowUrlAfterIdeograph = allowUrlAfterIdeograph,
    )

fun parseSearchMarkdown(source: String): Node =
    if (mayContainUrlCandidate(source)) parseConversationMarkdownWithLinks(source)
    else parseWorkspaceSearchMarkdownDocument(source)

fun workspaceSearchMarkdownExcerpt(
    source: String,
    ranges: List<IntRange>,
    document: Node = parseSearchMarkdown(source),
    htmlPreview: Boolean = false,
): SearchMessageExcerpt {
    val orderedRanges = ranges.sortedBy { it.last }
    val search = MarkdownSearch(source, orderedRanges, htmlPreview)
    val first = orderedRanges.firstOrNull()
    val initial = first?.let { document.searchExcerptAt(search, it) }
    if (first != null) {
        if (initial?.sourceRange == first) return initial
        val readable = search.firstReadableRange(document)
        if (readable != null) {
            val excerpt = document.searchExcerptAt(search, readable)
            if (excerpt?.sourceRange == readable) return excerpt
        }
    }
    val context =
        initial?.text
            ?: document
                .children()
                .firstNotNullOfOrNull {
                    search.excerpt(it).text.takeIf(String::isNotBlank)
                }
                .orEmpty()
    return SearchMessageExcerpt(context, emptyList(), first)
}

private fun Node.searchExcerptAt(
    search: MarkdownSearch,
    anchor: IntRange,
): SearchMessageExcerpt? {
    val (_, block) = workspaceSearchReadingBlock(anchor) ?: return null
    val escapes = block.tablePipeEscapes(search.source)
    val image = block.markdownImages().containingMatch(anchor, escapes)?.value
    val description = image?.let { search.excerpt(it, escapes) }
    if (description != null && description.text.isNotBlank()) return description
    return search.excerpt(block, escapes).takeIf { it.text.isNotBlank() }
}

fun Node.workspaceSearchReadingBlock(range: IntRange): Pair<String, Node>? {
    // A quote, list or outer note still spans a definition moved to the end of the document.
    // Prefer the innermost matching definition, independent of reference order.
    val notes = lastChild
    if (notes is MarkdownFootnoteList) {
        val item =
            notes
                .children()
                .withIndex()
                .filter { it.value.containsMatch(range) }
                .maxByOrNull { it.value.sourceSpans.first().inputIndex }
        if (item != null) {
            val path = (children().count() - 1).toString()
            return item.matchedListItem(path, range) ?: (path to notes)
        }
    }
    return children().containingMatch(range)?.let { (index, node) ->
        node.matchedReadingBlock(index.toString(), range)
    }
}

fun Sequence<Node>.containingMatch(
    range: IntRange,
    escapes: List<Int> = emptyList(),
): IndexedValue<Node>? = withIndex().firstOrNull { (_, node) -> node.containsMatch(range, escapes) }

private fun Node.containsMatch(range: IntRange, escapes: List<Int> = emptyList()): Boolean {
    val spans = sourceSpans
    val first = spans.firstOrNull() ?: return false
    val last = spans.last()
    return range.first >= escapes.originalMarkdownIndex(first.inputIndex) &&
        range.last < escapes.originalMarkdownIndex(last.inputIndex + last.length)
}

private fun IndexedValue<Node>.matchedListItem(path: String, range: IntRange): Pair<String, Node>? {
    val (blockIndex, block) = value.listItemContentBlocks().containingMatch(range) ?: return null
    return block.matchedReadingBlock("$path/$index/$blockIndex", range)
}

private fun Node.matchedReadingBlock(path: String, range: IntRange): Pair<String, Node> {
    when (this) {
        is BlockQuote -> {
            val (blockIndex, block) = children().containingMatch(range) ?: return path to this
            return block.matchedReadingBlock("$path/$blockIndex", range)
        }
        is ListBlock ->
            return children().containingMatch(range)?.matchedListItem(path, range) ?: (path to this)
        is TableBlock -> {
            val (rowIndex, row) = markdownRows().containingMatch(range) ?: return path to this
            val (cellIndex, cell) =
                row.markdownCells().containingMatch(range) ?: return path to this
            return "$path/$rowIndex/$cellIndex" to cell
        }
        else -> return path to this
    }
}

// Only direct children of the reply count toward an Options receipt's occurrence index.
fun FencedCodeBlock.isOptionsFence() = parent is Document && info?.trim() == "okou-options"

// While streaming, the open fence occupies a placeholder. An interrupted fence shows code.
internal fun FencedCodeBlock.isHtmlPreview(streaming: Boolean) =
    info?.trim() == "html-preview" &&
        if (closingFenceLength == null) streaming else literal.isNotBlank()

fun markdownBlocks(
    source: String,
    artifactCards: Boolean = false,
    interactiveLinks: Boolean = false,
    inlineImages: Boolean = false,
    showCode: Boolean = false,
    requireUrlTerminator: Boolean = false,
    parseHooks: MarkdownParseHooks? = null,
    readOnlyImageLabel: String? = null,
    timeFormat: MarkdownTimeFormat? = null,
    htmlPreview: Boolean = false,
    disableRawHtml: Boolean = false,
    templateVariables: Boolean = false,
    foldSections: Boolean = false,
): List<MarkdownBlock> {
    val needsCodeSpans =
        showCode && ("~~~" in source || "```" in source || "    " in source || '\t' in source)
    // Share has no link actions, but still excludes URL fragments from color previews.
    val readOnlyColors = readOnlyImageLabel != null && '#' in source
    val scanRootQueries = parseHooks?.resolveRootQuery != null && "/?" in source
    val needsUrlParser =
        (artifactCards || interactiveLinks || parseHooks?.hasActions == true || readOnlyColors) &&
            (scanRootQueries || mayContainUrlCandidate(source))
    val document =
        when {
            disableRawHtml ->
                if (needsUrlParser) {
                    parseConversationMarkdownDocumentWithLinks(
                        source,
                        normalizeInlineHtml = false,
                    )
                } else {
                    parseOptionsPreviewMarkdownDocument(source)
                }
            needsUrlParser ->
                parseConversationMarkdownWithLinks(source, scanRootQueries = scanRootQueries)
            // CommonMark can decode a destination such as &#47;artifacts/... with no raw URL.
            // Keep inline source spans so the link retains its identity across card boundaries.
            interactiveLinks && ('[' in source || '<' in source) ->
                parseWorkspaceSearchMarkdownDocument(source)
            needsCodeSpans -> parseCodeMarkdownDocument(source)
            else -> parseHistoryMarkdownDocument(source)
        }
    val reply = MarkdownSource(source, timeFormat, showCode)
    val hasImageSyntax = inlineImages && "![" in source
    val seenArtifacts =
        if (!artifactCards) null
        else if (hasImageSyntax) document.inlineImageArtifacts(parseHooks).toMutableSet()
        else mutableSetOf()
    var optionsIndex = 0
    val optionsFence = parseHooks?.optionsFence
    return document
        .children()
        .mapNotNull {
            if (it is MarkdownSummary) {
                return@mapNotNull MarkdownBlock.Paragraph(
                    MarkdownContent(renderMarkdownNode(it.label.content)),
                    heading = 0,
                    disclosure = it.disclosure.takeIf { foldSections },
                )
            }
            if (optionsFence != null && it is FencedCodeBlock && it.isOptionsFence()) {
                if (it.closingFenceLength == null) {
                    if (requireUrlTerminator) return@mapNotNull null
                } else {
                    val content = optionsFence(it.literal, optionsIndex++)
                    if (content != null)
                        return@mapNotNull MarkdownBlock.Paragraph(content, heading = 0)
                }
            }
            it.markdownBlock(
                seenArtifacts,
                interactiveLinks,
                hasImageSyntax,
                reply,
                requireUrlTerminator,
                parseHooks,
                readOnlyImageLabel,
                htmlPreview,
                templateVariables,
            )
        }
        .toList()
}

private fun Node.markdownBlock(
    seenArtifacts: MutableSet<String>?,
    interactiveLinks: Boolean,
    inlineImages: Boolean,
    reply: MarkdownSource,
    requireUrlTerminator: Boolean,
    parseHooks: MarkdownParseHooks?,
    readOnlyImageLabel: String?,
    htmlPreview: Boolean = false,
    templateVariables: Boolean = false,
): MarkdownBlock {
    if (this is FencedCodeBlock || this is IndentedCodeBlock) {
        if (this is FencedCodeBlock && isMathFence()) {
            val raw = literal.trimEnd('\n')
            val source = if (closingFenceLength != null) renderableMathSource(raw) else null
            val fallback = raw.ifEmpty {
                fenceCharacter.orEmpty().repeat(openingFenceLength ?: 3) + info.orEmpty()
            }
            return MarkdownBlock.Math(MathFormula(fallback, source), fenced = true)
        }
        if (this is FencedCodeBlock && htmlPreview && isHtmlPreview(requireUrlTerminator)) {
            val source =
                reply.lineEndings?.let { conversationCodeSource(it.value) }
                    ?: ConversationCodeSource(
                        "html-preview",
                        literal,
                        closed = closingFenceLength != null,
                    )
            return MarkdownBlock.Code(source, htmlPreview = true)
        }
        if (reply.lineEndings != null) {
            conversationCodeSource(reply.lineEndings.value)?.let {
                return MarkdownBlock.Code(it)
            }
        }
    }
    return when (this) {
        is MarkdownMathBlock -> MarkdownBlock.Math(formula)
        is BlockQuote ->
            MarkdownBlock.Quote(
                children()
                    .map {
                        it.markdownBlock(
                            seenArtifacts,
                            interactiveLinks,
                            inlineImages,
                            reply,
                            requireUrlTerminator,
                            parseHooks,
                            readOnlyImageLabel,
                            htmlPreview,
                            templateVariables,
                        )
                    }
                    .toList(),
            )
        is ThematicBreak -> MarkdownBlock.Divider
        is TableBlock ->
            MarkdownBlock.Table(
                markdownRows(
                    this,
                    interactiveLinks,
                    inlineImages,
                    seenArtifacts = seenArtifacts,
                    requireUrlTerminator = requireUrlTerminator,
                    parseHooks = parseHooks,
                    readOnlyImageLabel = readOnlyImageLabel,
                    timeFormat = reply.timeFormat,
                    source = reply.text,
                    templateVariables = templateVariables,
                ),
                reply,
            )
        is ListBlock -> {
            val startNumber = (this as? OrderedList)?.markerStartNumber
            MarkdownBlock.ListItems(
                children()
                    .mapIndexed { index, item ->
                        val taskChecked = item.taskListCheckedState()
                        val marker =
                            when {
                                startNumber != null -> "${startNumber + index}."
                                taskChecked != null -> ""
                                else -> "•"
                            }
                        MarkdownListItem(
                            marker,
                            item
                                .listItemContentBlocks()
                                .map {
                                    it.markdownBlock(
                                        seenArtifacts,
                                        interactiveLinks,
                                        inlineImages,
                                        reply,
                                        requireUrlTerminator,
                                        parseHooks,
                                        readOnlyImageLabel,
                                        htmlPreview,
                                        templateVariables,
                                    )
                                }
                                .toList(),
                            taskChecked = taskChecked,
                            footnote =
                                (item as? MarkdownFootnoteItem)?.let {
                                    MarkdownFootnote(it.label, it.references)
                                },
                        )
                    }
                    .toList(),
            )
        }
        else -> {
            val images = if (inlineImages) mutableListOf<MarkdownInsert.Image>() else null
            val cards = seenArtifacts?.let(::MarkdownCards)
            val actions =
                if (parseHooks?.hasActions == true) mutableListOf<MarkdownInsert.Action>() else null
            val rendered =
                renderMarkdownNode(
                    this,
                    cards = cards,
                    interactiveLinks = interactiveLinks,
                    referenceImages =
                        images != null &&
                            parseHooks?.inlineMediaLinks == true &&
                            !isPreviewParagraph(),
                    images = images,
                    requireUrlTerminator = requireUrlTerminator,
                    parseHooks = parseHooks,
                    actions = actions,
                    readOnlyImageLabel = readOnlyImageLabel,
                    timeFormat = reply.timeFormat,
                    templateVariables = templateVariables,
                    paragraphBreak = { "" },
                )
            val text =
                if (this is Paragraph) rendered
                else rendered.subSequence(0, rendered.text.trimEnd('\n').length)
            if (
                this is Paragraph &&
                    parent is Document &&
                    actions.isNullOrEmpty() &&
                    parseHooks?.standaloneParagraphAction != null
            ) {
                standaloneParagraphDestination(requireUrlTerminator)?.let { destination ->
                    parseHooks.standaloneParagraphAction.invoke(destination)?.let { payload ->
                        actions?.add(MarkdownInsert.Action(0, text.length, payload))
                    }
                }
            }
            MarkdownBlock.Paragraph(
                MarkdownContent(
                    text,
                    images.orEmpty(),
                    actions.orEmpty(),
                    cards?.resolve(text.text).orEmpty(),
                ),
                (this as? Heading)?.level ?: 0,
            )
        }
    }
}

private fun Paragraph.standaloneParagraphDestination(requireUrlTerminator: Boolean): String? =
    when (val link = children().singleOrNull()) {
        is BareConversationLink ->
            link.destination.takeIf { !requireUrlTerminator || link.terminated }
        is Link -> link.destination.takeIf { link.markdownImages().none() }
        else -> null
    }

private fun Node.isPreviewParagraph(): Boolean {
    if (this !is Paragraph || parent !is Document) return false
    val image = firstChild as? Image
    if (
        image != null &&
            image.title.imageLayout() == MarkdownImageLayout.List &&
            image.imageDescription().isNotBlank()
    ) {
        val trailing = generateSequence(image.next) { it.next }.toList()
        if (
            trailing.isNotEmpty() &&
                trailing.none { it.markdownImages().any() } &&
                trailing.any { it.hasVisibleCaptionContent() }
        )
            return true
    }
    return children().all {
        it is Image || it is SoftLineBreak || (it is MarkdownText && it.literal.isBlank())
    }
}

private fun Node.hasVisibleCaptionContent(): Boolean =
    when (this) {
        is MarkdownText -> literal.isNotBlank()
        is SoftLineBreak,
        is HardLineBreak -> false
        is Code -> literal.isNotBlank()
        else -> firstChild == null || children().any { it.hasVisibleCaptionContent() }
    }

private fun Node.children(): Sequence<Node> = generateSequence(firstChild) { it.next }

fun Node.markdownImages(): Sequence<Image> =
    if (this is Image) sequenceOf(this) else children().flatMap { it.markdownImages() }

private fun Node.inlineImageArtifacts(hooks: MarkdownParseHooks?): Sequence<String> =
    markdownImages().mapNotNull { image ->
        hooks
            ?.parseArtifact
            ?.invoke(image.destination)
            ?.takeIf { it.mayRenderInlineMedia }
            ?.identityKey
    }

private fun markdownRows(
    table: TableBlock,
    interactiveLinks: Boolean,
    inlineImages: Boolean = false,
    copyTracker: MarkdownCopyTracker? = null,
    seenArtifacts: MutableSet<String>? = null,
    requireUrlTerminator: Boolean = false,
    parseHooks: MarkdownParseHooks? = null,
    readOnlyImageLabel: String? = null,
    timeFormat: MarkdownTimeFormat? = null,
    source: String? = null,
    templateVariables: Boolean = false,
): List<List<MarkdownCell>> =
    table
        .markdownRows()
        .map { row ->
            row.markdownCells()
                .map { cell ->
                    val images = if (inlineImages) mutableListOf<MarkdownInsert.Image>() else null
                    val cards = seenArtifacts?.let(::MarkdownCards)
                    val text =
                        renderMarkdownNode(
                            cell,
                            cards = cards,
                            imageArtifactCardsOnly = true,
                            interactiveLinks = interactiveLinks,
                            images = images,
                            copyTracker = copyTracker,
                            requireUrlTerminator = requireUrlTerminator,
                            parseHooks = parseHooks,
                            inTable = true,
                            tableEscapes =
                                if (interactiveLinks && source != null)
                                    cell.tablePipeEscapes(source)
                                else emptyList(),
                            readOnlyImageLabel = readOnlyImageLabel,
                            timeFormat = timeFormat,
                            templateVariables = templateVariables,
                        )
                    MarkdownCell(
                        MarkdownContent(
                            text,
                            images.orEmpty(),
                            cards = cards?.resolve(text.text).orEmpty(),
                        ),
                        when (cell.alignment) {
                            TableCell.Alignment.LEFT -> TextAlign.Left
                            TableCell.Alignment.CENTER -> TextAlign.Center
                            TableCell.Alignment.RIGHT -> TextAlign.Right
                            null -> TextAlign.Start
                        },
                    )
                }
                .toList()
        }
        .toList()

private fun TableBlock.markdownRows(): Sequence<Node> = children().flatMap { it.children() }

private fun Node.markdownCells(): Sequence<TableCell> = children().filterIsInstance<TableCell>()

private val tableCellSeparators = Regex("[\\t\\r\\n]+")

fun Node.markdownForCopy(
    copyHooks: MarkdownCopyHooks,
    timeFormat: MarkdownTimeFormat? = null,
    parseHooks: MarkdownParseHooks? = null,
    streaming: Boolean = false,
    htmlPreview: Boolean = false,
): String {
    val tracker = MarkdownCopyTracker(copyHooks, htmlPreview)
    val text =
        renderMarkdownNode(
                this,
                copyTracker = tracker,
                requireUrlTerminator = streaming,
                parseHooks = parseHooks,
                timeFormat = timeFormat,
            )
            .text
    return tracker.finish(text)
}

private val templateVariablePattern = Regex("\\{\\{([^{}\\r\\n]+)\\}\\}")

private fun renderMarkdownNode(
    node: Node,
    cards: MarkdownCards? = null,
    interactiveLinks: Boolean = false,
    images: MutableList<MarkdownInsert.Image>? = null,
    copyTracker: MarkdownCopyTracker? = null,
    imageArtifactCardsOnly: Boolean = false,
    referenceImages: Boolean = false,
    requireUrlTerminator: Boolean = false,
    parseHooks: MarkdownParseHooks? = null,
    actions: MutableList<MarkdownInsert.Action>? = null,
    inTable: Boolean = false,
    tableEscapes: List<Int> = emptyList(),
    readOnlyImageLabel: String? = null,
    timeFormat: MarkdownTimeFormat? = null,
    templateVariables: Boolean = false,
    paragraphBreak: (Paragraph) -> String = { if (it.parent is ListItem) "\n" else "\n\n" },
): AnnotatedString = buildAnnotatedString {
    val builder = this
    val copyHooks = copyTracker?.hooks
    val inlineMediaLinks = parseHooks?.inlineMediaLinks == true
    node.accept(
        object : AbstractVisitor() {
            private val listNumbers = mutableMapOf<OrderedList, Int>()
            private var copiedImages = 0
            private var optionsIndex = 0
            private var linkDepth = 0
            private var imageFallbackDepth = 0
            private val timeFormatter = timeFormat?.let { format ->
                lazy(LazyThreadSafetyMode.NONE) { format.formatter() }
            }
            private val showColors: Boolean
                get() = copyTracker == null && linkDepth == 0 && imageFallbackDepth == 0

            private fun actionFor(destination: String, link: Node): Any? =
                parseHooks?.classifyAction?.invoke(destination, inTable, link)

            private fun linkDestination(value: String): String? {
                if (!interactiveLinks) return null
                if (conversationLink(value) != null) return value
                return if (value.startsWith("/?")) parseHooks?.resolveRootQuery?.invoke(value)
                else null
            }

            // Record the Markdown occurrence before localized text or card layout can change
            // its display offset. An image can split a single link into multiple text controls.
            private fun annotateLink(node: Node, url: String, start: Int, end: Int, part: Int = 0) {
                addStringAnnotation(ConversationLinkAnnotation, url, start, end)
                val offset = node.sourceSpans.firstOrNull()?.inputIndex ?: return
                val position = tableEscapes.originalMarkdownIndex(offset)
                addStringAnnotation(MarkdownSourcePosition, "$position.$part", start, end)
            }

            private fun visitBareLink(node: BareConversationLink) {
                val destination = node.destination
                val pending =
                    requireUrlTerminator &&
                        !node.terminated &&
                        generateSequence(node.parent) { it.parent }
                            .none {
                                it is Emphasis ||
                                    it is StrongEmphasis ||
                                    it is Strikethrough ||
                                    it is SafeHtmlSpanNode ||
                                    it is MarkdownTimeNode
                            }
                if (linkDepth > 0 || pending) {
                    append(node.raw)
                    return
                }
                val start = length
                val action = actionFor(destination, node)
                if (action != null) {
                    append(node.raw)
                    actions?.add(MarkdownInsert.Action(start, length, action))
                    return
                }
                if (!inTable && cards != null) {
                    val artifact = parseHooks?.parseArtifact?.invoke(destination)
                    if (
                        artifact != null &&
                            !(inlineMediaLinks && artifact.isMedia) &&
                            cards.add(artifact, start)
                    ) {
                        append(artifact.defaultTitle)
                        return
                    }
                }
                append(node.raw)
                linkDestination(destination)?.let { annotateLink(node, it, start, length) }
            }

            override fun visit(node: org.commonmark.node.CustomBlock) {
                if (node is TableBlock) {
                    val rows =
                        markdownRows(
                            node,
                            interactiveLinks,
                            copyTracker = copyTracker,
                            requireUrlTerminator = requireUrlTerminator,
                            parseHooks = parseHooks,
                            readOnlyImageLabel = readOnlyImageLabel,
                            timeFormat = timeFormat,
                            templateVariables = templateVariables,
                        )
                    for ((rowIndex, row) in rows.withIndex()) {
                        if (rowIndex > 0) append('\n')
                        for ((index, cell) in row.withIndex()) {
                            if (index > 0) append('\t')
                            val content = cell.content.text
                            if (copyTracker == null) append(content)
                            else append(content.text.replace(tableCellSeparators, " "))
                        }
                    }
                    copyTracker?.lastContentEnd = length
                    append("\n\n")
                } else if (node is MarkdownMathBlock) {
                    append(node.formula.raw)
                    append("\n\n")
                } else visitChildren(node)
            }

            private var decoration = TextDecoration.None

            private fun pushDecoration(added: TextDecoration) {
                // A nested SpanStyle replaces the outer decoration unless it carries both.
                decoration += added
                pushStyle(SpanStyle(textDecoration = decoration))
            }

            private fun visitStyled(node: Node, kind: SafeHtmlKind) {
                val outer = decoration
                when (kind) {
                    SafeHtmlKind.Bold -> pushStyle(SpanStyle(fontWeight = FontWeight.SemiBold))
                    SafeHtmlKind.Italic -> pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                    SafeHtmlKind.Strikethrough -> pushDecoration(TextDecoration.LineThrough)
                    SafeHtmlKind.Underline -> pushDecoration(TextDecoration.Underline)
                    SafeHtmlKind.Highlight -> pushStringAnnotation(ConversationMarkAnnotation, "")
                    SafeHtmlKind.Superscript -> pushStyle(SuperscriptStyle)
                    SafeHtmlKind.Subscript ->
                        pushStyle(
                            SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = 0.75.em),
                        )
                    SafeHtmlKind.Keyboard ->
                        pushStyle(
                            SpanStyle(
                                fontFamily = OkouMonoFontFamily,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                }
                visitChildren(node)
                pop()
                decoration = outer
            }

            override fun visit(node: org.commonmark.node.CustomNode) {
                when (node) {
                    is BareConversationLink -> visitBareLink(node)
                    is MarkdownFootnoteReference -> {
                        val start = length
                        pushStyle(SuperscriptStyle)
                        append(node.marker)
                        pop()
                        if (interactiveLinks) {
                            addStringAnnotation(
                                MarkdownFootnoteAnnotation,
                                footnoteKey(node.label, node.occurrence),
                                start,
                                length,
                            )
                        }
                    }
                    is MarkdownMathInline ->
                        appendMath(
                            node.formula,
                            render = copyTracker == null && imageFallbackDepth == 0,
                        )
                    is SafeHtmlSpanNode -> visitStyled(node, node.kind)
                    is SummaryCode -> visitInlineCode(node)
                    is MarkdownTimeNode -> {
                        val formatted =
                            node.epochMillis?.let { timeFormatter?.value?.formatMarkdownTime(it) }
                        if (formatted == null) visitChildren(node)
                        else {
                            append(formatted)
                            // Localizing a timestamp replaces its label, not the reference targets.
                            node.footnoteReferences().forEach { it.accept(this) }
                        }
                    }
                    is Strikethrough -> visitStyled(node, SafeHtmlKind.Strikethrough)
                    is TaskListItemMarker -> Unit
                    else -> visitChildren(node)
                }
            }

            override fun visit(node: MarkdownText) {
                if (node is SummaryText) {
                    append(node.literal)
                } else if (templateVariables && "{{" in node.literal) {
                    appendTemplateVariableText(node.literal)
                } else {
                    appendPlainText(node.literal)
                }
            }

            private fun appendPlainText(text: String) {
                val start = length
                append(text)
                if (showColors && '#' in text) {
                    for (match in findHexRgbColors(text)) {
                        addStringAnnotation(
                            ConversationColorAnnotation,
                            match.value,
                            start + match.range.first,
                            start + match.range.last + 1,
                        )
                    }
                }
            }

            private fun appendTemplateVariableText(text: String) {
                var offset = 0
                for (match in templateVariablePattern.findAll(text)) {
                    val token = match.groupValues[1]
                    if (token.trim().isEmpty()) continue
                    val matchStart = match.range.first
                    if (matchStart > offset) {
                        appendPlainText(text.substring(offset, matchStart))
                    }
                    val tokenStart = length
                    append(token)
                    addStringAnnotation(
                        ConversationTemplateVariableAnnotation,
                        token,
                        tokenStart,
                        length,
                    )
                    offset = match.range.last + 1
                }
                if (offset < text.length) {
                    appendPlainText(text.substring(offset))
                }
            }

            override fun visit(node: Paragraph) {
                visitChildren(node)
                append(paragraphBreak(node))
            }

            override fun visit(node: SoftLineBreak) {
                append(" ")
            }

            override fun visit(node: HardLineBreak) {
                append("\n")
                copyTracker?.lastContentEnd = length
            }

            override fun visit(node: StrongEmphasis) {
                // Web and iOS set strong text in semibold, the heading weight.
                visitStyled(node, SafeHtmlKind.Bold)
            }

            override fun visit(node: Emphasis) = visitStyled(node, SafeHtmlKind.Italic)

            override fun visit(node: Code) = visitInlineCode(node)

            private fun visitInlineCode(node: Node) {
                // Web `.wmde-markdown code`: 85 % monospace; the chip is drawn behind the span.
                pushStyle(InlineCodeStyle)
                val start = length
                if (node is Code) append(node.literal) else visitChildren(node)
                pop()
                if (length > start) {
                    addStringAnnotation(ConversationInlineCodeAnnotation, "", start, length)
                }
                if (node is Code && showColors && isExactHexRgbColor(node.literal)) {
                    addStringAnnotation(ConversationColorAnnotation, node.literal, start, length)
                }
            }

            override fun visit(node: FencedCodeBlock) {
                if (copyTracker?.htmlPreview == true && node.isHtmlPreview(requireUrlTerminator)) {
                    if (node.closingFenceLength == null) return
                    htmlPreviewText(node.literal)?.let {
                        return copyCardText(it)
                    }
                }
                val optionsFence = parseHooks?.optionsFence
                if (copyTracker == null || optionsFence == null || !node.isOptionsFence()) {
                    return code(node.literal)
                }
                if (node.closingFenceLength == null) {
                    if (!requireUrlTerminator) code(node.literal)
                    return
                }
                val content =
                    optionsFence(node.literal, optionsIndex++) ?: return code(node.literal)
                copyCardText(content.text.text)
            }

            private fun copyCardText(text: String) {
                if (text.isNotEmpty()) {
                    append(text)
                    append("\n\n")
                }
            }

            override fun visit(node: IndentedCodeBlock) {
                code(node.literal)
            }

            private fun code(text: String) {
                builder.pushStyle(SpanStyle(fontFamily = OkouMonoFontFamily))
                builder.append(text)
                builder.pop()
                builder.append("\n")
            }

            override fun visit(node: Heading) {
                visitChildren(node)
                append("\n\n")
            }

            override fun visit(node: Link) {
                if (parseHooks?.linkLabelsOnly == true) {
                    visitChildren(node)
                    return
                }
                val start = length
                val imageCount = images?.size ?: 0
                val copyCount = copiedImages
                val firstChild = node.firstChild
                val literalOnlyDestination =
                    firstChild === node.lastChild &&
                        when (firstChild) {
                            is MarkdownText -> firstChild.literal == node.destination
                            is BareConversationLink -> firstChild.raw == node.destination
                            else -> false
                        }
                val action = actionFor(node.destination, node)
                val artifact =
                    if (action == null && cards != null) {
                        parseHooks?.parseArtifact?.invoke(node.destination)?.takeIf {
                            (!imageArtifactCardsOnly || it.isImage) &&
                                !(inlineMediaLinks && it.isMedia)
                        }
                    } else null
                val readOnlyArtifact =
                    if (
                        readOnlyImageLabel != null &&
                            copyTracker == null &&
                            action == null &&
                            artifact == null
                    ) {
                        parseHooks?.parseArtifact?.invoke(node.destination)
                    } else null
                if (
                    literalOnlyDestination &&
                        artifact != null &&
                        cards?.add(artifact, start) == true
                ) {
                    append(artifact.defaultTitle)
                    return
                }
                if (literalOnlyDestination && readOnlyArtifact != null) {
                    append(readOnlyArtifact.defaultTitle)
                    return
                }
                linkDepth++
                try {
                    visitChildren(node)
                } finally {
                    linkDepth--
                }
                if (copiedImages > copyCount) return
                if (images != null && images.size > imageCount) {
                    if (action != null) {
                        for (index in imageCount until images.size) {
                            images[index] = images[index].copy(outerLink = null)
                        }
                        actions?.add(MarkdownInsert.Action(length, length, action))
                        return
                    }
                    linkDestination(node.destination)?.let { destination ->
                        var offset = start
                        for (index in imageCount until images.size) {
                            val image = images[index]
                            if (destination != node.destination) {
                                images[index] = image.copy(outerLink = destination)
                            }
                            if (offset < image.start) {
                                annotateLink(
                                    node,
                                    destination,
                                    offset,
                                    image.start,
                                    index - imageCount,
                                )
                            }
                            offset = image.end
                        }
                        if (offset < length) {
                            annotateLink(
                                node,
                                destination,
                                offset,
                                length,
                                images.size - imageCount,
                            )
                        }
                    }
                    return
                }
                if (action != null) {
                    val hasCustomLabel = !literalOnlyDestination && length > start
                    if (length == start) append(node.destination)
                    val cardStart =
                        if (hasCustomLabel && action is MarkdownActionAfterLabel) length else start
                    actions?.add(
                        MarkdownInsert.Action(
                            cardStart,
                            length,
                            action,
                            retainsLabel = hasCustomLabel,
                        ),
                    )
                    return
                }
                if (artifact != null) {
                    if (length == start) append(artifact.defaultTitle)
                    if (
                        cards?.add(artifact, start, length) != true &&
                            interactiveLinks &&
                            conversationLink(node.destination) != null
                    ) {
                        annotateLink(node, node.destination, start, length)
                    }
                    return
                }
                linkDestination(node.destination)?.let { destination ->
                    if (length == start) append(node.destination)
                    annotateLink(node, destination, start, length)
                    return
                }
                if (readOnlyImageLabel != null && copyTracker == null) {
                    if (readOnlyArtifact != null) {
                        if (length == start) append(readOnlyArtifact.defaultTitle)
                        return
                    }
                    if (conversationLink(node.destination) != null) {
                        if (length == start) append(node.destination)
                        return
                    }
                }
                append(" (")
                append(node.destination)
                append(")")
            }

            override fun visit(node: Image) {
                if (parseHooks?.linkLabelsOnly == true) {
                    visitChildren(node)
                    return
                }
                val outer =
                    generateSequence(node.parent) { it.parent }
                        .filterIsInstance<Link>()
                        .firstOrNull()
                        ?.destination
                val artifact = parseHooks?.parseArtifact?.invoke(node.destination)
                if (
                    outer == null &&
                        copyTracker == null &&
                        artifact != null &&
                        !artifact.mayRenderInlineMedia
                ) {
                    val title = node.imageDescription().ifBlank { artifact.defaultTitle }
                    if (
                        !inTable && cards != null && (!imageArtifactCardsOnly || artifact.isImage)
                    ) {
                        val start = length
                        append(title)
                        if (
                            !cards.add(artifact, start, length) &&
                                interactiveLinks &&
                                conversationLink(node.destination) != null
                        ) {
                            annotateLink(node, node.destination, start, length)
                        }
                        return
                    }
                    if (interactiveLinks && conversationLink(node.destination) != null) {
                        val start = length
                        append(title)
                        annotateLink(node, node.destination, start, length)
                        return
                    }
                }
                if (images != null || copyHooks != null) {
                    val description = node.imageDescription()
                    if (
                        referenceImages &&
                            outer == null &&
                            description.isNotBlank() &&
                            linkDepth == 0
                    ) {
                        val destination = linkDestination(node.destination)
                        if (destination != null) {
                            val start = length
                            append(description)
                            annotateLink(node, destination, start, length)
                            return
                        }
                    }
                    val source = parseHooks?.resolveInlineImage?.invoke(node.destination)
                    if (copyHooks != null) {
                        if (artifact != null && !artifact.mayRenderInlineMedia) {
                            append(description.ifBlank { artifact.defaultTitle })
                            copyHooks
                                .formatTarget(node.destination, outer ?: node.destination)
                                ?.let { append(" [$it]") }
                            copiedImages++
                            return
                        }
                        val name = source?.let { copyHooks.authorizedNames[it] }
                        append(description.ifBlank { name ?: copyHooks.imageLabel })
                        if (source != null && name != null) {
                            copyHooks.formatTarget(source, outer)?.let { append(" [$it]") }
                        }
                        copiedImages++
                        return
                    }
                    if (images != null && (artifact == null || artifact.mayRenderInlineMedia)) {
                        val start = length
                        append(description.ifBlank { "\uFFFC" })
                        images.add(
                            MarkdownInsert.Image(
                                start,
                                length,
                                images.size,
                                source,
                                description,
                                outer,
                                node.title,
                            ),
                        )
                        return
                    }
                }
                if (readOnlyImageLabel != null && images == null) {
                    val fallbackLabel = artifact?.readOnlyFallbackLabel ?: readOnlyImageLabel
                    append(node.imageDescription().ifBlank { fallbackLabel })
                    return
                }
                imageFallbackDepth++
                try {
                    visitChildren(node)
                } finally {
                    imageFallbackDepth--
                }
                append(" [")
                append(node.destination)
                append("]")
            }

            override fun visit(node: HtmlBlock) {
                if (templateVariables && "{{" in node.literal) {
                    appendTemplateVariableText(node.literal)
                } else {
                    append(node.literal)
                }
                append("\n")
            }

            override fun visit(node: HtmlInline) {
                if (templateVariables && "{{" in node.literal) {
                    appendTemplateVariableText(node.literal)
                } else {
                    append(node.literal)
                }
            }

            // Reserve outer markers first. Only keep them if the children produced text.
            private fun visitContainer(node: Node, marker: String) {
                val start = length
                if (copyTracker == null) append(marker)
                else copyTracker.markers.add(start to marker)
                visitChildren(node)
                if (copyTracker != null && length == start) {
                    copyTracker.markers.removeAt(copyTracker.markers.lastIndex)
                }
            }

            override fun visit(node: BlockQuote) = visitContainer(node, "│ ")

            override fun visit(node: ThematicBreak) {
                append("────────\n")
            }

            override fun visit(node: ListItem) {
                val number =
                    (node.parent as? OrderedList)?.let { parent ->
                        val current = listNumbers[parent] ?: checkNotNull(parent.markerStartNumber)
                        listNumbers[parent] = current + 1
                        current
                    }
                val taskChecked = node.taskListCheckedState()
                val marker = buildString {
                    if (number != null) append("$number. ")
                    if (taskChecked != null) append(if (taskChecked) "[x] " else "[ ] ")
                    else if (number == null) append("• ")
                }
                visitContainer(node, marker)
            }
        },
    )
}

/** Marks an inline code span, so the text that shows it can draw the web's code chip. */
const val ConversationInlineCodeAnnotation = "conversation-inline-code"

internal const val ConversationMarkAnnotation = "conversation-mark"

private val InlineCodeStyle = SpanStyle(fontFamily = OkouMonoFontFamily, fontSize = 0.85.em)
private val SuperscriptStyle =
    SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = 0.75.em)

private fun Node.imageDescription(): String =
    when (this) {
        is MarkdownText -> literal
        is BareConversationLink -> raw
        is MarkdownMathInline -> formula.raw
        is Code -> literal
        is SoftLineBreak,
        is HardLineBreak -> " "
        else -> children().joinToString("") { it.imageDescription() }
    }
