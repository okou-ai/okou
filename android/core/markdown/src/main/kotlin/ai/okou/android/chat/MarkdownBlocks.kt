package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.markdown.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.tables.TableBlock

val MarkdownCardSpacing = 8.dp
val MarkdownBlockSpacing = 12.dp
// iOS `OkouMarkdownStyle`: a heading opens 24dp below the text before it and 16dp above its own
// text; a rule keeps 24dp on both sides.
private val MarkdownHeadingTopSpacing = 24.dp
private val MarkdownHeadingBottomSpacing = 16.dp
private val MarkdownRuleSpacing = 24.dp
// 13 x 6 dp inside a cell; each column keeps a readable floor (80 dp) plus its longest
// unbreakable non-CJK token (up to 160 dp) or media/card width, fitting inside the page whenever
// the floors fit and scrolling horizontally only when the floors themselves exceed it.
private val MarkdownTableHorizontalPadding = 13.dp
private val MarkdownTableCellPadding =
    PaddingValues(horizontal = MarkdownTableHorizontalPadding, vertical = 6.dp)
private val MarkdownTableColumnMinimum = 80.dp
private val MarkdownTableWordMaximum = 160.dp
private val MarkdownTableMediaWidth = 144.dp + MarkdownTableHorizontalPadding * 2
private val MarkdownTableCardWidth = 240.dp
private const val MarkdownTableWidthCacheEntries = 128
private const val MarkdownTableWideCharMinEm = 0.85f
private const val MarkdownTableNarrowCharMinEm = 0.20f

internal data class MarkdownTableWidthKey(
    val rows: List<List<MarkdownCell>>,
    val availablePx: Int,
    val density: Float,
    val fontScale: Float,
    val layoutDirection: LayoutDirection,
    val body: TextStyle,
    val showCards: Boolean,
    val hasInteractiveLinks: Boolean,
)

/**
 * Bounded disposable LRU cache of computed Markdown table column widths, scoped to a conversation
 * visit and cleared on dispose or thread change. Never saved to instance state.
 */
class MarkdownTableWidthCache(maxEntries: Int = MarkdownTableWidthCacheEntries) {
    private val entries = LruCache<MarkdownTableWidthKey, List<Dp>>(maxEntries)

    internal fun get(key: MarkdownTableWidthKey): List<Dp>? = entries.get(key)

    internal fun put(key: MarkdownTableWidthKey, widths: List<Dp>) {
        entries.put(key, widths)
    }

    internal fun size(): Int = entries.size()

    fun clear() {
        entries.evictAll()
    }
}

val LocalMarkdownTableWidthCache = compositionLocalOf<MarkdownTableWidthCache?> { null }
val LocalMarkdownTextMeasurer = compositionLocalOf<TextMeasurer?> { null }

/** Only a document reader supplies this. Paths follow block, list item and cell indices. */
val LocalMarkdownFind = compositionLocalOf<MarkdownFind?> { null }

interface MarkdownFind {
    @Composable fun decorate(path: String, text: AnnotatedString): MarkdownFindDecoration?
}

class MarkdownFindDecoration(
    val text: AnnotatedString,
    val modifier: Modifier,
    val onTextLayout: (TextLayoutResult) -> Unit,
)

class MarkdownHighlightSlots(
    val isHighlighted: (path: String) -> Boolean = { false },
    val applyModifier: @Composable (Modifier, path: String, padding: PaddingValues?) -> Modifier =
        { modifier, _, _ ->
            modifier
        },
)

val NoOpMarkdownHighlightSlots = MarkdownHighlightSlots()

typealias MarkdownActionSlot =
    @Composable
    (
        insert: MarkdownInsert.Action,
        focusPrefix: String,
        inlineText: @Composable () -> Unit,
    ) -> Unit

/** A detached, read-only image has no document path for navigation or Find. */
typealias MarkdownImageSlot = @Composable (image: MarkdownInsert.Image, path: String?) -> Unit

/**
 * Render-only spans retain the original Markdown offsets for copying, search and navigation. A
 * continuation in the next paragraph is already represented by the preceding gallery.
 */
data class MarkdownMediaSpan(
    val first: MarkdownInsert,
    val end: Int,
    val items: List<MarkdownMediaItem>,
)

enum class MarkdownImageLayout {
    Gallery,
    Grid,
    List,
}

private val layoutTitle = Regex("""(image_list|image_grid)(?: [1-9]\d{0,6}x[1-9]\d{0,6})?""")

fun String?.imageLayout(): MarkdownImageLayout =
    when (this?.let { layoutTitle.matchEntire(it) }?.groupValues?.get(1)) {
        "image_list" -> MarkdownImageLayout.List
        "image_grid" -> MarkdownImageLayout.Grid
        else -> MarkdownImageLayout.Gallery
    }

data class MarkdownMediaItem(
    val source: String,
    val label: String,
    val focusKey: String,
    val imageRatio: Double? = null,
    val layout: MarkdownImageLayout = MarkdownImageLayout.Gallery,
    val caption: String? = null,
)

class MarkdownEmbedSlots(
    val media: Map<String, List<MarkdownMediaSpan>> = emptyMap(),
    val renderMedia: (@Composable (List<MarkdownMediaItem>) -> Unit)? = null,
    val mermaidPreview: MermaidPreviewActions? = null,
    val htmlImages: HtmlPreviewImageResolver? = null,
    val renderCard: (@Composable (MarkdownInsert.Card, path: String) -> Unit)? = null,
    val renderAction: MarkdownActionSlot? = null,
    val renderImage: MarkdownImageSlot? = null,
    val copyTable: (suspend (MarkdownSource, path: String) -> String?)? = null,
)

val EmptyMarkdownEmbedSlots = MarkdownEmbedSlots()

