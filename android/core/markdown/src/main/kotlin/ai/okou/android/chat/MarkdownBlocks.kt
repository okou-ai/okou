package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.markdown.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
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
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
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
// iOS `MessageTableLayout`: 13 x 6 dp inside a cell; a column never drops below its longest word,
// up to 160 dp, and a table wider than the page shares up to one and a half pages.
private val MarkdownTableHorizontalPadding = 13.dp
private val MarkdownTableCellPadding =
    PaddingValues(horizontal = MarkdownTableHorizontalPadding, vertical = 6.dp)
private val MarkdownTableWordMaximum = 160.dp
private val MarkdownTableMediaWidth = 144.dp + MarkdownTableHorizontalPadding * 2
private val MarkdownTableCardWidth = 240.dp
private const val MarkdownTableOverflow = 1.5f
private const val MarkdownTableWidthSamples = 3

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

data class MarkdownMediaItem(
    val source: String,
    val label: String,
    val focusKey: String,
    val imageRatio: Double? = null,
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
    embeds: MarkdownEmbedSlots = MarkdownEmbedSlots(),
    highlights: MarkdownHighlightSlots = MarkdownHighlightSlots(),
    links: ConversationLinkActions? = null,
    compactReply: Boolean = false,
    code: ConversationCodeBody? = null,
    parentHighlighted: Boolean = false,
    htmlBlockScope: String = focusPrefix,
) {
    val notes = (blocks.lastOrNull() as? MarkdownBlock.ListItems)?.items
    MarkdownFootnoteHost(notes, htmlBlockScope, links != null, embeds.renderImage) {
        MarkdownBlockColumn(
            blocks,
            style,
            focusPrefix,
            modifier,
            embeds,
            highlights,
            links,
            compactReply,
            path = "",
            code,
            parentHighlighted,
            htmlBlockScope,
        )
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
) {
    val showCards = embeds.renderCard != null && !compactReply
    val showInlineImages = embeds.renderImage != null
    val colors = MaterialTheme.colorScheme
    val okouColors = LocalOkouColors.current
    val density = LocalDensity.current
    Column(modifier) {
        for ((index, block) in blocks.withIndex()) {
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
            val blockModifier =
                highlights.applyModifier(
                    if (index == 0) Modifier else Modifier.padding(top = spacing),
                    blockPath,
                    null,
                )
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
    val measurer = rememberTextMeasurer()
    val body = MaterialTheme.typography.bodyLarge
    val density = LocalDensity.current
    // Changes to focus and open callbacks do not affect link styling.
    val mailOnly = links?.takeUnless { it.canOpenNonMail }?.isNativeMail
    return remember(
        rows,
        measurer,
        body,
        density,
        available,
        showCards,
        links?.canOpenNonMail,
        mailOnly,
    ) {
        with(density) {
            val maximum = available * MarkdownTableOverflow
            val header = body.copy(fontWeight = FontWeight.SemiBold)
            // Modifier.padding rounds each side separately; one more pixel keeps a width that is
            // rounded to dp and back from wrapping its own text.
            val padding = MarkdownTableHorizontalPadding.roundToPx() * 2 + 1
            val constraints =
                Constraints(maxWidth = (maximum.roundToPx() - padding).coerceAtLeast(1))
            fun width(text: AnnotatedString, style: TextStyle): Dp {
                if (text.isEmpty()) return 0.dp
                val textWidth =
                    measurer.conversationTextWidth(text, style, constraints, density, links)
                return (textWidth + padding).toDp()
            }
            val natural = mutableListOf<Dp>()
            val floors = mutableListOf<Dp>()
            for (column in rows.first().indices) {
                val cells = rows.mapNotNull { it.getOrNull(column)?.content }
                // Bound the extra text layout to the header and the longest body cells.
                val samples =
                    cells
                        .drop(1)
                        .map { it.text }
                        .sortedByDescending { it.length }
                        .take(MarkdownTableWidthSamples)
                val word =
                    cells.flatMap { it.text.words() }.maxByOrNull { it.length }
                        ?: AnnotatedString("")
                val media =
                    when {
                        // Leave room for both labels between the thumbnail and chevron.
                        showCards && cells.any { it.cards.isNotEmpty() } -> MarkdownTableCardWidth
                        cells.any { it.images.isNotEmpty() } -> MarkdownTableMediaWidth
                        else -> 0.dp
                    }
                val wanted =
                    maxOf(
                        cells.firstOrNull()?.let { width(it.text, header) } ?: 0.dp,
                        samples.maxOfOrNull { width(it, body) } ?: 0.dp,
                        media,
                    )
                val longestWord =
                    minOf(
                        width(word, header),
                        MarkdownTableWordMaximum + MarkdownTableHorizontalPadding * 2,
                    )
                natural += wanted
                floors += minOf(wanted, maxOf(longestWord, media))
            }
            sharedColumnWidths(natural, floors, available)
        }
    }
}

/** The words of a cell with their links, whose icons need room beside the letters. */
private fun AnnotatedString.words(): List<AnnotatedString> =
    WordPattern.findAll(text).map { subSequence(it.range.first, it.range.last + 1) }.toList()

private val WordPattern = Regex("[^ \n]+")

/** iOS `MessageTableLayout.columnWidths`: natural widths while they fit, otherwise shared slack. */
internal fun sharedColumnWidths(natural: List<Dp>, floors: List<Dp>, available: Dp): List<Dp> {
    val total = natural.fold(0.dp, Dp::plus)
    if (total <= available) return natural
    val floorTotal = floors.fold(0.dp, Dp::plus)
    val target = minOf(total, maxOf(available * MarkdownTableOverflow, floorTotal))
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