fun optionsPreviewBlocks(
    source: String,
    interactiveLinks: Boolean,
    parseHooks: MarkdownParseHooks? = null,
): List<MarkdownBlock> =
    markdownBlocks(
        source = source,
        interactiveLinks = interactiveLinks,
        parseHooks = parseHooks,
        showCode = true,
        disableRawHtml = true,
        templateVariables = true,
    )

@Composable
fun OptionsPreviewMarkdown(
    source: String,
    links: ConversationLinkActions?,
    modifier: Modifier = Modifier,
    focusPrefix: String = "options-preview",
) {
    val interactiveLinks = links != null
    val blocks =
        remember(source, interactiveLinks) {
            optionsPreviewBlocks(source, interactiveLinks)
        }
    MarkdownBlocks(
        blocks = blocks,
        style = MaterialTheme.typography.bodyMedium,
        focusPrefix = focusPrefix,
        modifier = modifier,
        links = links,
        compactReply = true,
    )
}

@Composable
fun MarkdownBlocks(
    blocks: List<MarkdownBlock>,
    style: TextStyle,
    focusPrefix: String,
    modifier: Modifier = Modifier,
    embeds: MarkdownEmbedSlots = EmptyMarkdownEmbedSlots,
    highlights: MarkdownHighlightSlots = NoOpMarkdownHighlightSlots,
    links: ConversationLinkActions? = null,
    compactReply: Boolean = false,
    code: ConversationCodeBody? = null,
    parentHighlighted: Boolean = false,
    htmlBlockScope: String = focusPrefix,
    proseStartInset: Dp = 0.dp,
    measureFromEnd: (() -> Int)? = null,
) {
    val notes = (blocks.lastOrNull() as? MarkdownBlock.ListItems)?.items
    MarkdownFootnoteHost(notes, htmlBlockScope, links != null, embeds.renderImage) {
        MarkdownLayout(blocks, modifier, measureFromEnd) { indices, columnModifier ->
            MarkdownBlockColumn(
                blocks,
                style,
                focusPrefix,
                columnModifier,
                embeds,
                highlights,
                links,
                compactReply,
                path = "",
                code,
                parentHighlighted,
                htmlBlockScope,
                proseStartInset,
                indices,
            )
        }
    }
}

// Keep the groups anchored at the start so appending text does not move existing blocks.
private const val BlocksPerColumn = 3

private fun List<MarkdownBlock>.columnStart(last: Int): Int {
    // A single container can lay out hundreds of children. Measure the blocks below it
    // before deciding whether the viewport needs those children.
    var start = last
    while (start > 0 && start % BlocksPerColumn != 0) {
        when (this[start - 1]) {
            is MarkdownBlock.Table,
            is MarkdownBlock.ListItems,
            is MarkdownBlock.Quote -> break
            else -> start--
        }
    }
    return start
}

// The reverse list consumes a drag or fling delta before publishing its new offset.
// If one step can outrun the half-screen buffer, extend the rows before the list
// uses a partial height to advance to the previous message.
class MarkdownScrollAhead(private val viewportHeight: Int) : NestedScrollConnection {
    internal val mounted = mutableSetOf<MeasuredColumns>()
    internal var advance = 0
        private set

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available.y > viewportHeight / 2) {
            advance = available.y.toInt()
            for (columns in mounted) columns.extendIfPartial()
        }
        return Offset.Zero
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        advance = 0
        return Offset.Zero
    }
}

val LocalMarkdownScrollAhead = compositionLocalOf<MarkdownScrollAhead?> { null }

internal class MeasuredColumns : RemeasurementModifier {
    var first = Int.MAX_VALUE
    private lateinit var layout: Remeasurement

    override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
        layout = remeasurement
    }

    fun extendIfPartial() {
        if (first in 1 until Int.MAX_VALUE) layout.forceRemeasure()
    }
}

@Composable
private fun MarkdownLayout(
    blocks: List<MarkdownBlock>,
    modifier: Modifier,
    measureFromEnd: (() -> Int)?,
    column: @Composable (IntRange, Modifier) -> Unit,
) {
    // Keep a stream on the same layout path as it grows so a visible table retains its scroll.
    if (measureFromEnd == null || remember { blocks.columnStart(blocks.lastIndex) <= 0 }) {
        column(blocks.indices, modifier)
        return
    }
    // The reverse timeline anchors the bottom edge. Only add columns above the measured
    // suffix while this row is mounted, so scrolling back never drops focus or selection.
    val measured = remember { MeasuredColumns() }
    val demand = remember(measureFromEnd) { derivedStateOf(measureFromEnd) }
    val footnotes = LocalMarkdownFootnotes.current
    val scroll = LocalMarkdownScrollAhead.current
    if (scroll != null) {
        DisposableEffect(scroll, measured) {
            scroll.mounted.add(measured)
            onDispose { scroll.mounted.remove(measured) }
        }
    }
    SubcomposeLayout(modifier.then(measured)) { constraints ->
        // The reference itself handles the return request, so it must be composed first.
        val required = if (footnotes?.returnTo != null) Int.MAX_VALUE else demand.value
        val advance = scroll?.advance ?: 0
        val childConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val columns = mutableListOf<Placeable>()
        var height = 0
        var width = 0
        var last = blocks.lastIndex
        while (last >= 0) {
            if (last < measured.first && height - advance >= required) break
            val indices = blocks.columnStart(last)..last
            val placeable =
                subcompose(indices.first) { column(indices, Modifier) }
                    .single()
                    .measure(childConstraints)
            columns.add(placeable)
            measured.first = minOf(measured.first, indices.first)
            last = indices.first - 1
            height += placeable.height
            width = maxOf(width, placeable.width)
        }
        layout(constraints.constrainWidth(width), constraints.constrainHeight(height)) {
            var top = 0
            for (index in columns.indices.reversed()) {
                val child = columns[index]
                child.placeRelative(0, top)
                top += child.height
            }
        }
    }
}

private fun MarkdownContent.hasVisibleEmbeds(
    showMedia: Boolean,
    showCards: Boolean,
    showImages: Boolean,
    showActions: Boolean,
    spans: List<MarkdownMediaSpan>?,
): Boolean {
    if (spans.isNullOrEmpty()) {
        return (showCards && cards.isNotEmpty()) ||
            (showImages && images.isNotEmpty()) ||
            (showActions && actions.isNotEmpty())
    }
    if (showMedia && spans.any { it.items.isNotEmpty() }) return true
    fun List<MarkdownInsert>.hasUncovered(): Boolean = any { insert ->
        spans.none { insert.start >= it.first.start && insert.end <= it.end }
    }
    return (showCards && cards.hasUncovered()) ||
        (showImages && images.hasUncovered()) ||
        (showActions && actions.hasUncovered())
}

fun List<MarkdownBlock>.hasTopLevelFramedSurface(
    embeds: MarkdownEmbedSlots,
    compactReply: Boolean,
): Boolean = hasFramedSurface(embeds, compactReply, path = "")

private fun List<MarkdownBlock>.hasFramedSurface(
    embeds: MarkdownEmbedSlots,
    compactReply: Boolean,
    path: String,
): Boolean {
    val showMedia = embeds.renderMedia != null
    val showCards = embeds.renderCard != null && !compactReply
    val showImages = embeds.renderImage != null
    val showActions = embeds.renderAction != null
    return withIndex().any { (index, block) ->
        val blockPath = "$path$index"
        when (block) {
            is MarkdownBlock.Table,
            is MarkdownBlock.Code -> true
            is MarkdownBlock.Quote ->
                block.isStandaloneCardOnly(showCards, showImages) &&
                    block.blocks.hasFramedSurface(embeds, compactReply, "$blockPath/")
            is MarkdownBlock.Paragraph ->
                block.content.hasVisibleEmbeds(
                    showMedia = showMedia,
                    showCards = showCards,
                    showImages = showImages,
                    showActions = showActions,
                    spans = embeds.media[blockPath],
                )
            is MarkdownBlock.Math,
            is MarkdownBlock.Divider,
            is MarkdownBlock.ListItems -> false
        }
    }
}

// A media link rendered in the gallery is no longer a separate resource card.
private fun MarkdownBlock.endsWithGallery(spans: List<MarkdownMediaSpan>?): Boolean {
    val end = spans?.lastOrNull()?.end ?: return false
    return this is MarkdownBlock.Paragraph && text.text.substring(end).isBlank()
}

@Composable
private fun MarkdownBlockColumn(
    blocks: List<MarkdownBlock>,
    style: TextStyle,
    focusPrefix: String,
    modifier: Modifier = Modifier,
    embeds: MarkdownEmbedSlots,
    highlights: MarkdownHighlightSlots,
    links: ConversationLinkActions?,
    compactReply: Boolean,
    path: String,
    code: ConversationCodeBody?,
    parentHighlighted: Boolean,
    htmlBlockScope: String,
    proseStartInset: Dp = 0.dp,
    indices: IntRange = blocks.indices,
) {
    val showMedia = embeds.renderMedia != null
    val showCards = embeds.renderCard != null && !compactReply
    val showInlineImages = embeds.renderImage != null
    val showActions = embeds.renderAction != null
    val colors = MaterialTheme.colorScheme
    val okouColors = LocalOkouColors.current
    val density = LocalDensity.current
    Column(modifier) {
        for (index in indices) {
            val block = blocks[index]
            val previous = blocks.getOrNull(index - 1)
            val previousEndsWithCard =
                previous?.endsWithVisibleCard(showCards) == true &&
                    !previous.endsWithGallery(embeds.media["$path${index - 1}"])
            val currentStartsWithCard = block.startsWithVisibleCard(showCards)
            val spacing =
                when {
                    previousEndsWithCard && currentStartsWithCard -> MarkdownCardSpacing
                    block is MarkdownBlock.Divider || previous is MarkdownBlock.Divider ->
                        MarkdownRuleSpacing
                    compactReply -> MarkdownBlockSpacing
                    block.isHeading() -> MarkdownHeadingTopSpacing
                    previous?.isHeading() == true -> MarkdownHeadingBottomSpacing
                    else -> MarkdownBlockSpacing
                }
            val blockPath = "$path$index"
            val topSpacing = if (index == 0) 0.dp else spacing
            val paragraphHasEmbeds =
                block is MarkdownBlock.Paragraph &&
                    block.content.hasVisibleEmbeds(
                        showMedia = showMedia,
                        showCards = showCards,
                        showImages = showInlineImages,
                        showActions = showActions,
                        spans = embeds.media[blockPath],
                    )
            val insetBlock =
                proseStartInset > 0.dp &&
                    when (block) {
                        is MarkdownBlock.Table,
                        is MarkdownBlock.Code -> false
                        is MarkdownBlock.Quote ->
                            !block.isStandaloneCardOnly(showCards, showInlineImages)
                        is MarkdownBlock.Paragraph -> !paragraphHasEmbeds
                        is MarkdownBlock.Math,
                        is MarkdownBlock.Divider,
                        is MarkdownBlock.ListItems -> true
                    }
            val blockPadding =
                when {
                    insetBlock -> Modifier.padding(start = proseStartInset, top = topSpacing)
                    topSpacing > 0.dp -> Modifier.padding(top = topSpacing)
                    else -> Modifier
                }
            val blockModifier = highlights.applyModifier(blockPadding, blockPath, null)
            val highlighted = highlights.isHighlighted(blockPath)
            val blockHighlighted = parentHighlighted || highlighted
            val contentStyle =
                if (highlighted) style.copy(color = colors.onSecondaryContainer) else style
            when (block) {
                is MarkdownBlock.Math ->
                    ConversationDisplayMath(
                        block.formula,
                        contentStyle,
                        blockModifier,
                        fenced = block.fenced,
                    )
                is MarkdownBlock.Code -> {
                    val source: @Composable () -> Unit = {
                        ConversationCodeCard(
                            block.source,
                            code,
                            blockPath,
                            blockModifier,
                            embeds.mermaidPreview,
                        )
                    }
                    if (block.htmlPreview) {
                        ConversationHtmlPreview(
                            block.source,
                            "$htmlBlockScope/$blockPath",
                            embeds.htmlImages,
                            blockModifier,
                            source,
                        )
                    } else source()
                }
                is MarkdownBlock.Divider ->
                    Box(blockModifier) {
                        HorizontalDivider(
                            modifier = Modifier.testTag("conversation_markdown_divider"),
                            thickness = OkouSpace.hairline,
                            color =
                                if (blockHighlighted) colors.onSecondaryContainer
                                else colors.outlineVariant,
                        )
                    }
                is MarkdownBlock.Quote ->
                    if (block.isStandaloneCardOnly(showCards, showInlineImages)) {
                        MarkdownBlockColumn(
                            block.blocks,
                            contentStyle,
                            "$focusPrefix/$index",
                            blockModifier,
                            embeds,
                            highlights,
                            links,
                            compactReply,
                            "$blockPath/",
                            code,
                            blockHighlighted,
                            htmlBlockScope,
                            proseStartInset,
                        )
                    } else {
                        // Web: a 3dp gray-300 rule, 10dp from muted-foreground text.
                        val borderColor =
                            if (blockHighlighted) colors.onSecondaryContainer
                            else okouColors.tokens.gray300
                        val quoteStyle =
                            if (blockHighlighted) contentStyle
                            else contentStyle.copy(color = colors.onSurfaceVariant)
                        Box(blockModifier) {
                            Box(
                                Modifier.testTag("conversation_markdown_quote")
                                    .drawBehind {
                                        val width = OkouSpace.three.toPx()
                                        val x =
                                            if (layoutDirection == LayoutDirection.Ltr) width / 2f
                                            else size.width - width / 2f
                                        drawLine(
                                            borderColor,
                                            Offset(x, 0f),
                                            Offset(x, size.height),
                                            width,
                                        )
                                    }
                                    .padding(start = OkouSpace.three + OkouSpace.ten),
                            ) {
                                MarkdownBlockColumn(
                                    block.blocks,
                                    quoteStyle,
                                    "$focusPrefix/$index",
                                    embeds = embeds,
                                    highlights = highlights,
                                    links = links,
                                    compactReply = compactReply,
                                    path = "$blockPath/",
                                    code = code,
                                    parentHighlighted = blockHighlighted,
                                    htmlBlockScope = htmlBlockScope,
                                )
                            }
                        }
                    }
                is MarkdownBlock.Table ->
                    MarkdownTable(
                        block,
                        blockModifier,
                        blockHighlighted,
                        "$focusPrefix/$index",
                        links,
                        embeds,
                        showCards,
                        highlights,
                        blockPath,
                    )
                is MarkdownBlock.ListItems ->
                    Column(blockModifier) {
                        for ((itemIndex, item) in block.items.withIndex()) {
                            val afterCard =
                                block.items
                                    .getOrNull(itemIndex - 1)
                                    ?.endsWithVisibleCard(showCards) == true
                            val beforeCard = item.startsWithVisibleCard(showCards)
                            val adjacentImage =
                                item.blocks.firstOrNull()?.startsWithImage() == true ||
                                    block.items
                                        .getOrNull(itemIndex - 1)
                                        ?.blocks
                                        ?.lastOrNull()
                                        ?.endsWithImage() == true
                            val itemSpacing =
                                when {
                                    afterCard && beforeCard -> MarkdownCardSpacing
                                    afterCard || beforeCard || adjacentImage -> MarkdownBlockSpacing
                                    else -> 6.dp
                                }
                            Row(
                                if (itemIndex == 0) Modifier
                                else Modifier.padding(top = itemSpacing),
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                if (item.marker.isNotEmpty()) {
                                    Text(
                                        item.marker,
                                        Modifier.widthIn(min = 16.dp),
                                        style = contentStyle,
                                    )
                                }
                                val taskChecked = item.taskChecked
                                if (taskChecked != null) {
                                    val iconBoxHeight =
                                        with(density) {
                                            val lineHeight =
                                                if (contentStyle.lineHeight.isSpecified) {
                                                    contentStyle.lineHeight
                                                } else {
                                                    contentStyle.fontSize
                                                }
                                            if (lineHeight.isSpecified) {
                                                maxOf(20.dp, lineHeight.toDp())
                                            } else {
                                                24.dp
                                            }
                                        }
                                    val iconTint =
                                        when {
                                            blockHighlighted -> colors.onSecondaryContainer
                                            taskChecked -> colors.primary
                                            else -> colors.onSurfaceVariant
                                        }
                                    Box(
                                        Modifier.height(iconBoxHeight),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            painter =
                                                painterResource(
                                                    if (taskChecked) R.drawable.okou_ic_check_box
                                                    else R.drawable.okou_ic_check_box_outline_blank,
                                                ),
                                            contentDescription =
                                                stringResource(
                                                    if (taskChecked) {
                                                        R.string.conversation_task_completed
                                                    } else {
                                                        R.string.conversation_task_incomplete
                                                    },
                                                ),
                                            modifier = Modifier.size(20.dp),
                                            tint = iconTint,
                                        )
                                    }
                                }
                                MarkdownBlockColumn(
                                    item.blocks,
                                    contentStyle,
                                    "$focusPrefix/$index/$itemIndex",
                                    Modifier.weight(1f),
                                    embeds = embeds,
                                    highlights = highlights,
                                    links = links,
                                    compactReply = compactReply,
                                    path = "$blockPath/$itemIndex/",
                                    code = code,
                                    parentHighlighted = blockHighlighted,
                                    htmlBlockScope = htmlBlockScope,
                                )
                            }
                            item.footnote?.let { FootnoteReturnActions(it) }
                        }
                    }
                is MarkdownBlock.Paragraph -> {
                    // iOS `OkouMarkdownHeadingStyle`: H1 Title, H2 Title 2, deeper levels
                    // Headline, all semibold; H6 steps back to muted-foreground.
                    val typography = MaterialTheme.typography
                    val headingColor =
                        if (block.heading >= 6 && !blockHighlighted) colors.onSurfaceVariant
                        else contentStyle.color
                    val blockStyle =
                        when {
                            block.heading == 0 -> contentStyle
                            compactReply -> contentStyle.copy(fontWeight = FontWeight.SemiBold)
                            block.heading == 1 ->
                                typography.headlineMedium.copy(
                                    color = headingColor,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            block.heading == 2 ->
                                typography.titleLarge.copy(
                                    color = headingColor,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            block.heading in 3..6 ->
                                typography.titleMedium.copy(
                                    color = headingColor,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            else -> contentStyle
                        }
                    MarkdownContentView(
                        block.content,
                        blockStyle,
                        "$focusPrefix/$index",
                        links,
                        blockModifier,
                        embeds,
                        showCards,
                        blockPath,
                        proseStartInset = if (paragraphHasEmbeds) proseStartInset else 0.dp,
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownContentView(
    content: MarkdownContent,
    style: TextStyle,
    focusPrefix: String,
    links: ConversationLinkActions?,
    modifier: Modifier,
    embeds: MarkdownEmbedSlots,
    showCards: Boolean,
    path: String,
    alignment: TextAlign? = null,
    proseStartInset: Dp = 0.dp,
) {
    val text = content.text
    val showImages = embeds.renderImage != null
    val showActions = embeds.renderAction != null
    val spans = embeds.media[path].orEmpty()
    val inserts =
        remember(content, showCards, showImages, showActions, spans) {
            val images = content.images.takeIf { showImages }.orEmpty()
            val cards = content.cards.takeIf { showCards }.orEmpty()
            val actions = content.actions.takeIf { showActions }.orEmpty()
            val original = images + cards + actions
            val visible =
                if (spans.isEmpty()) original
                else
                    original.filterNot { insert ->
                        spans.any { insert.start >= it.first.start && insert.end <= it.end }
                    } + spans.map { it.first }
            visible.sortedWith(
                compareBy<MarkdownInsert>({ it.start }, { it.end }),
            )
        }
    if (inserts.isEmpty()) {
        ConversationLinkText(text, style, focusPrefix, links, modifier, alignment, findPath = path)
        return
    }
    // A continuation rendered entirely in the preceding gallery needs no paragraph padding.
    val continuation = spans.singleOrNull()
    if (
        continuation != null &&
            continuation.items.isEmpty() &&
            inserts.size == 1 &&
            text.text.substring(continuation.end).isBlank()
    )
        return
    val omitStandaloneWrappers =
        inserts.size == 1 &&
            (inserts[0] is MarkdownInsert.Card || inserts[0] is MarkdownInsert.Action) &&
            isStandaloneCardWrapper(
                text.text.substring(0, inserts[0].start),
                text.text.substring(inserts[0].end),
            )
    val proseModifier =
        if (proseStartInset > 0.dp) Modifier.padding(start = proseStartInset) else Modifier
    Column(modifier) {
        var start = 0
        var previous: MarkdownInsert? = null
        for (insert in inserts) {
            val span = spans.firstOrNull { it.first == insert }
            if (span != null && span.items.isEmpty()) {
                start = span.end
                continue
            }
            val beforeEnd =
                if (
                    !omitStandaloneWrappers &&
                        insert is MarkdownInsert.Action &&
                        insert.retainsLabel
                ) {
                    insert.end
                } else insert.start
            val before =
                if (omitStandaloneWrappers) AnnotatedString("")
                else text.subSequence(start, beforeEnd)
            if (before.isNotBlank()) {
                if (previous != null) Spacer(Modifier.height(MarkdownBlockSpacing))
                ConversationLinkText(
                    before,
                    style,
                    focusPrefix,
                    links,
                    modifier = proseModifier,
                    alignment = alignment,
                    findPath = "$path/$start",
                )
                Spacer(Modifier.height(MarkdownBlockSpacing))
            } else if (previous != null) {
                Spacer(
                    Modifier.height(
                        if (previous.isCardInsert && insert.isCardInsert) MarkdownCardSpacing
                        else MarkdownBlockSpacing,
                    ),
                )
            }
            if (span != null) {
                embeds.renderMedia?.invoke(span.items)
            } else
                when (insert) {
                    is MarkdownInsert.Card -> embeds.renderCard?.invoke(insert, path)
                    is MarkdownInsert.Action ->
                        embeds.renderAction?.invoke(insert, focusPrefix) {
                            ConversationLinkText(
                                text.subSequence(insert.start, insert.end),
                                style,
                                focusPrefix,
                                links,
                                modifier = proseModifier,
                                alignment = alignment,
                            )
                        }
                    is MarkdownInsert.Image -> embeds.renderImage?.invoke(insert, path)
                }
            start = span?.end ?: insert.end
            previous = insert
        }
        val after =
            if (omitStandaloneWrappers) AnnotatedString("")
            else text.subSequence(start, text.length)
        if (after.isNotBlank()) {
            if (previous != null) Spacer(Modifier.height(MarkdownBlockSpacing))
            ConversationLinkText(
                after,
                style,
                focusPrefix,
                links,
                modifier = proseModifier,
                alignment = alignment,
                findPath = "$path/$start",
            )
        }
    }
}

@Composable
private fun tableColumnWidths(
    rows: List<List<MarkdownCell>>,
    available: Dp,
    showCards: Boolean,
    links: ConversationLinkActions?,
): List<Dp> {
    val cache = LocalMarkdownTableWidthCache.current
    val measurer = LocalMarkdownTextMeasurer.current ?: rememberTextMeasurer()
    val body = MaterialTheme.typography.bodyLarge
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val availablePx = with(density) { available.roundToPx() }
    // Changes to focus and open callbacks do not affect link styling.
    val mailOnly = links?.takeUnless { it.canOpenNonMail }?.isNativeMail
    return remember(
        rows,
        cache,
        measurer,
        body,
        density,
        layoutDirection,
        available,
        availablePx,
        showCards,
        links?.canOpenNonMail,
        mailOnly,
    ) {
        if (cache != null && mailOnly == null) {
            val key =
                MarkdownTableWidthKey(
                    rows = rows,
                    availablePx = availablePx,
                    density = density.density,
                    fontScale = density.fontScale,
                    layoutDirection = layoutDirection,
                    body = body,
                    showCards = showCards,
                    hasInteractiveLinks = links != null,
                )
            val cached = cache.get(key)
            if (cached != null) return@remember cached
            val computed =
                computeTableColumnWidths(
                    rows = rows,
                    available = available,
                    showCards = showCards,
                    links = links,
                    measurer = measurer,
                    body = body,
                    density = density,
                    layoutDirection = layoutDirection,
                )
            cache.put(key, computed)
            computed
        } else {
            computeTableColumnWidths(
                rows = rows,
                available = available,
                showCards = showCards,
                links = links,
                measurer = measurer,
                body = body,
                density = density,
                layoutDirection = layoutDirection,
            )
        }
    }
}

internal fun computeTableColumnWidths(
    rows: List<List<MarkdownCell>>,
    available: Dp,
    showCards: Boolean,
    links: ConversationLinkActions?,
    measurer: TextMeasurer,
    body: TextStyle,
    density: Density,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
): List<Dp> =
    with(density) {
        val wordCap = MarkdownTableWordMaximum + MarkdownTableHorizontalPadding * 2
        val maximum = maxOf(available, wordCap)
        val header = body.copy(fontWeight = FontWeight.SemiBold)
        // Modifier.padding rounds each side separately; one more pixel keeps a width that is
        // rounded to dp and back from wrapping its own text.
        val padding = MarkdownTableHorizontalPadding.roundToPx() * 2 + 1
        val maxContentPx = (maximum.roundToPx() - padding).coerceAtLeast(1)
        val cellConstraints = Constraints(maxWidth = maxContentPx)
        val wordMaxContentPx = (wordCap.roundToPx() - padding).coerceAtLeast(1)
        val wordConstraints = Constraints(maxWidth = wordMaxContentPx)

        fun width(
            text: AnnotatedString,
            style: TextStyle,
            constraints: Constraints,
            cap: Dp,
        ): Dp {
            if (text.isEmpty()) return 0.dp
            if (exceedsWidthLowerBound(text, style, constraints.maxWidth)) return cap
            val textWidth =
                measurer.conversationTextWidth(
                    text,
                    style,
                    constraints,
                    density,
                    links,
                    layoutDirection,
                )
            return if (textWidth >= constraints.maxWidth) cap else (textWidth + padding).toDp()
        }

        val columnCount = rows.first().size
        val natural = ArrayList<Dp>(columnCount)
        val floors = ArrayList<Dp>(columnCount)
        for (column in 0 until columnCount) {
            var headerText: AnnotatedString? = null
            var sample0: AnnotatedString? = null
            var sample1: AnnotatedString? = null
            var sample2: AnnotatedString? = null
            var wordCell: AnnotatedString? = null
            var wordStart = 0
            var wordEnd = 0
            var hasCard = false
            var hasImage = false
            for (rowIndex in rows.indices) {
                val content = rows[rowIndex].getOrNull(column)?.content ?: continue
                if (showCards && !hasCard && content.cards.isNotEmpty()) hasCard = true
                if (!hasImage && content.images.isNotEmpty()) hasImage = true
                val text = content.text
                if (rowIndex == 0) {
                    headerText = text
                } else if (text.isNotEmpty()) {
                    val len = text.length
                    if (sample0 == null || len > sample0.length) {
                        sample2 = sample1
                        sample1 = sample0
                        sample0 = text
                    } else if (sample1 == null || len > sample1.length) {
                        sample2 = sample1
                        sample1 = text
                    } else if (sample2 == null || len > sample2.length) {
                        sample2 = text
                    }
                }
                scanLongestUnbreakableToken(text.text) { start, end ->
                    if (end - start > wordEnd - wordStart) {
                        wordCell = text
                        wordStart = start
                        wordEnd = end
                    }
                }
            }
            val media =
                when {
                    // Leave room for both labels between the thumbnail and chevron.
                    hasCard -> MarkdownTableCardWidth
                    hasImage -> MarkdownTableMediaWidth
                    else -> 0.dp
                }
            var wanted =
                maxOf(
                    headerText?.let { width(it, header, cellConstraints, maximum) } ?: 0.dp,
                    media,
                )
            if (wanted < maximum && sample0 != null) {
                wanted = maxOf(wanted, width(sample0, body, cellConstraints, maximum))
            }
            if (wanted < maximum && sample1 != null) {
                wanted = maxOf(wanted, width(sample1, body, cellConstraints, maximum))
            }
            if (wanted < maximum && sample2 != null) {
                wanted = maxOf(wanted, width(sample2, body, cellConstraints, maximum))
            }
            val baseFloor = maxOf(MarkdownTableColumnMinimum, media)
            val longestWord =
                if (wordCell == null || wanted <= baseFloor) {
                    0.dp
                } else if (
                    exceedsWidthLowerBound(wordCell, header, wordMaxContentPx, wordStart, wordEnd)
                ) {
                    wordCap
                } else {
                    val slice =
                        if (wordStart == 0 && wordEnd == wordCell.length) wordCell
                        else wordCell.subSequence(wordStart, wordEnd)
                    val measured =
                        measurer.conversationTextWidth(
                            slice,
                            header,
                            wordConstraints,
                            density,
                            links,
                            layoutDirection,
                        )
                    if (measured >= wordMaxContentPx) wordCap else (measured + padding).toDp()
                }
            natural.add(wanted)
            floors.add(minOf(wanted, maxOf(longestWord, baseFloor)))
        }
        sharedColumnWidths(natural, floors, available)
    }

internal data class TableTokenRange(val start: Int, val end: Int) {
    val length: Int
        get() = end - start
}

internal fun isTableBreakableCodePoint(codePoint: Int): Boolean {
    if (Character.isWhitespace(codePoint) || Character.isIdeographic(codePoint)) return true
    if (codePoint < 0x1100) return false
    return when (Character.UnicodeScript.of(codePoint)) {
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL,
        Character.UnicodeScript.BOPOMOFO -> true
        else -> isCjkPunctuation(codePoint)
    }
}

private fun isCjkPunctuation(codePoint: Int): Boolean =
    codePoint in 0x3000..0x303F ||
        codePoint in 0x3099..0x309C ||
        codePoint == 0x30A0 ||
        codePoint == 0x30FB ||
        codePoint == 0x30FC ||
        codePoint in 0xFE30..0xFE4F ||
        codePoint in 0xFF01..0xFF60 ||
        codePoint in 0xFFE0..0xFFEE

private inline fun scanLongestUnbreakableToken(
    text: String,
    onLongest: (start: Int, end: Int) -> Unit,
) {
    var bestStart = -1
    var bestEnd = -1
    var tokenStart = -1
    var index = 0
    val length = text.length
    while (index < length) {
        val codePoint = text.codePointAt(index)
        val step = Character.charCount(codePoint)
        if (isTableBreakableCodePoint(codePoint)) {
            if (tokenStart >= 0) {
                if (index - tokenStart > bestEnd - bestStart) {
                    bestStart = tokenStart
                    bestEnd = index
                }
                tokenStart = -1
            }
        } else if (tokenStart < 0) {
            tokenStart = index
        }
        index += step
    }
    if (tokenStart >= 0 && length - tokenStart > bestEnd - bestStart) {
        bestStart = tokenStart
        bestEnd = length
    }
    if (bestStart >= 0) onLongest(bestStart, bestEnd)
}

/**
 * Finds the longest unbreakable token (Latin word, identifier, number, or URL) in [text], treating
 * whitespace, CJK/ideographic scripts, and CJK punctuation as breakable.
 */
internal fun longestUnbreakableToken(text: String): TableTokenRange? {
    var result: TableTokenRange? = null
    scanLongestUnbreakableToken(text) { start, end -> result = TableTokenRange(start, end) }
    return result
}

private fun Density.minimumSpanFontScale(
    text: AnnotatedString,
    baseFontSizePx: Float,
    start: Int,
    end: Int,
): Float {
    var scale = 1f
    for (span in text.spanStyles) {
        if (span.end <= start || span.start >= end) continue
        if (span.item.letterSpacing.isSpecified && span.item.letterSpacing.value < 0f) return 0f
        val size = span.item.fontSize
        if (!size.isSpecified) continue
        val spanScale =
            when {
                size.isEm -> size.value
                size.isSp -> size.toPx() / baseFontSizePx
                else -> 1f
            }
        if (spanScale < scale) scale = spanScale
    }
    return scale
}

internal fun Density.exceedsWidthLowerBound(
    text: AnnotatedString,
    style: TextStyle,
    maxContentPx: Int,
    start: Int = 0,
    end: Int = text.length,
): Boolean {
    if (end <= start || maxContentPx <= 0) return false
    if (style.letterSpacing.isSpecified && style.letterSpacing.value < 0f) return false
    val baseFontSizePx =
        when {
            style.fontSize.isSp -> style.fontSize.toPx()
            !style.fontSize.isSpecified -> 16.sp.toPx()
            else -> return false
        }
    if (baseFontSizePx <= 0f) return false
    val spanScale =
        if (text.spanStyles.isEmpty()) 1f
        else minimumSpanFontScale(text, baseFontSizePx, start, end)
    if (spanScale <= 0f) return false
    val unitPx = baseFontSizePx * spanScale
    val raw = text.text
    var lineEm = 0f
    var index = start
    while (index < end) {
        val codePoint = raw.codePointAt(index)
        index += Character.charCount(codePoint)
        if (codePoint == '\n'.code || codePoint == '\r'.code) {
            lineEm = 0f
            continue
        }
        val charEm =
            when (Character.getType(codePoint).toByte()) {
                Character.NON_SPACING_MARK,
                Character.ENCLOSING_MARK,
                Character.COMBINING_SPACING_MARK,
                Character.FORMAT,
                Character.CONTROL -> 0f
                else ->
                    if (Character.isIdeographic(codePoint)) {
                        MarkdownTableWideCharMinEm
                    } else {
                        MarkdownTableNarrowCharMinEm
                    }
            }
        lineEm += charEm
        if (lineEm * unitPx >= maxContentPx) return true
    }
    return false
}

/**
 * Natural column widths while they fit the viewport; otherwise distribute the viewport slack above
 * each column's floor, and overflow horizontally to [floors] only when the floors themselves exceed
 * [available] (matching Web `w-full max-w-full`).
 */
internal fun sharedColumnWidths(natural: List<Dp>, floors: List<Dp>, available: Dp): List<Dp> {
    val total = natural.fold(0.dp, Dp::plus)
    if (total <= available) return natural
    val floorTotal = floors.fold(0.dp, Dp::plus)
    if (floorTotal >= available) return floors
    val target = minOf(total, available)
    val slackTotal = total - floorTotal
    if (slackTotal <= 0.dp || target <= floorTotal) return floors
    return natural.mapIndexed { column, width ->
        floors[column] + (target - floorTotal) * ((width - floors[column]) / slackTotal)
    }
}

/** Copies the whole table as Markdown, for a reader that cannot select across its cells. */
@Composable
private fun rememberTableCopy(
    source: MarkdownSource,
    path: String,
    copy: ConversationCopyActions,
    copyTable: (suspend (MarkdownSource, String) -> String?)?,
): () -> Unit {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val latestInteractive by rememberUpdatedState(LocalDestinationInteractive.current)
    val latestCopyTable by rememberUpdatedState(copyTable)
    return copyTable@{
        if (!latestInteractive) return@copyTable
        copy.job.launch(scope) {
            val customCopy = latestCopyTable
            val text =
                if (customCopy != null) {
                    customCopy(source, path)
                } else {
                    withContext(Dispatchers.Default) {
                        val document =
                            if (mayContainUrlCandidate(source.text)) {
                                parseConversationMarkdownWithLinks(source.text)
                            } else {
                                parseCodeMarkdownDocument(source.text)
                            }
                        (document.markdownBlockAt(path) as? TableBlock)?.markdownForCopy(
                            MarkdownCopyHooks(imageLabel = ""),
                            source.timeFormat,
                        )
                    }
                }
            if (text == null) {
                copy.feedback(
                    CopyFeedbackNotice(
                        UiR.string.conversation_table_copy_failed,
                        isError = true,
                    ),
                )
            } else {
                clipboard
                    .copyPlainTextWithFeedback(
                        text,
                        UiR.string.conversation_table_copied,
                        UiR.string.conversation_table_copy_failed,
                    )
                    ?.let(copy.feedback)
            }
        }
    }
}

@Composable
private fun MarkdownTable(
    table: MarkdownBlock.Table,
    modifier: Modifier,
    highlighted: Boolean,
    focusPrefix: String,
    links: ConversationLinkActions?,
    embeds: MarkdownEmbedSlots,
    showCards: Boolean,
    highlights: MarkdownHighlightSlots,
    path: String,
) {
    val rows = table.rows
    if (rows.firstOrNull().isNullOrEmpty()) return
    val colors = MaterialTheme.colorScheme
    val okouColors = LocalOkouColors.current
    BoxWithConstraints(modifier) {
        val widths = tableColumnWidths(rows, maxWidth, showCards = showCards, links = links)
        val gridWidth = widths.fold(0.dp, Dp::plus)
        val label = stringResource(R.string.conversation_table)
        val copyLabel = stringResource(UiR.string.conversation_table_copy)
        val copyTable =
            LocalConversationCopy.current?.let {
                rememberTableCopy(table.source, path, it, embeds.copyTable)
            }
        // Web `.wmde-markdown table`: a gray-400 hairline at an 8dp corner, the header row on the
        // selected layer, every second row on the hover layer, and no cell dividers.
        Surface(
            Modifier.width(gridWidth).conversationFrame().testTag("conversation_table").semantics {
                contentDescription = label
                if (copyTable != null)
                    customActions =
                        listOf(
                            CustomAccessibilityAction(copyLabel) {
                                copyTable()
                                true
                            },
                        )
            },
            shape = RoundedCornerShape(OkouRadius.small),
            color = if (highlighted) colors.secondaryContainer else colors.background,
            contentColor = if (highlighted) colors.onSecondaryContainer else colors.onSurface,
            border = BorderStroke(OkouSpace.hairline, okouColors.tokens.gray400),
        ) {
            Column(
                Modifier.pagerAwareHorizontalScroll(rememberScrollState()).width(gridWidth),
            ) {
                for ((index, row) in rows.withIndex()) {
                    Row(
                        when {
                            highlighted -> Modifier
                            index == 0 -> Modifier.background(okouColors.fillSelected)
                            index % 2 == 0 -> Modifier.background(okouColors.fillHover)
                            else -> Modifier
                        },
                    ) {
                        for ((column, cell) in row.withIndex()) {
                            val cellPath = "$path/$index/$column"
                            val cellHighlighted = highlights.isHighlighted(cellPath)
                            val cellStyle =
                                MaterialTheme.typography.bodyLarge.copy(
                                    fontWeight = if (index == 0) FontWeight.SemiBold else null,
                                )
                            val cellModifier =
                                highlights
                                    .applyModifier(
                                        Modifier.width(widths[column]),
                                        cellPath,
                                        MarkdownTableCellPadding,
                                    )
                                    .padding(MarkdownTableCellPadding)
                            MarkdownContentView(
                                cell.content,
                                if (cellHighlighted)
                                    cellStyle.copy(color = colors.onSecondaryContainer)
                                else cellStyle,
                                "$focusPrefix/$index/$column",
                                links,
                                cellModifier,
                                embeds,
                                showCards,
                                cellPath,
                                alignment = cell.alignment,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun MarkdownBlock.isHeading() = this is MarkdownBlock.Paragraph && heading > 0
