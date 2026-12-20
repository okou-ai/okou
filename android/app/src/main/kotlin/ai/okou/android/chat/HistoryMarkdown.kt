package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactDocumentActions
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactMarkdownContent
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ChatArtifactDocumentActions
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.InlineImageRequest
import ai.okou.android.artifacts.InlineImageStatus
import ai.okou.android.artifacts.MessageArtifact
import ai.okou.android.artifacts.PreviewTarget
import ai.okou.android.artifacts.icon
import ai.okou.android.artifacts.inlineImageSource
import ai.okou.android.artifacts.label
import ai.okou.android.artifacts.messageArtifactIdentity
import ai.okou.android.artifacts.messageArtifactLink
import ai.okou.android.artifacts.parseMessageArtifact
import ai.okou.android.artifacts.parsePreviewTarget
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.rememberDestinationResumed
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image as ComposeImage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isSpecified
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okio.ByteString.Companion.encodeUtf8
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
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text as MarkdownText
import org.commonmark.node.ThematicBreak

internal data class ChatArtifactActions(
    val open: (link: String, focusKey: String) -> Unit,
    val restoreKey: String?,
    val restored: () -> Unit,
    val images: InlineArtifactImages? = null,
    val threadId: String = "",
    val restoreReply: () -> Unit = restored,
    val openPreview: ((ArtifactPreviewVisit, String) -> Unit)? = null,
    val openInlineImage: ((String, String) -> Unit)? = null,
    val openInlineVideo: ((String, String) -> Unit)? = null,
    val canOpenInlineMedia: Boolean = true,
)

private fun ChatArtifactActions.toMermaidPreviewActions(): MermaidPreviewActions =
    MermaidPreviewActions(
        open =
            openPreview?.let { open ->
                { selection ->
                    val page =
                        ArtifactPreviewEntry(
                            MermaidChatImageSource,
                            selection.description,
                            diagram =
                                MermaidDiagramVisit(
                                    selection.bitmap,
                                    selection.renderer,
                                    selection.request,
                                ),
                        )
                    open(ArtifactPreviewVisit(threadId, listOf(page), 0), selection.focusKey)
                }
            },
        restoreKey = restoreKey,
        restored = restored,
        restoreReply = restoreReply,
    )

private class ChatHtmlPreviewImageResolver(
    private val images: InlineArtifactImages,
    private val threadId: String,
) : HtmlPreviewImageResolver {
    override val cacheKey: Any = Pair(images, threadId)

    override suspend fun resolveManagedImage(
        url: String,
        awaitReady: suspend () -> Boolean,
    ): Bitmap? {
        val managed =
            inlineImageSource(url)?.takeUnless {
                parsePreviewTarget(it) is PreviewTarget.ExternalMedia
            } ?: return null
        if (!awaitReady()) return null
        val image =
            images.observe(InlineImageRequest(threadId, managed, 800)).filterNotNull().first {
                it.status != InlineImageStatus.Loading
            }
        return image.bitmap
    }
}

internal val MessageArtifactCardSpacing = 8.dp
internal val HistoryMarkdownBlockSpacing = 12.dp
private val MarkdownTableHorizontalPadding = 12.dp
private val MarkdownTableCellPadding =
    PaddingValues(horizontal = MarkdownTableHorizontalPadding, vertical = 8.dp)

internal fun imageFocusReply(focusKey: String?): String? =
    focusKey?.takeIf { it.startsWith("image/") }?.substringAfter('/')?.substringBefore('/')

internal fun artifactCardFocusTurn(focusKey: String?): String? =
    focusKey?.takeIf { "/artifact/" in it }?.substringBefore("/artifact/")

private fun turnCardFocusKey(turnKey: String, focusId: String) = "$turnKey/artifact/$focusId"

internal fun ChatArtifactActions.withReplyCardFocus(
    entry: ConversationMessage,
): ChatArtifactActions {
    val focus = restoreKey ?: return this
    val reply = imageFocusReply(focus) ?: return this
    if ("/card/" !in focus || entry.earlier.none { it.id == reply }) return this
    // A newer reply moved the card out of the body. Keep its artifact identity.
    return copy(restoreKey = turnCardFocusKey(entry.key, focus.substringAfterLast('/')))
}

internal fun markdownLinkFocusReply(focusKey: String?): String? =
    focusKey
        ?.takeUnless {
            it.startsWith("image/") ||
                it.startsWith("attachment/") ||
                "/artifact/" in it ||
                triggerFocusMessage(it) != null
        }
        ?.takeIf { '/' in it }
        ?.substringBefore('/')

private fun imageFocusKey(messageBlock: String, path: String, source: String?) =
    "image/$messageBlock/$path/${source.hashCode()}"

// Keep the body, trailing cards and preview candidates on the same displayed revision.
internal class ReplyMarkdown(
    val blocks: List<HistoryBlock>,
    interactiveLinks: Boolean,
    earlier: List<ReplyArtifact> = emptyList(),
    requireUrlTerminator: Boolean = false,
    actionContext: ConversationActionContext? = null,
    timeFormat: MarkdownTimeFormat? = null,
    artifactCards: Boolean = true,
    inlineImages: Boolean = true,
    showCode: Boolean = false,
    readOnlyImageLabel: String? = null,
) {
    private val parsed = blocks.map { block ->
        if (block.kind != HistoryBlockKind.Text) emptyList()
        else
            historyMarkdownBlocks(
                block.text,
                artifactCards = artifactCards,
                interactiveLinks = interactiveLinks,
                inlineImages = inlineImages,
                showCode = showCode,
                requireUrlTerminator = requireUrlTerminator,
                actionContext = actionContext,
                timeFormat = timeFormat,
                readOnlyImageLabel = readOnlyImageLabel,
            )
    }
    val footer = earlier.afterLatestReply(parsed)

    fun previewPages(
        messageId: String,
        turnKey: String,
        canOpenLink: (ConversationLink) -> Boolean,
    ): List<Pair<String, ArtifactPreviewEntry>> = buildList {
        parsed.forEachIndexed { index, markdown ->
            val block = "$messageId/$index"
            addAll(
                markdown
                    .galleryInserts { path, content ->
                        content.artifactLinks("$block/$path", canOpenLink)
                    }
                    .previewPages(block, canOpenLink),
            )
        }
        for (card in footer.cards) {
            add(card.turnFocusKey(turnKey) to card.previewEntry())
        }
    }

    @Composable
    fun Content(
        index: Int,
        layoutCurrent: Boolean,
        style: TextStyle,
        artifacts: ChatArtifactActions?,
        messageId: String,
        artifactTurnKey: String,
        highlight: ConversationFindHighlight?,
        links: ConversationLinkActions?,
        compactReply: Boolean,
        code: ConversationCodeBody?,
        restoreLinkReply: (() -> Unit)?,
        onHighlightedContainer: Boolean = false,
    ) =
        key(messageId) {
            val blocks = parsed[index]
            val hit = highlight?.target?.markdownBlockPath?.let(blocks::availableBlockPath)
            val whole = highlight.takeIf { hit == null }
            val findImage =
                highlight?.target?.markdownImage?.takeIf { path ->
                    blocks.indexedImages().any { it.first == path }
                }
            if (layoutCurrent) {
                RestoreMarkdownFocus(
                    blocks,
                    messageId,
                    artifacts,
                    links,
                    code,
                    restoreLinkReply,
                )
            }
            val renderedArtifacts =
                if (layoutCurrent) artifacts else artifacts?.copy(restoreKey = null)
            val renderedLinks = if (layoutCurrent) links else links?.copy(restoreKey = null)
            HistoryMarkdownBlocks(
                blocks,
                if (whole?.target?.highlighted == true)
                    style.copy(color = MaterialTheme.colorScheme.onSecondaryContainer)
                else style,
                renderedArtifacts,
                messageId,
                artifactTurnKey,
                Modifier.conversationFindHighlight(whole),
                hit.takeIf { findImage == null },
                highlight,
                renderedLinks,
                compactReply,
                findImage,
                code = code,
                parentHighlighted = whole?.target?.highlighted == true || onHighlightedContainer,
            )
        }
}

private fun Sequence<Pair<String, MarkdownInsert>>.previewPages(
    messageBlock: String,
    canOpenLink: (ConversationLink) -> Boolean,
): List<Pair<String, ArtifactPreviewEntry>> = mapNotNull { (path, insert) ->
    when (insert) {
        is MarkdownCard ->
            insert.viewerFocusKey(messageBlock, path) to insert.artifact.previewEntry()
        is MarkdownImage -> {
            val source = insert.source ?: return@mapNotNull null
            val outerArtifact = insert.outerLink?.let(::messageArtifactLink) != null
            if (
                insert.outerLink?.let(::conversationLink)?.let(canOpenLink) == true || outerArtifact
            )
                return@mapNotNull null
            insert.viewerFocusKey(messageBlock, path) to
                ArtifactPreviewEntry(source, insert.description)
        }
        is MarkdownAction -> null
    }
}
    .toList()

private data class HistoryMarkdownLayoutInput(
    val blocks: List<HistoryBlock>,
    val earlier: List<ReplyArtifact>,
    val requireUrlTerminator: Boolean,
    val actionContext: ConversationActionContext?,
    val readOnlyImageLabel: String?,
    val timeFormat: MarkdownTimeFormat?,
)

/** Lay out the first visible reply with formatting and keep it while the next chunk is parsed. */
@Composable
internal fun rememberReplyMarkdown(
    messageId: String,
    blocks: List<HistoryBlock>,
    earlier: List<HistoryMessage>,
    artifacts: ChatArtifactActions?,
    interactiveLinks: Boolean,
    showCode: Boolean,
    requireUrlTerminator: Boolean,
    actionContext: ConversationActionContext?,
    beforeParsedLayout: (() -> Unit)?,
    readOnlyImageLabel: String? = null,
): Pair<ReplyMarkdown, Boolean> {
    val timeFormat =
        if (blocks.any { it.kind == HistoryBlockKind.Text && it.text.mayContainMarkdownTime() })
            LocalMarkdownTimeFormat.current ?: rememberMarkdownTimeFormat()
        else null
    val cards =
        if (artifacts != null && earlier.isNotEmpty()) {
            remember(earlier) { earlierReplyArtifacts(earlier) }
        } else emptyList()
    val inlineImages = artifacts?.images != null
    return key(
        messageId,
        artifacts != null,
        inlineImages,
        interactiveLinks,
        showCode,
        readOnlyImageLabel,
    ) {
        rememberCurrentMarkdownLayout(
            HistoryMarkdownLayoutInput(
                blocks,
                cards,
                requireUrlTerminator,
                actionContext,
                readOnlyImageLabel,
                timeFormat,
            ),
            beforeParsedLayout,
        ) { input ->
            ReplyMarkdown(
                input.blocks,
                interactiveLinks,
                input.earlier,
                input.requireUrlTerminator,
                input.actionContext,
                input.timeFormat,
                artifactCards = artifacts != null,
                inlineImages = inlineImages,
                showCode = showCode,
                readOnlyImageLabel = input.readOnlyImageLabel,
            )
        }
    }
}

@Composable
internal fun HistoryMarkdown(
    source: String,
    style: TextStyle,
    artifacts: ChatArtifactActions?,
    messageId: String,
    artifactTurnKey: String,
    highlight: ConversationFindHighlight? = null,
    links: ConversationLinkActions? = null,
    compactReply: Boolean = false,
    beforeParsedLayout: (() -> Unit)? = null,
    code: ConversationCodeBody? = null,
    requireUrlTerminator: Boolean = false,
    actionContext: ConversationActionContext? = null,
    restoreLinkReply: (() -> Unit)? = null,
    readOnlyLabels: Boolean = false,
    onHighlightedContainer: Boolean = false,
) {
    val readOnlyImageLabel =
        if (readOnlyLabels) stringResource(ArtifactsR.string.artifact_image) else null
    val (layout, current) =
        rememberReplyMarkdown(
            messageId,
            listOf(HistoryBlock(HistoryBlockKind.Text, source)),
            emptyList(),
            artifacts,
            links != null,
            code != null,
            requireUrlTerminator,
            actionContext,
            beforeParsedLayout,
            readOnlyImageLabel,
        )
    layout.Content(
        0,
        current,
        style,
        artifacts,
        messageId,
        artifactTurnKey,
        highlight,
        links,
        compactReply,
        code,
        restoreLinkReply,
        onHighlightedContainer,
    )
}

@Composable
private fun RestoreMarkdownFocus(
    blocks: List<HistoryMarkdownBlock>,
    messageId: String,
    artifacts: ChatArtifactActions?,
    links: ConversationLinkActions?,
    code: ConversationCodeBody?,
    restoreLinkReply: (() -> Unit)?,
) {
    if (!rememberDestinationResumed()) return
    val restore =
        (artifacts?.restoreKey ?: links?.restoreKey)?.takeIf {
            it.startsWith("image/$messageId/")
        }
    if (restore != null) {
        LaunchedEffect(restore, blocks) {
            val present =
                if (restore.endsWith("/mermaid")) {
                    val path = restore.removePrefix("image/$messageId/").removeSuffix("/mermaid")
                    val source = blocks.codeAt(path)?.source
                    source?.isMermaid == true &&
                        source.closed &&
                        code?.reader?.mermaid != null &&
                        artifacts?.openPreview != null
                } else {
                    blocks.galleryInserts().any { (path, insert) ->
                        insert.viewerFocusKey(messageId, path) == restore
                    }
                }
            if (!present) artifacts?.restoreReply?.invoke()
        }
    }
    val onRestoreLinkReply by rememberUpdatedState(restoreLinkReply)
    val linkRestore = links?.restoreKey?.takeIf { it.startsWith("$messageId/") }
    if (linkRestore != null) {
        LaunchedEffect(linkRestore, blocks) {
            if (!blocks.hasRenderedLinkFocusKey(messageId, linkRestore))
                onRestoreLinkReply?.invoke()
        }
    }
    val returningCode =
        code?.reader?.returning?.target?.takeIf {
            it.messageId == code.messageId && it.bodyIndex == code.index
        }
    if (code != null && returningCode != null) {
        LaunchedEffect(returningCode, blocks) {
            val restored = blocks.codeAt(returningCode.path)
            if (
                restored == null ||
                    restored.source.lineCount <= ConversationCodePreviewLines ||
                    code.reader.open == null
            ) {
                code.restoreReply()
            }
        }
    }
}

@Composable
private fun HistoryMarkdownBlocks(
    blocks: List<HistoryMarkdownBlock>,
    style: TextStyle,
    artifacts: ChatArtifactActions?,
    focusPrefix: String,
    artifactTurnKey: String,
    modifier: Modifier = Modifier,
    hit: String? = null,
    highlight: ConversationFindHighlight? = null,
    links: ConversationLinkActions? = null,
    compactReply: Boolean = false,
    findImage: String? = null,
    path: String = "",
    messageBlock: String = focusPrefix,
    code: ConversationCodeBody? = null,
    parentHighlighted: Boolean = false,
    htmlBlockScope: String = messageBlock,
) {
    val showCards = artifacts != null && !compactReply
    val showInlineImages = artifacts?.images != null
    val mermaidPreview = artifacts?.toMermaidPreviewActions()
    val htmlImages = artifacts?.images?.let { ChatHtmlPreviewImageResolver(it, artifacts.threadId) }
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    Column(modifier) {
        for ((index, block) in blocks.withIndex()) {
            val previousEndsWithCard =
                blocks.getOrNull(index - 1)?.endsWithVisibleCard(showCards) == true
            val currentStartsWithCard = block.startsWithVisibleCard(showCards)
            val spacing =
                if (previousEndsWithCard && currentStartsWithCard) MessageArtifactCardSpacing
                else HistoryMarkdownBlockSpacing
            val blockPath = "$path$index"
            val selected = highlight.takeIf { blockPath == hit }
            val blockModifier =
                (if (index == 0) Modifier else Modifier.padding(top = spacing))
                    .conversationFindHighlight(selected)
            val highlighted = selected?.target?.highlighted == true
            val blockHighlighted = parentHighlighted || highlighted
            val contentStyle =
                if (highlighted) style.copy(color = colors.onSecondaryContainer) else style
            when (block) {
                is HistoryMarkdownBlock.Math ->
                    ConversationDisplayMath(
                        block.formula,
                        contentStyle,
                        blockModifier,
                        fenced = block.fenced,
                    )
                is HistoryMarkdownBlock.Code -> {
                    val source: @Composable () -> Unit = {
                        ConversationCodeCard(
                            block.source,
                            code,
                            blockPath,
                            blockModifier,
                            mermaidPreview,
                        )
                    }
                    if (block.htmlPreview)
                        ConversationHtmlPreview(
                            block.source,
                            "$htmlBlockScope/$blockPath",
                            htmlImages,
                            blockModifier,
                            source,
                        )
                    else source()
                }
                is HistoryMarkdownBlock.Divider ->
                    Box(blockModifier) {
                        HorizontalDivider(
                            modifier = Modifier.testTag("conversation_markdown_divider"),
                            color =
                                if (blockHighlighted) colors.onSecondaryContainer
                                else colors.outlineVariant,
                        )
                    }
                is HistoryMarkdownBlock.Quote ->
                    if (block.isStandaloneCardOnly(showCards, showInlineImages)) {
                        HistoryMarkdownBlocks(
                            block.blocks,
                            contentStyle,
                            artifacts,
                            "$focusPrefix/$index",
                            artifactTurnKey,
                            blockModifier,
                            hit,
                            highlight,
                            links,
                            compactReply,
                            findImage,
                            "$blockPath/",
                            messageBlock,
                            code,
                            blockHighlighted,
                            htmlBlockScope,
                        )
                    } else {
                        val borderColor =
                            if (blockHighlighted) colors.onSecondaryContainer
                            else colors.outlineVariant
                        val quoteStyle =
                            if (blockHighlighted) contentStyle
                            else contentStyle.copy(color = colors.onSurfaceVariant)
                        Box(blockModifier) {
                            Box(
                                Modifier.testTag("conversation_markdown_quote")
                                    .drawBehind {
                                        val width = 2.dp.toPx()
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
                                    .padding(start = 12.dp),
                            ) {
                                HistoryMarkdownBlocks(
                                    block.blocks,
                                    quoteStyle,
                                    artifacts,
                                    "$focusPrefix/$index",
                                    artifactTurnKey,
                                    hit = hit,
                                    highlight = highlight,
                                    links = links,
                                    compactReply = compactReply,
                                    findImage = findImage,
                                    path = "$blockPath/",
                                    messageBlock = messageBlock,
                                    code = code,
                                    parentHighlighted = blockHighlighted,
                                    htmlBlockScope = htmlBlockScope,
                                )
                            }
                        }
                    }
                is HistoryMarkdownBlock.Table ->
                    HistoryMarkdownTable(
                        block,
                        blockModifier,
                        blockHighlighted,
                        "$focusPrefix/$index",
                        links,
                        artifacts,
                        artifactTurnKey.takeIf { showCards },
                        blockPath,
                        hit,
                        findImage,
                        highlight,
                        messageBlock,
                    )
                is HistoryMarkdownBlock.ListItems ->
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
                                    afterCard && beforeCard -> MessageArtifactCardSpacing
                                    afterCard || beforeCard || adjacentImage ->
                                        HistoryMarkdownBlockSpacing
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
                                                    if (taskChecked) R.drawable.ic_check_box
                                                    else R.drawable.ic_check_box_outline_blank,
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
                                HistoryMarkdownBlocks(
                                    item.blocks,
                                    contentStyle,
                                    artifacts,
                                    "$focusPrefix/$index/$itemIndex",
                                    artifactTurnKey,
                                    Modifier.weight(1f),
                                    hit = hit,
                                    links = links,
                                    compactReply = compactReply,
                                    findImage = findImage,
                                    highlight = highlight,
                                    path = "$blockPath/$itemIndex/",
                                    messageBlock = messageBlock,
                                    code = code,
                                    parentHighlighted = blockHighlighted,
                                    htmlBlockScope = htmlBlockScope,
                                )
                            }
                        }
                    }
                is HistoryMarkdownBlock.Paragraph -> {
                    val blockStyle =
                        when {
                            block.heading == 0 -> contentStyle
                            compactReply -> contentStyle.copy(fontWeight = FontWeight.Bold)
                            block.heading == 1 ->
                                MaterialTheme.typography.titleLarge.copy(
                                    color = contentStyle.color,
                                    fontWeight = FontWeight.Bold,
                                )
                            block.heading in 2..6 ->
                                MaterialTheme.typography.titleMedium.copy(
                                    color = contentStyle.color,
                                    fontWeight = FontWeight.Bold,
                                )
                            else -> contentStyle
                        }
                    HistoryMarkdownContent(
                        block.content,
                        blockStyle,
                        "$focusPrefix/$index",
                        links,
                        blockModifier,
                        artifacts,
                        artifactTurnKey.takeIf { showCards },
                        imageScope = ImageFocusScope(messageBlock, blockPath, findImage, highlight),
                    )
                }
            }
        }
    }
}

private data class ImageFocusScope(
    val messageBlock: String,
    val path: String,
    val findImage: String?,
    val highlight: ConversationFindHighlight?,
)

@Composable
private fun HistoryMarkdownContent(
    content: HistoryMarkdownContent,
    style: TextStyle,
    focusPrefix: String,
    links: ConversationLinkActions?,
    modifier: Modifier,
    artifacts: ChatArtifactActions?,
    artifactTurnKey: String? = null,
    alignment: TextAlign? = null,
    imageScope: ImageFocusScope,
) {
    val text = content.text
    val inserts =
        remember(content, artifactTurnKey, artifacts?.images != null) {
            val images = content.images.takeIf { artifacts?.images != null }.orEmpty()
            val cards = content.cards.takeIf { artifactTurnKey != null }.orEmpty()
            (images + cards + content.actions).sortedWith(
                compareBy<MarkdownInsert>({ it.start }, { it.end }),
            )
        }
    if (inserts.isEmpty()) {
        ConversationLinkText(text, style, focusPrefix, links, modifier, alignment)
        return
    }
    val omitStandaloneWrappers =
        inserts.size == 1 &&
            (inserts[0] is MarkdownCard || inserts[0] is MarkdownAction) &&
            isStandaloneCardWrapper(
                text.text.substring(0, inserts[0].start),
                text.text.substring(inserts[0].end),
            )
    Column(modifier) {
        var start = 0
        var previous: MarkdownInsert? = null
        for (insert in inserts) {
            val beforeEnd =
                if (!omitStandaloneWrappers && insert is MarkdownAction && insert.retainsLabel) {
                    insert.end
                } else insert.start
            val before =
                if (omitStandaloneWrappers) AnnotatedString("")
                else text.subSequence(start, beforeEnd)
            if (before.isNotBlank()) {
                if (previous != null) Spacer(Modifier.height(HistoryMarkdownBlockSpacing))
                ConversationLinkText(
                    before,
                    style,
                    focusPrefix,
                    links,
                    alignment = alignment,
                )
                Spacer(Modifier.height(HistoryMarkdownBlockSpacing))
            } else if (previous != null) {
                Spacer(
                    Modifier.height(
                        if (previous.isCardInsert && insert.isCardInsert) MessageArtifactCardSpacing
                        else HistoryMarkdownBlockSpacing,
                    ),
                )
            }
            when (insert) {
                is MarkdownCard ->
                    MessageArtifactCard(
                        insert.artifact,
                        checkNotNull(artifactTurnKey),
                        checkNotNull(artifacts),
                        imageKey = insert.viewerFocusKey(imageScope.messageBlock, imageScope.path),
                    )
                is MarkdownAction ->
                    when (insert.block) {
                        is ConversationActionBlock.Unavailable ->
                            ConversationUnavailableActionCard(
                                Modifier.conversationFrame(),
                                retiredRemoteAccess = insert.block.retiredRemoteAccess,
                            )
                        is ConversationActionBlock.RemoteDevice ->
                            RemoteDeviceConversationCard(
                                insert.block.request,
                                Modifier.conversationFrame(),
                            )
                        is ConversationActionBlock.Connector ->
                            ConnectorConversationCard(
                                insert.block,
                                imageScope.messageBlock,
                                Modifier.conversationFrame(),
                            )
                        is ConversationActionBlock.BrowserAuthorization ->
                            BrowserAuthorizationCard(
                                insert.block.request,
                                LocalConversationActionCards.current?.browserAuthorizations,
                                Modifier.conversationFrame(),
                            )
                        is ConversationActionBlock.WorkspaceAction ->
                            when (val request = insert.block.request) {
                                is ConversationWorkspaceRequest.Reset ->
                                    CodexResetCard(request, Modifier.conversationFrame())
                            }
                        is ConversationActionBlock.Handoff ->
                            ConversationHandoffCard(
                                insert.block.request,
                                Modifier.conversationFrame(),
                            )
                        is ConversationActionBlock.BrowserSession ->
                            BrowserSessionCard(
                                insert.block.originalUrl,
                                insert.block.threadId,
                                LocalConversationActionCards.current?.browserSessions,
                                Modifier.conversationFrame(),
                            )
                        is ConversationActionBlock.Elicitation ->
                            ElicitationActionCard(
                                insert.block.request,
                                Modifier.conversationFrame(),
                            )
                        is ConversationActionBlock.Options ->
                            OptionsActionCard(
                                insert.block.request,
                                links = links,
                                modifier = Modifier.conversationFrame(),
                            )
                        is ConversationActionBlock.GmailAttachment ->
                            GmailAttachmentCard(Modifier.conversationFrame())
                        is ConversationActionBlock.BrowserUserAction ->
                            BrowserUserActionConversationCard(
                                insert.block.request,
                                Modifier.conversationFrame(),
                            )
                        is ConversationActionBlock.Banking ->
                            BankingConversationCard(
                                insert.block,
                                imageScope.messageBlock,
                                Modifier.conversationFrame(),
                            )
                        is ConversationActionBlock.Mail -> {
                            val cardFocusKey = "$focusPrefix/${insert.start}"
                            val action = conversationLink(insert.block.originalUrl)
                            MailReviewCard(
                                review = insert.block.review,
                                model = LocalConversationActionCards.current?.mailDrafts,
                                canOpen = action != null && links?.canOpen(action) == true,
                                onOpen = {
                                    if (action != null) links?.open(action, cardFocusKey)
                                },
                                focusKey = cardFocusKey,
                                restoreFocusKey = links?.restoreKey,
                                onFocusRestored = { links?.restored() },
                                modifier = Modifier.conversationFrame(),
                                renderProviderMark = { mark, size ->
                                    val providerMark =
                                        checkNotNull(mark as? ConnectorMailProviderMark) {
                                            "Unexpected MailProviderMark: ${mark::class.qualifiedName}"
                                        }
                                    ConnectorMark(providerMark.icon, size)
                                },
                            ) {
                                ConversationLinkText(
                                    text.subSequence(insert.start, insert.end),
                                    style,
                                    focusPrefix,
                                    links,
                                    alignment = alignment,
                                )
                            }
                        }
                    }
                is MarkdownImage -> {
                    val imagePath = "${imageScope.path}/${insert.ordinal}"
                    key(insert.ordinal, insert.source) {
                        ConversationInlineImage(
                            insert.description,
                            insert.source,
                            insert.outerLink,
                            imageFocusKey(imageScope.messageBlock, imagePath, insert.source),
                            checkNotNull(artifacts),
                            links,
                            imageScope.highlight.takeIf { imageScope.findImage == imagePath },
                        )
                    }
                }
            }
            start = insert.end
            previous = insert
        }
        val after =
            if (omitStandaloneWrappers) AnnotatedString("")
            else text.subSequence(start, text.length)
        if (after.isNotBlank()) {
            Spacer(Modifier.height(HistoryMarkdownBlockSpacing))
            ConversationLinkText(
                after,
                style,
                focusPrefix,
                links,
                alignment = alignment,
            )
        }
    }
}

private fun isStandaloneCardWrapper(before: String, after: String): Boolean {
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

@Composable
internal fun MessageArtifactCard(
    artifact: ReplyArtifact,
    turnKey: String,
    actions: ChatArtifactActions,
    imageKey: String? = null,
) {
    val (link, title) = artifact
    val gallery = actions.openInlineImage
    val focusKey =
        if (gallery != null && imageKey != null) imageKey else artifact.turnFocusKey(turnKey)
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val resumed = rememberDestinationResumed()
    val restoreFocus =
        actions.restored.takeIf { interactive && resumed && actions.restoreKey == focusKey }
    val kind = artifact.kind
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val restore =
        if (restoreFocus == null) Modifier
        else
            Modifier.focusRequester(focus).onGloballyPositioned {
                if (latestInteractive && focus.requestFocus()) restoreFocus()
            }
    ConversationResourceCard(
        Modifier.conversationFrame(),
        contentModifier = restore,
        onClick = { (gallery ?: actions.open)(link, focusKey) },
    ) { cardContent ->
        ConversationResourceCardHeader(
            modifier = cardContent,
            leading = {
                val visualCard = kind == ArtifactKind.Image || kind == ArtifactKind.Video
                val leading =
                    if (visualCard)
                        Modifier.size(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.surfaceContainerHigh)
                    else Modifier.size(20.dp)
                val thumbnail =
                    if (visualCard && actions.images != null) {
                        val thumbnailSource = remember(link) { inlineImageSource(link) ?: link }
                        remember(actions.images, actions.threadId, thumbnailSource) {
                                actions.images.observeThumbnail(actions.threadId, thumbnailSource)
                            }
                            .collectAsStateWithLifecycle(
                                actions.images.thumbnail(actions.threadId, thumbnailSource),
                            )
                            .value
                    } else null
                Box(leading, contentAlignment = Alignment.Center) {
                    if (thumbnail != null) {
                        ComposeImage(
                            remember(thumbnail) { thumbnail.asImageBitmap() },
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Icon(painterResource(kind.icon()), null, Modifier.size(20.dp))
                    }
                }
            },
            trailing = { ConversationResourceCardTrailingIcon(UiR.drawable.okou_ic_chevron_right) },
        ) {
            ConversationResourceCardTitle(title)
            Text(
                stringResource(kind.label()),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

private sealed interface HistoryMarkdownBlock {
    val startsWithCard: Boolean
        get() = false

    val endsWithCard: Boolean
        get() = false

    fun startsWithVisibleCard(showArtifactCards: Boolean): Boolean =
        showArtifactCards && startsWithCard

    fun endsWithVisibleCard(showArtifactCards: Boolean): Boolean = showArtifactCards && endsWithCard

    fun isStandaloneCardOnly(showArtifactCards: Boolean, showInlineImages: Boolean): Boolean = false

    data class Paragraph(val content: HistoryMarkdownContent, val heading: Int) :
        HistoryMarkdownBlock {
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
            return (single is MarkdownCard || single is MarkdownAction) &&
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
            if (first is MarkdownAction && first.retainsLabel) return false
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
        val rows: List<List<HistoryMarkdownCell>>,
        val source: ReplyMarkdownSource,
    ) : HistoryMarkdownBlock

    data class Code(val source: ConversationCodeSource, val htmlPreview: Boolean = false) :
        HistoryMarkdownBlock

    data class Math(val formula: MathFormula, val fenced: Boolean = false) : HistoryMarkdownBlock

    data object Divider : HistoryMarkdownBlock

    data class Quote(val blocks: List<HistoryMarkdownBlock>) : HistoryMarkdownBlock {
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

    data class ListItems(val items: List<HistoryMarkdownListItem>) : HistoryMarkdownBlock {
        override val startsWithCard = items.firstOrNull()?.startsWithCard == true
        override val endsWithCard = items.lastOrNull()?.endsWithCard == true

        override fun startsWithVisibleCard(showArtifactCards: Boolean): Boolean =
            items.firstOrNull()?.startsWithVisibleCard(showArtifactCards) == true

        override fun endsWithVisibleCard(showArtifactCards: Boolean): Boolean =
            items.lastOrNull()?.endsWithVisibleCard(showArtifactCards) == true
    }
}

private sealed interface MarkdownInsert {
    val start: Int
    val end: Int
    val isCardInsert: Boolean
        get() = this is MarkdownCard || this is MarkdownAction
}

private data class MarkdownCard(
    override val start: Int,
    override val end: Int,
    val artifact: ReplyArtifact,
    val inlineKey: String? = null,
) : MarkdownInsert

private data class MarkdownAction(
    override val start: Int,
    override val end: Int,
    val block: ConversationActionBlock,
    val retainsLabel: Boolean = false,
) : MarkdownInsert

private data class MarkdownImage(
    override val start: Int,
    override val end: Int,
    val ordinal: Int,
    val source: String?,
    val description: String,
    val outerLink: String?,
) : MarkdownInsert

private data class HistoryMarkdownContent(
    val text: AnnotatedString,
    val images: List<MarkdownImage> = emptyList(),
    val actions: List<MarkdownAction> = emptyList(),
) {
    val cards =
        text.getStringAnnotations("artifact", 0, text.length).map {
            MarkdownCard(
                it.start,
                it.end,
                ReplyArtifact(it.item, text.text.substring(it.start, it.end)),
            )
        }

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
                return cards[0].artifact.title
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

private data class HistoryMarkdownCell(
    val content: HistoryMarkdownContent,
    val alignment: TextAlign,
)

private data class HistoryMarkdownListItem(
    val marker: String,
    val blocks: List<HistoryMarkdownBlock>,
    val taskChecked: Boolean? = null,
) {
    val startsWithCard = blocks.firstOrNull()?.startsWithCard == true
    val endsWithCard = blocks.lastOrNull()?.endsWithCard == true

    fun startsWithVisibleCard(showArtifactCards: Boolean): Boolean =
        blocks.firstOrNull()?.startsWithVisibleCard(showArtifactCards) == true

    fun endsWithVisibleCard(showArtifactCards: Boolean): Boolean =
        blocks.lastOrNull()?.endsWithVisibleCard(showArtifactCards) == true
}

private fun HistoryMarkdownBlock.startsWithImage(): Boolean =
    when (this) {
        is HistoryMarkdownBlock.Paragraph -> content.startsWithImage()
        is HistoryMarkdownBlock.Quote -> blocks.firstOrNull()?.startsWithImage() == true
        is HistoryMarkdownBlock.ListItems ->
            items.firstOrNull()?.blocks?.firstOrNull()?.startsWithImage() == true
        is HistoryMarkdownBlock.Code,
        is HistoryMarkdownBlock.Math,
        is HistoryMarkdownBlock.Divider,
        is HistoryMarkdownBlock.Table -> false
    }

private fun HistoryMarkdownBlock.endsWithImage(): Boolean =
    when (this) {
        is HistoryMarkdownBlock.Paragraph -> content.endsWithImage()
        is HistoryMarkdownBlock.Quote -> blocks.lastOrNull()?.endsWithImage() == true
        is HistoryMarkdownBlock.ListItems ->
            items.lastOrNull()?.blocks?.lastOrNull()?.endsWithImage() == true
        is HistoryMarkdownBlock.Code,
        is HistoryMarkdownBlock.Math,
        is HistoryMarkdownBlock.Divider,
        is HistoryMarkdownBlock.Table -> false
    }

private fun List<HistoryMarkdownBlock>.indexedImages(prefix: String = "") =
    asSequence().flatMapIndexed { index, block -> block.indexedImages("$prefix$index") }

private fun MarkdownInsert.viewerFocusKey(messageBlock: String, path: String): String =
    when (this) {
        is MarkdownCard -> inlineKey ?: "image/$messageBlock/$path/card/${artifact.focusId}"
        is MarkdownImage -> imageFocusKey(messageBlock, "$path/$ordinal", source)
        is MarkdownAction -> imageFocusKey(messageBlock, "$path/action/$start", block.originalUrl)
    }

private fun List<HistoryMarkdownBlock>.galleryInserts(
    links: (String, HistoryMarkdownContent) -> List<MarkdownCard> = { _, _ -> emptyList() },
): Sequence<Pair<String, MarkdownInsert>> =
    asSequence().flatMapIndexed { index, block ->
        block.indexedContents(index.toString()).flatMap { (path, content) ->
            (content.images + content.cards + links(path, content))
                .sortedBy { it.start }
                .asSequence()
                .map { path to it }
        }
    }

internal fun ConversationLink.replyArtifact(): MessageArtifact? =
    if (this is ConversationLink.Web && !hasParentTraversal) parseMessageArtifact(url.toString())
    else null

// Table cells and repeated mentions can render an artifact as a text link instead of a card.
private fun HistoryMarkdownContent.artifactLinks(
    prefix: String,
    canOpenLink: (ConversationLink) -> Boolean,
): List<MarkdownCard> =
    text.inlineLinks(prefix).mapNotNull { (range, link, key) ->
        val artifact = link.replyArtifact() ?: return@mapNotNull null
        if (!canOpenLink(link)) return@mapNotNull null
        MarkdownCard(
            range.start,
            range.end,
            ReplyArtifact(artifact.previewLink, text.text.substring(range.start, range.end)),
            inlineKey = "link/$key",
        )
    }

private fun List<HistoryMarkdownBlock>.availableBlockPath(path: String): String? {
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

private fun List<HistoryMarkdownBlock>.codeAt(path: String): HistoryMarkdownBlock.Code? {
    val index = path.substringBefore('/').toIntOrNull() ?: return null
    val rest = path.substringAfter('/', "")
    return when (val block = getOrNull(index)) {
        is HistoryMarkdownBlock.Code -> block.takeIf { rest.isEmpty() }
        is HistoryMarkdownBlock.Quote -> block.blocks.codeAt(rest)
        is HistoryMarkdownBlock.ListItems ->
            rest.substringBefore('/').toIntOrNull()?.let { item ->
                block.items.getOrNull(item)?.blocks?.codeAt(rest.substringAfter('/', ""))
            }
        else -> null
    }
}

private fun List<HistoryMarkdownBlock>.hasHtmlPreview(): Boolean = any { block ->
    when (block) {
        is HistoryMarkdownBlock.Code -> block.htmlPreview
        is HistoryMarkdownBlock.Quote -> block.blocks.hasHtmlPreview()
        is HistoryMarkdownBlock.ListItems -> block.items.any { it.blocks.hasHtmlPreview() }
        else -> false
    }
}

private fun HistoryMarkdownBlock.indexedImages(
    path: String,
): Sequence<Pair<String, MarkdownImage>> =
    indexedContents(path).flatMap { (key, content) ->
        content.images.asSequence().map { "$key/${it.ordinal}" to it }
    }

private fun HistoryMarkdownBlock.indexedContents(
    path: String,
): Sequence<Pair<String, HistoryMarkdownContent>> =
    when (this) {
        is HistoryMarkdownBlock.Paragraph -> sequenceOf(path to content)
        is HistoryMarkdownBlock.Math ->
            sequenceOf(path to HistoryMarkdownContent(AnnotatedString(formula.raw)))
        is HistoryMarkdownBlock.Code,
        is HistoryMarkdownBlock.Divider -> emptySequence()
        is HistoryMarkdownBlock.Quote ->
            blocks.asSequence().flatMapIndexed { index, block ->
                block.indexedContents("$path/$index")
            }
        is HistoryMarkdownBlock.ListItems ->
            items.asSequence().flatMapIndexed { itemIndex, item ->
                item.blocks.asSequence().flatMapIndexed { blockIndex, child ->
                    child.indexedContents("$path/$itemIndex/$blockIndex")
                }
            }
        is HistoryMarkdownBlock.Table ->
            if (rows.firstOrNull()?.isNotEmpty() == true) {
                rows.asSequence().flatMapIndexed { index, row ->
                    row.asSequence().mapIndexed { column, cell ->
                        "$path/$index/$column" to cell.content
                    }
                }
            } else emptySequence()
    }

private fun List<HistoryMarkdownBlock>.hasRenderedLinkFocusKey(
    messageBlock: String,
    targetKey: String,
): Boolean =
    asSequence()
        .flatMapIndexed { index, block -> block.indexedContents("$messageBlock/$index") }
        .any { (prefix, content) ->
            content.actions.any {
                it.block is ConversationActionBlock.Mail && "$prefix/${it.start}" == targetKey
            } || content.text.inlineLinks(prefix).any { it.focusKey == targetKey }
        }

private fun HistoryMarkdownBlock.findText(): String =
    when (this) {
        is HistoryMarkdownBlock.Paragraph -> content.visibleFindSlice()
        is HistoryMarkdownBlock.Code -> source.text
        is HistoryMarkdownBlock.Math -> formula.raw
        is HistoryMarkdownBlock.Divider -> ""
        is HistoryMarkdownBlock.Quote -> blocks.joinToString(" ") { it.findText() }
        is HistoryMarkdownBlock.Table ->
            rows.joinToString(" ") { row ->
                row.joinToString(" ") { it.content.visibleFindSlice() }
            }
        is HistoryMarkdownBlock.ListItems ->
            items.joinToString(" ") { item -> item.blocks.joinToString(" ") { it.findText() } }
    }

internal data class MarkdownFindPassage(
    val block: Int,
    val text: String,
    val imagePath: String? = null,
)

internal fun conversationMarkdownFindPassages(
    source: String,
    artifactCards: Boolean,
    imageNames: Map<String, String>,
    requireUrlTerminator: Boolean = false,
    actionContext: ConversationActionContext? = null,
    timeFormat: MarkdownTimeFormat? = null,
): List<MarkdownFindPassage> =
    historyMarkdownBlocks(
            source,
            artifactCards,
            interactiveLinks = true,
            inlineImages = artifactCards,
            requireUrlTerminator = requireUrlTerminator,
            actionContext = actionContext,
            timeFormat = timeFormat,
        )
        .flatMapIndexed { index, block ->
            if (block.indexedImages("$index").none())
                listOf(MarkdownFindPassage(index, block.findText()))
            else
                block
                    .indexedContents("$index")
                    .flatMap { (path, content) ->
                        content.findPassages(index, path, imageNames)
                    }
                    .toList()
        }

private fun HistoryMarkdownContent.findPassages(
    index: Int,
    path: String,
    imageNames: Map<String, String>,
): Sequence<MarkdownFindPassage> = sequence {
    var start = 0
    for (image in images) {
        if (start < image.start)
            yield(MarkdownFindPassage(index, visibleFindSlice(start, image.start)))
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

internal fun workspaceSearchMarkdownExcerpt(
    source: String,
    ranges: List<IntRange>,
): SearchMessageExcerpt {
    val document = parseSearchMarkdown(source)
    val orderedRanges = ranges.sortedBy { it.last }
    val first = orderedRanges.firstOrNull()
    val initial = first?.let { document.searchExcerptAt(source, orderedRanges, it) }
    if (first != null) {
        if (initial?.sourceRange == first) return initial
        val readable = document.firstReadableSearchRange(source, orderedRanges)
        if (readable != null) {
            val excerpt = document.searchExcerptAt(source, orderedRanges, readable)
            if (excerpt?.sourceRange == readable) return excerpt
        }
    }
    val context =
        initial?.text
            ?: document
                .children()
                .firstNotNullOfOrNull {
                    it.searchExcerpt(source, emptyList()).text.takeIf(String::isNotBlank)
                }
                .orEmpty()
    return SearchMessageExcerpt(context, emptyList(), first)
}

private fun Node.searchExcerptAt(
    source: String,
    ranges: List<IntRange>,
    anchor: IntRange,
): SearchMessageExcerpt? {
    val (_, block) = workspaceSearchReadingBlock(anchor) ?: return null
    val escapes = block.tablePipeEscapes(source)
    val image = block.markdownImages().containingMatch(anchor, escapes)?.value
    val description = image?.searchExcerpt(source, ranges, escapes)
    if (description != null && description.text.isNotBlank()) return description
    return block.searchExcerpt(source, ranges, escapes).takeIf { it.text.isNotBlank() }
}

internal fun HistoryMessage.workspaceSearchTarget(
    range: IntRange?,
    inlineImages: Boolean,
): ConversationFindTarget {
    if (role != HistoryRole.Assistant || range == null || range.isEmpty() || range.first < 0)
        return ConversationFindTarget(id, null)
    val source =
        blocks.singleOrNull()?.takeIf { it.kind == HistoryBlockKind.Text }?.text
            ?: return ConversationFindTarget(id, null)
    // The index offsets count UTF-16 code units after JavaScript String.trim().
    val prefix = source.indexOfFirst {
        it != '\uFEFF' && (!it.isWhitespace() || it in '\u001C'..'\u001F')
    }
    if (prefix < 0 || range.last >= source.length - prefix) return ConversationFindTarget(id, null)
    val sourceMatch = (prefix + range.first)..(prefix + range.last)
    val document = parseSearchMarkdown(source)
    val (path, block) =
        document.workspaceSearchReadingBlock(sourceMatch) ?: return ConversationFindTarget(id, null)
    if (block is LinkReferenceDefinition) return ConversationFindTarget(id, null)
    val imagePath =
        if (
            inlineImages &&
                "![" in source &&
                block !is BlockQuote &&
                block !is ListBlock &&
                block !is TableBlock
        ) {
            block
                .markdownImages()
                .containingMatch(sourceMatch, block.tablePipeEscapes(source))
                ?.let { "$path/${it.index}" }
        } else null
    return ConversationFindTarget(id, path, bodyIndex = 0, markdownImage = imagePath)
}

private fun Node.workspaceSearchReadingBlock(range: IntRange): Pair<String, Node>? =
    children().containingMatch(range)?.let { (index, node) ->
        node.matchedReadingBlock(index.toString(), range)
    }

private fun Sequence<Node>.containingMatch(
    range: IntRange,
    escapes: List<Int> = emptyList(),
): IndexedValue<Node>? =
    withIndex().firstOrNull { (_, node) ->
        val spans = node.sourceSpans
        val first = spans.firstOrNull() ?: return@firstOrNull false
        val last = spans.last()
        range.first >= escapes.originalMarkdownIndex(first.inputIndex) &&
            range.last < escapes.originalMarkdownIndex(last.inputIndex + last.length)
    }

private fun Node.matchedReadingBlock(path: String, range: IntRange): Pair<String, Node> {
    when (this) {
        is BlockQuote -> {
            val (blockIndex, block) = children().containingMatch(range) ?: return path to this
            return block.matchedReadingBlock("$path/$blockIndex", range)
        }
        is ListBlock -> {
            val (itemIndex, item) = children().containingMatch(range) ?: return path to this
            val (blockIndex, block) =
                item.listItemContentBlocks().containingMatch(range) ?: return path to this
            return block.matchedReadingBlock("$path/$itemIndex/$blockIndex", range)
        }
        is TableBlock -> {
            val (rowIndex, row) = markdownRows().containingMatch(range) ?: return path to this
            val (cellIndex, cell) =
                row.markdownCells().containingMatch(range) ?: return path to this
            return "$path/$rowIndex/$cellIndex" to cell
        }
        else -> return path to this
    }
}

internal fun parseConversationMarkdownWithLinks(source: String): Node =
    parseConversationMarkdownDocumentWithLinks(
        source,
        relativePrefixes = TrustedPlatformUrls.relativePrefixes,
        completeRelativePaths = listOf(BankingAccessPath),
    )

private fun parseSearchMarkdown(source: String): Node =
    if (mayContainUrlCandidate(source)) parseConversationMarkdownWithLinks(source)
    else parseWorkspaceSearchMarkdownDocument(source)

// Keep actions bound to the visible parse while a newer streamed layout is being prepared.
private class ReplyMarkdownSource(
    val text: String,
    val timeFormat: MarkdownTimeFormat?,
    showCode: Boolean,
) {
    val lineEndings = if (showCode) lazy { text.markdownLineEndings() } else null
}

private fun historyMarkdownBlocks(
    source: String,
    artifactCards: Boolean,
    interactiveLinks: Boolean,
    inlineImages: Boolean = false,
    showCode: Boolean = false,
    requireUrlTerminator: Boolean = false,
    actionContext: ConversationActionContext? = null,
    readOnlyImageLabel: String? = null,
    timeFormat: MarkdownTimeFormat? = null,
    htmlPreview: Boolean = actionContext?.htmlPreviewEnabled == true,
    disableRawHtml: Boolean = false,
    templateVariables: Boolean = false,
): List<HistoryMarkdownBlock> {
    val needsCodeSpans =
        showCode && ("~~~" in source || "```" in source || "    " in source || '\t' in source)
    // Share has no link actions, but still excludes URL fragments from color previews.
    val readOnlyColors = readOnlyImageLabel != null && '#' in source
    val needsUrlParser =
        (artifactCards || interactiveLinks || actionContext != null || readOnlyColors) &&
            mayContainUrlCandidate(source)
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
            needsUrlParser -> parseConversationMarkdownWithLinks(source)
            // CommonMark can decode a destination such as &#47;artifacts/... with no raw URL.
            // Keep inline source spans so the link retains its identity across card boundaries.
            interactiveLinks && ('[' in source || '<' in source) ->
                parseWorkspaceSearchMarkdownDocument(source)
            needsCodeSpans -> parseCodeMarkdownDocument(source)
            else -> parseHistoryMarkdownDocument(source)
        }
    val reply = ReplyMarkdownSource(source, timeFormat, showCode)
    val hasImageSyntax = inlineImages && "![" in source
    val seenArtifacts =
        if (!artifactCards) null
        else if (hasImageSyntax) document.inlineImageArtifacts().toMutableSet() else mutableSetOf()
    return document
        .children()
        .map {
            it.historyMarkdownBlock(
                seenArtifacts,
                interactiveLinks,
                hasImageSyntax,
                reply,
                requireUrlTerminator,
                actionContext,
                readOnlyImageLabel,
                htmlPreview,
                templateVariables,
            )
        }
        .toList()
}

@Composable
internal fun OptionsPreviewMarkdown(
    source: String,
    links: ConversationLinkActions?,
    modifier: Modifier = Modifier,
    focusPrefix: String = "options-preview",
) {
    val interactiveLinks = links != null
    val blocks =
        remember(source, interactiveLinks) {
            historyMarkdownBlocks(
                source = source,
                artifactCards = false,
                interactiveLinks = interactiveLinks,
                inlineImages = false,
                showCode = true,
                actionContext = null,
                htmlPreview = false,
                disableRawHtml = true,
                templateVariables = true,
            )
        }
    HistoryMarkdownBlocks(
        blocks = blocks,
        style = MaterialTheme.typography.bodyMedium,
        artifacts = null,
        focusPrefix = focusPrefix,
        artifactTurnKey = "",
        modifier = modifier,
        links = links,
        compactReply = true,
    )
}

private fun Node.historyMarkdownBlock(
    seenArtifacts: MutableSet<String>?,
    interactiveLinks: Boolean,
    inlineImages: Boolean,
    reply: ReplyMarkdownSource,
    requireUrlTerminator: Boolean,
    actionContext: ConversationActionContext?,
    readOnlyImageLabel: String?,
    htmlPreview: Boolean = actionContext?.htmlPreviewEnabled == true,
    templateVariables: Boolean = false,
): HistoryMarkdownBlock {
    if (this is FencedCodeBlock || this is IndentedCodeBlock) {
        if (this is FencedCodeBlock && isMathFence()) {
            val raw = literal.trimEnd('\n')
            val source = if (closingFenceLength != null) renderableMathSource(raw) else null
            val fallback = raw.ifEmpty {
                fenceCharacter.orEmpty().repeat(openingFenceLength ?: 3) + info.orEmpty()
            }
            return HistoryMarkdownBlock.Math(MathFormula(fallback, source), fenced = true)
        }
        // An open fence is a placeholder only in the transient assistant message.
        if (
            this is FencedCodeBlock &&
                htmlPreview &&
                info?.trim() == "html-preview" &&
                (closingFenceLength != null || requireUrlTerminator) &&
                (literal.isNotBlank() || closingFenceLength == null)
        ) {
            val source =
                reply.lineEndings?.let { conversationCodeSource(it.value) }
                    ?: ConversationCodeSource(
                        "html-preview",
                        literal,
                        closed = closingFenceLength != null,
                    )
            return HistoryMarkdownBlock.Code(source, htmlPreview = true)
        }
        if (reply.lineEndings != null) {
            conversationCodeSource(reply.lineEndings.value)?.let {
                return HistoryMarkdownBlock.Code(it)
            }
        }
    }
    return when (this) {
        is MarkdownMathBlock -> HistoryMarkdownBlock.Math(formula)
        is BlockQuote ->
            HistoryMarkdownBlock.Quote(
                children()
                    .map {
                        it.historyMarkdownBlock(
                            seenArtifacts,
                            interactiveLinks,
                            inlineImages,
                            reply,
                            requireUrlTerminator,
                            actionContext,
                            readOnlyImageLabel,
                            htmlPreview,
                            templateVariables,
                        )
                    }
                    .toList(),
            )
        is ThematicBreak -> HistoryMarkdownBlock.Divider
        is TableBlock ->
            HistoryMarkdownBlock.Table(
                historyMarkdownRows(
                    this,
                    interactiveLinks,
                    inlineImages,
                    seenArtifacts = seenArtifacts,
                    requireUrlTerminator = requireUrlTerminator,
                    actionContext = actionContext,
                    readOnlyImageLabel = readOnlyImageLabel,
                    timeFormat = reply.timeFormat,
                    source = reply.text,
                    templateVariables = templateVariables,
                ),
                reply,
            )
        is ListBlock -> {
            val startNumber = (this as? OrderedList)?.markerStartNumber
            HistoryMarkdownBlock.ListItems(
                children()
                    .mapIndexed { index, item ->
                        val taskChecked = item.taskListCheckedState()
                        val marker =
                            when {
                                startNumber != null -> "${startNumber + index}."
                                taskChecked != null -> ""
                                else -> "•"
                            }
                        HistoryMarkdownListItem(
                            marker,
                            item
                                .listItemContentBlocks()
                                .map {
                                    it.historyMarkdownBlock(
                                        seenArtifacts,
                                        interactiveLinks,
                                        inlineImages,
                                        reply,
                                        requireUrlTerminator,
                                        actionContext,
                                        readOnlyImageLabel,
                                        htmlPreview,
                                        templateVariables,
                                    )
                                }
                                .toList(),
                            taskChecked = taskChecked,
                        )
                    }
                    .toList(),
            )
        }
        else -> {
            val images = if (inlineImages) mutableListOf<MarkdownImage>() else null
            val actions = if (actionContext != null) mutableListOf<MarkdownAction>() else null
            val rendered =
                renderHistoryMarkdownNode(
                    this,
                    seenArtifacts = seenArtifacts,
                    interactiveLinks = interactiveLinks,
                    images = images,
                    requireUrlTerminator = requireUrlTerminator,
                    actionContext = actionContext,
                    actions = actions,
                    readOnlyImageLabel = readOnlyImageLabel,
                    timeFormat = reply.timeFormat,
                    templateVariables = templateVariables,
                    paragraphBreak = { "" },
                )
            val text =
                if (this is Paragraph) rendered
                else rendered.subSequence(0, rendered.text.trimEnd('\n').length)
            if (this is Paragraph && parent is Document && actionContext != null) {
                standaloneMailDestination(requireUrlTerminator)?.let { destination ->
                    mailReviewLink(destination)?.let { review ->
                        actions?.add(
                            MarkdownAction(
                                0,
                                text.length,
                                ConversationActionBlock.Mail(destination, review),
                            ),
                        )
                    }
                }
            }
            HistoryMarkdownBlock.Paragraph(
                HistoryMarkdownContent(
                    text,
                    images.orEmpty(),
                    actions.orEmpty(),
                ),
                (this as? Heading)?.level ?: 0,
            )
        }
    }
}

private fun Paragraph.standaloneMailDestination(requireUrlTerminator: Boolean): String? =
    when (val link = children().singleOrNull()) {
        is BareConversationLink ->
            link.destination.takeIf { !requireUrlTerminator || link.terminated }
        is Link -> link.destination.takeIf { link.markdownImages().none() }
        else -> null
    }

private fun Node.children(): Sequence<Node> = generateSequence(firstChild) { it.next }

private fun Node.markdownImages(): Sequence<Image> =
    if (this is Image) sequenceOf(this) else children().flatMap { it.markdownImages() }

private fun Node.inlineImageArtifacts(): Sequence<String> =
    markdownImages().mapNotNull { image ->
        parseMessageArtifact(image.destination)?.takeIf { it.mayRenderInlineMedia }?.identityKey
    }

internal data class ReplyArtifact(val link: String, val title: String) {
    val identity: String
    val kind: ArtifactKind

    init {
        val target = parseMessageArtifact(link)
        identity = target?.identityKey ?: link
        kind = target?.kind ?: ArtifactKind.File
    }

    // The footer keeps the first link for each artifact, which can have a different fragment.
    // Use the same identity for focus without putting a capability URL into saved state.
    val focusId = identity.encodeUtf8().sha256().hex()

    fun turnFocusKey(turnKey: String) = turnCardFocusKey(turnKey, focusId)

    fun previewEntry() =
        ArtifactPreviewEntry(link, title, item = ArtifactItem(link, title, kind, null))
}

internal data class ReplyArtifactGroup(
    val cards: List<ReplyArtifact> = emptyList(),
    val followsCard: Boolean = false,
)

internal fun replyArtifactIdentity(source: String): String? =
    when (val target = parsePreviewTarget(source)) {
        is PreviewTarget.ExternalMedia -> messageArtifactIdentity(target.rawUrl)
        is PreviewTarget.MessageLink -> target.artifact.identityKey
        else -> null
    }

/** Keep earlier results available when their reply text is collapsed. */
internal fun earlierReplyArtifacts(earlier: List<HistoryMessage>): List<ReplyArtifact> =
    earlier
        .asSequence()
        .flatMap { message ->
            message.blocks.asSequence().flatMap { block ->
                if (block.kind != HistoryBlockKind.Text || !mayContainArtifactCandidate(block.text))
                    emptyList()
                else
                    historyMarkdownBlocks(
                        block.text,
                        artifactCards = true,
                        interactiveLinks = false,
                        inlineImages = true,
                        requireUrlTerminator = message.streaming,
                    )
            }
        }
        .flatMap { it.artifacts() }
        .map { it.artifact }
        .distinctBy { it.identity }
        .toList()

private fun List<ReplyArtifact>.afterLatestReply(
    blocks: List<List<HistoryMarkdownBlock>>,
): ReplyArtifactGroup {
    if (isEmpty()) return ReplyArtifactGroup()
    val latestIdentities = mutableSetOf<String>()
    var endsWithCard = false
    for (markdown in blocks) {
        markdown
            .asSequence()
            .flatMap { it.artifacts() }
            .mapTo(latestIdentities) { it.artifact.identity }
        markdown.indexedImages().forEach { (_, image) ->
            image.source?.let { source ->
                latestIdentities.add(source)
                replyArtifactIdentity(source)?.let(latestIdentities::add)
            }
        }
        endsWithCard = markdown.lastOrNull()?.endsWithVisibleCard(showArtifactCards = true) == true
    }
    return ReplyArtifactGroup(
        filterNot { it.identity in latestIdentities },
        endsWithCard,
    )
}

private fun HistoryMarkdownBlock.artifacts(): Sequence<MarkdownCard> =
    when (this) {
        is HistoryMarkdownBlock.Paragraph -> cards.asSequence()
        is HistoryMarkdownBlock.ListItems ->
            items.asSequence().flatMap { item ->
                item.blocks.asSequence().flatMap { it.artifacts() }
            }
        is HistoryMarkdownBlock.Quote -> blocks.asSequence().flatMap { it.artifacts() }
        is HistoryMarkdownBlock.Table ->
            rows.asSequence().flatten().flatMap { it.content.cards.asSequence() }
        is HistoryMarkdownBlock.Code,
        is HistoryMarkdownBlock.Math,
        is HistoryMarkdownBlock.Divider -> emptySequence()
    }

private fun historyMarkdownRows(
    table: TableBlock,
    interactiveLinks: Boolean,
    inlineImages: Boolean = false,
    replyCopy: ReplyCopy? = null,
    seenArtifacts: MutableSet<String>? = null,
    requireUrlTerminator: Boolean = false,
    actionContext: ConversationActionContext? = null,
    readOnlyImageLabel: String? = null,
    timeFormat: MarkdownTimeFormat? = null,
    source: String? = null,
    templateVariables: Boolean = false,
): List<List<HistoryMarkdownCell>> =
    table
        .markdownRows()
        .map { row ->
            row.markdownCells()
                .map { cell ->
                    val images = if (inlineImages) mutableListOf<MarkdownImage>() else null
                    HistoryMarkdownCell(
                        HistoryMarkdownContent(
                            renderHistoryMarkdownNode(
                                cell,
                                seenArtifacts = seenArtifacts,
                                imageArtifactCardsOnly = true,
                                interactiveLinks = interactiveLinks,
                                images = images,
                                replyCopy = replyCopy,
                                requireUrlTerminator = requireUrlTerminator,
                                actionContext = actionContext,
                                inTable = true,
                                tableEscapes =
                                    if (interactiveLinks && source != null)
                                        cell.tablePipeEscapes(source)
                                    else emptyList(),
                                readOnlyImageLabel = readOnlyImageLabel,
                                timeFormat = timeFormat,
                                templateVariables = templateVariables,
                            ),
                            images.orEmpty(),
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

@Composable
private fun tableColumnWidths(
    rows: List<List<HistoryMarkdownCell>>,
    available: Dp,
    showCards: Boolean,
    links: ConversationLinkActions?,
): List<Dp> {
    val measurer = rememberTextMeasurer()
    val body = MaterialTheme.typography.bodyMedium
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
            val maximum = 240.dp
            val header = body.copy(fontWeight = FontWeight.SemiBold)
            // Modifier.padding rounds each side separately.
            val padding = MarkdownTableHorizontalPadding.roundToPx() * 2
            val constraints = Constraints(maxWidth = maximum.roundToPx() - padding)
            fun width(text: AnnotatedString, style: TextStyle): Dp {
                if (text.isEmpty()) return 0.dp
                if (text.length > 96) return maximum
                val textWidth =
                    measurer.conversationTextWidth(text, style, constraints, density, links)
                return (textWidth + padding).toDp()
            }
            // Bound extra text layout to the header and one body sample per column.
            val preferred =
                rows.first().mapIndexed { column, first ->
                    var longest = AnnotatedString("")
                    var image = false
                    rows.forEachIndexed { index, row ->
                        val content = row.getOrNull(column)?.content ?: return@forEachIndexed
                        // Leave room for both labels between the thumbnail and chevron.
                        if (showCards && content.cards.isNotEmpty()) return@mapIndexed maximum
                        if (content.images.isNotEmpty()) image = true
                        val text = content.text
                        if (index > 0 && text.length > longest.length) longest = text
                    }
                    maxOf(width(first.content.text, header), width(longest, body))
                        .coerceIn(if (image) 168.dp else 64.dp, maximum)
                }
            // Grow proportionally until the widest column reaches its cap. Never shrink images.
            val scale =
                (available / preferred.fold(0.dp, Dp::plus)).coerceIn(1f, maximum / preferred.max())
            preferred.map { it * scale }
        }
    }
}

@Composable
private fun TableCopyHeader(
    source: ReplyMarkdownSource,
    path: String,
    artifacts: ChatArtifactActions?,
    copy: ConversationCopyActions,
    highlighted: Boolean,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val imageLabel = stringResource(ArtifactsR.string.artifact_image)
    val latestInteractive by rememberUpdatedState(LocalDestinationInteractive.current)
    ConversationBlockHeader(
        stringResource(R.string.conversation_table),
        UiR.string.conversation_table_copy,
        onCopy = {
            if (!latestInteractive) return@ConversationBlockHeader
            copy.job.launch(scope) {
                val text =
                    withCurrentCopyImages(artifacts) { authorized ->
                        val document =
                            if (mayContainUrlCandidate(source.text))
                                parseConversationMarkdownWithLinks(source.text)
                            else parseCodeMarkdownDocument(source.text)
                        (document.markdownBlockAt(path) as? TableBlock)?.markdownForCopy(
                            imageLabel,
                            authorized,
                            source.timeFormat,
                        )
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
        },
        highlighted = highlighted,
    )
}

@Composable
private fun HistoryMarkdownTable(
    table: HistoryMarkdownBlock.Table,
    modifier: Modifier,
    highlighted: Boolean,
    focusPrefix: String,
    links: ConversationLinkActions?,
    artifacts: ChatArtifactActions?,
    artifactTurnKey: String?,
    path: String,
    hit: String?,
    findImage: String?,
    highlight: ConversationFindHighlight?,
    messageBlock: String,
) {
    val rows = table.rows
    if (rows.firstOrNull().isNullOrEmpty()) return
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(modifier) {
        val widths =
            tableColumnWidths(rows, maxWidth, showCards = artifactTurnKey != null, links = links)
        val gridWidth = widths.fold(0.dp, Dp::plus)
        Surface(
            Modifier.width(gridWidth).conversationFrame(),
            shape = RoundedCornerShape(12.dp),
            color = if (highlighted) colors.secondaryContainer else colors.background,
            contentColor = if (highlighted) colors.onSecondaryContainer else colors.onSurface,
            border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            Column {
                LocalConversationCopy.current?.let { copy ->
                    TableCopyHeader(table.source, path, artifacts, copy, highlighted)
                }
                Column(
                    Modifier.pagerAwareHorizontalScroll(rememberScrollState()).width(gridWidth),
                ) {
                    for ((index, row) in rows.withIndex()) {
                        if (index != 0) HorizontalDivider(color = colors.outlineVariant)
                        Row(
                            when {
                                highlighted -> Modifier
                                index == 0 -> Modifier.background(colors.surfaceContainerHigh)
                                index % 2 == 0 -> Modifier.background(colors.surfaceContainerLow)
                                else -> Modifier
                            },
                        ) {
                            for ((column, cell) in row.withIndex()) {
                                val cellPath = "$path/$index/$column"
                                val selected = highlight.takeIf { cellPath == hit }
                                val cellStyle =
                                    MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (index == 0) FontWeight.SemiBold else null,
                                    )
                                HistoryMarkdownContent(
                                    cell.content,
                                    if (selected?.target?.highlighted == true)
                                        cellStyle.copy(color = colors.onSecondaryContainer)
                                    else cellStyle,
                                    "$focusPrefix/$index/$column",
                                    links,
                                    // Reveal the entire cell, including space for the highlight
                                    // outline.
                                    Modifier.width(widths[column])
                                        .conversationFindHighlight(
                                            selected,
                                            MarkdownTableCellPadding,
                                        )
                                        .padding(MarkdownTableCellPadding),
                                    artifacts,
                                    artifactTurnKey,
                                    alignment = cell.alignment,
                                    imageScope =
                                        ImageFocusScope(
                                            messageBlock,
                                            cellPath,
                                            findImage,
                                            highlight,
                                        ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun conversationMarkdownForCopy(
    source: String,
    imageLabel: String,
    authorizedImages: Map<String, String> = emptyMap(),
    timeFormat: MarkdownTimeFormat? = null,
): String {
    val document =
        if (mayContainUrlCandidate(source)) parseConversationMarkdownWithLinks(source)
        else parseHistoryMarkdownDocument(source)
    return document.markdownForCopy(imageLabel, authorizedImages, timeFormat)
}

private fun Node.markdownForCopy(
    imageLabel: String,
    authorizedImages: Map<String, String>,
    timeFormat: MarkdownTimeFormat?,
): String {
    val copy = ReplyCopy(imageLabel, authorizedImages)
    val text =
        renderHistoryMarkdownNode(
                this,
                replyCopy = copy,
                timeFormat = timeFormat,
            )
            .text
    // Remove block spacing while retaining explicit line breaks and empty table cells.
    val end = maxOf(text.indexOfLast { it != '\n' } + 1, copy.lastContentEnd)
    return text.substring(0, end)
}

private val tableCellSeparators = Regex("[\\t\\r\\n]+")

private class ReplyCopy(val imageLabel: String, val authorizedNames: Map<String, String>) {
    var lastContentEnd: Int = 0

    fun target(source: String, outer: String?): String? {
        if (outer != null) {
            when (val artifact = parseMessageArtifact(outer)) {
                is MessageArtifact.Reference ->
                    return artifact.canonicalLink.takeIf { it in authorizedNames }?.let(::webLink)
                is MessageArtifact.AuthenticatedFile -> return null
                is MessageArtifact.PublishedFile -> return artifact.url.stableTarget()
                is MessageArtifact.PublishedSite -> return artifact.url.stableTarget()
                is MessageArtifact.HostedSite -> return artifact.url.stableTarget()
                null -> Unit
            }
            return when (val link = conversationLink(outer)) {
                is ConversationLink.Chat -> webLink(outer)
                is ConversationLink.Web -> link.url.stableTarget()
                is ConversationLink.Mail -> link.uri.takeIf { '?' !in it }
                is ConversationLink.Workflow,
                null -> null
            }
        }
        if (source.startsWith("/artifacts/")) return webLink(source)
        return (parsePreviewTarget(source) as? PreviewTarget.ExternalMedia)?.url?.stableTarget()
    }

    private fun webLink(value: String): String =
        if (value.startsWith('/')) "${BuildConfig.WEB_ORIGIN.trimEnd('/')}$value" else value

    private fun HttpUrl.stableTarget(): String? =
        toString().takeIf { query == null && !encodedPath.startsWith("/cdn-cgi/image/") }
}

/** The artifact loader builds one tree off the UI thread for rendering and viewer targets. */
internal class ArtifactMarkdownDocument(
    private val source: String,
    private val inlineImages: Boolean = true,
    timeFormat: (() -> MarkdownTimeFormat)? = null,
) : ArtifactMarkdownContent {
    private fun parse(format: MarkdownTimeFormat?) =
        historyMarkdownBlocks(
            source,
            artifactCards = false,
            interactiveLinks = true,
            inlineImages = inlineImages,
            showCode = true,
            timeFormat = format,
            htmlPreview = inlineImages,
        )

    // Restore the scroll offset against the localized text on the first measure.
    private val hasTime = source.mayContainMarkdownTime()
    private val initialFormat = if (hasTime) timeFormat?.invoke() else null
    // A return path can outlive the loaded file. Keep only its revision in navigation.
    override val revision = source.encodeUtf8().sha256()
    private val blocks = parse(initialFormat)
    override val images = blocks.galleryInserts().previewPages(DocumentBlock) { true }
    // A linked image is still loaded inline even though it has no gallery entry.
    override val hasInlineMedia =
        images.isNotEmpty() || blocks.galleryInserts().any { it.second is MarkdownImage }
    override val hasHtmlPreviews = blocks.hasHtmlPreview()

    override fun codeAt(target: ConversationCodeTarget) = blocks.codeAt(target.path)?.source

    @Composable
    override fun Content(style: TextStyle, actions: ArtifactDocumentActions?) {
        val format =
            if (hasTime) LocalMarkdownTimeFormat.current ?: rememberMarkdownTimeFormat() else null
        val content =
            if (format != initialFormat) {
                var formatted by remember(this) { mutableStateOf(blocks) }
                LaunchedEffect(this, format) {
                    formatted = withContext(Dispatchers.Default) { parse(format) }
                }
                formatted
            } else blocks
        val chatActions = actions as? ChatArtifactDocumentActions
        val artifacts = chatActions?.media
        val links = chatActions?.links
        val code = chatActions?.let {
            ConversationCodeBody(it.code, "document", 0, it.media.restoreReply)
        }
        val feedback by rememberUpdatedState(chatActions?.code?.feedback)
        val copy =
            if (chatActions != null) remember { ConversationCopyActions { feedback?.invoke(it) } }
            else null
        if (rememberDestinationResumed()) {
            RestoreMarkdownFocus(
                content,
                DocumentBlock,
                artifacts,
                links,
                code,
                artifacts?.restoreReply,
            )
        }
        CompositionLocalProvider(LocalConversationCopy provides copy) {
            HistoryMarkdownBlocks(
                content,
                style,
                artifacts,
                focusPrefix = DocumentBlock,
                artifactTurnKey = DocumentBlock,
                modifier = Modifier.fillMaxWidth(),
                links = links,
                code = code,
                htmlBlockScope = "document/${revision.hex()}",
            )
        }
    }

    private companion object {
        const val DocumentBlock = "document/0"
    }
}

private val templateVariablePattern = Regex("\\{\\{([^{}\\r\\n]+)\\}\\}")

private fun renderHistoryMarkdownNode(
    node: Node,
    seenArtifacts: MutableSet<String>? = null,
    interactiveLinks: Boolean = false,
    images: MutableList<MarkdownImage>? = null,
    replyCopy: ReplyCopy? = null,
    imageArtifactCardsOnly: Boolean = false,
    requireUrlTerminator: Boolean = false,
    actionContext: ConversationActionContext? = null,
    actions: MutableList<MarkdownAction>? = null,
    inTable: Boolean = false,
    tableEscapes: List<Int> = emptyList(),
    readOnlyImageLabel: String? = null,
    timeFormat: MarkdownTimeFormat? = null,
    templateVariables: Boolean = false,
    paragraphBreak: (Paragraph) -> String = { if (it.parent is ListItem) "\n" else "\n\n" },
): AnnotatedString = buildAnnotatedString {
    val builder = this
    node.accept(
        object : AbstractVisitor() {
            private val listNumbers = mutableMapOf<OrderedList, Int>()
            private var copiedImages = 0
            private var linkDepth = 0
            private var imageFallbackDepth = 0
            private val timeFormatter = timeFormat?.let { format ->
                lazy(LazyThreadSafetyMode.NONE) { format.formatter() }
            }
            private val showColors: Boolean
                get() = replyCopy == null && linkDepth == 0 && imageFallbackDepth == 0

            private fun actionFor(destination: String): ConversationActionBlock? =
                classifyConversationActionUrl(destination, actionContext)?.takeIf {
                    !inTable || it is ConversationActionBlock.Unavailable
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
                val action = actionFor(destination)
                if (action != null) {
                    append(node.raw)
                    actions?.add(MarkdownAction(start, length, action))
                    return
                }
                if (!inTable && seenArtifacts != null) {
                    val artifact = parseMessageArtifact(destination)
                    if (artifact != null && seenArtifacts.add(artifact.identityKey)) {
                        append(artifact.defaultTitle)
                        addStringAnnotation("artifact", artifact.previewLink, start, length)
                        return
                    }
                }
                append(node.raw)
                if (interactiveLinks && conversationLink(destination) != null) {
                    annotateLink(node, destination, start, length)
                }
            }

            override fun visit(node: org.commonmark.node.CustomBlock) {
                if (node is TableBlock) {
                    val rows =
                        historyMarkdownRows(
                            node,
                            interactiveLinks,
                            replyCopy = replyCopy,
                            requireUrlTerminator = requireUrlTerminator,
                            actionContext = actionContext,
                            readOnlyImageLabel = readOnlyImageLabel,
                            timeFormat = timeFormat,
                            templateVariables = templateVariables,
                        )
                    for ((rowIndex, row) in rows.withIndex()) {
                        if (rowIndex > 0) append('\n')
                        for ((index, cell) in row.withIndex()) {
                            if (index > 0) append('\t')
                            val content = cell.content.text
                            if (replyCopy == null) append(content)
                            else append(content.text.replace(tableCellSeparators, " "))
                        }
                    }
                    replyCopy?.lastContentEnd = length
                    append("\n\n")
                } else if (node is MarkdownMathBlock) {
                    append(node.formula.raw)
                    append("\n\n")
                } else visitChildren(node)
            }

            override fun visit(node: org.commonmark.node.CustomNode) {
                when (node) {
                    is BareConversationLink -> visitBareLink(node)
                    is MarkdownMathInline ->
                        appendMath(
                            node.formula,
                            render = replyCopy == null && imageFallbackDepth == 0,
                        )
                    is SafeHtmlSpanNode -> {
                        pushStyle(node.kind.spanStyle())
                        visitChildren(node)
                        pop()
                    }
                    is MarkdownTimeNode -> {
                        val formatted =
                            node.epochMillis?.let { timeFormatter?.value?.formatMarkdownTime(it) }
                        if (formatted == null) visitChildren(node) else append(formatted)
                    }
                    is Strikethrough -> {
                        pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
                        visitChildren(node)
                        pop()
                    }
                    is TaskListItemMarker -> Unit
                    else -> visitChildren(node)
                }
            }

            override fun visit(node: MarkdownText) {
                if (templateVariables && "{{" in node.literal) {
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
                replyCopy?.lastContentEnd = length
            }

            override fun visit(node: StrongEmphasis) {
                pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                visitChildren(node)
                pop()
            }

            override fun visit(node: Emphasis) {
                pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                visitChildren(node)
                pop()
            }

            override fun visit(node: Code) {
                pushStyle(SpanStyle(fontFamily = FontFamily.Monospace))
                val start = length
                append(node.literal)
                pop()
                if (showColors && isExactHexRgbColor(node.literal)) {
                    addStringAnnotation(ConversationColorAnnotation, node.literal, start, length)
                }
            }

            override fun visit(node: FencedCodeBlock) {
                code(node.literal)
            }

            override fun visit(node: IndentedCodeBlock) {
                code(node.literal)
            }

            private fun code(text: String) {
                builder.pushStyle(SpanStyle(fontFamily = FontFamily.Monospace))
                builder.append(text)
                builder.pop()
                builder.append("\n")
            }

            override fun visit(node: Heading) {
                visitChildren(node)
                append("\n\n")
            }

            override fun visit(node: Link) {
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
                val action = actionFor(node.destination)
                val artifact =
                    if (action == null && seenArtifacts != null) {
                        parseMessageArtifact(node.destination)?.takeIf {
                            !imageArtifactCardsOnly || it.kind == ArtifactKind.Image
                        }
                    } else null
                val readOnlyArtifact =
                    if (
                        readOnlyImageLabel != null &&
                            replyCopy == null &&
                            action == null &&
                            artifact == null
                    ) {
                        parseMessageArtifact(node.destination)
                    } else null
                if (
                    literalOnlyDestination &&
                        artifact != null &&
                        seenArtifacts?.add(artifact.identityKey) == true
                ) {
                    append(artifact.defaultTitle)
                    addStringAnnotation("artifact", artifact.previewLink, start, length)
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
                        actions?.add(MarkdownAction(length, length, action))
                        return
                    }
                    if (interactiveLinks && conversationLink(node.destination) != null) {
                        var offset = start
                        for (index in imageCount until images.size) {
                            val image = images[index]
                            if (offset < image.start)
                                annotateLink(
                                    node,
                                    node.destination,
                                    offset,
                                    image.start,
                                    index - imageCount,
                                )
                            offset = image.end
                        }
                        if (offset < length)
                            annotateLink(
                                node,
                                node.destination,
                                offset,
                                length,
                                images.size - imageCount,
                            )
                    }
                    return
                }
                if (action != null) {
                    val hasCustomLabel = !literalOnlyDestination && length > start
                    if (length == start) append(node.destination)
                    actions?.add(
                        MarkdownAction(start, length, action, retainsLabel = hasCustomLabel),
                    )
                    return
                }
                if (artifact != null) {
                    if (length == start) append(artifact.defaultTitle)
                    if (seenArtifacts?.add(artifact.identityKey) == true) {
                        addStringAnnotation("artifact", artifact.previewLink, start, length)
                    } else if (interactiveLinks && conversationLink(node.destination) != null) {
                        annotateLink(node, node.destination, start, length)
                    }
                    return
                }
                if (interactiveLinks && conversationLink(node.destination) != null) {
                    if (length == start) append(node.destination)
                    annotateLink(node, node.destination, start, length)
                    return
                }
                if (readOnlyImageLabel != null && replyCopy == null) {
                    if (readOnlyArtifact != null) {
                        if (length == start) append(readOnlyArtifact.defaultTitle)
                        return
                    }
                    // Retired remote-access links still keep a readable label in the share preview.
                    if (
                        conversationLink(node.destination) != null ||
                            TrustedPlatformUrls.parseTrustedPlatformUrl(node.destination)
                                ?.let(::isRetiredRemoteAuthorizationUrl) == true
                    ) {
                        if (length == start) append(node.destination)
                        return
                    }
                }
                append(" (")
                append(node.destination)
                append(")")
            }

            override fun visit(node: Image) {
                val outer =
                    generateSequence(node.parent) { it.parent }
                        .filterIsInstance<Link>()
                        .firstOrNull()
                        ?.destination
                val artifact = parseMessageArtifact(node.destination)
                if (
                    outer == null &&
                        replyCopy == null &&
                        artifact != null &&
                        !artifact.mayRenderInlineMedia
                ) {
                    val title = node.imageDescription().ifBlank { artifact.defaultTitle }
                    if (
                        !inTable &&
                            seenArtifacts != null &&
                            (!imageArtifactCardsOnly || artifact.kind == ArtifactKind.Image)
                    ) {
                        val start = length
                        append(title)
                        if (seenArtifacts.add(artifact.identityKey)) {
                            addStringAnnotation("artifact", artifact.previewLink, start, length)
                        } else if (interactiveLinks && conversationLink(node.destination) != null) {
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
                if (images != null || replyCopy != null) {
                    val description = node.imageDescription()
                    val source = inlineImageSource(node.destination)
                    if (replyCopy != null) {
                        if (artifact != null && !artifact.mayRenderInlineMedia) {
                            append(description.ifBlank { artifact.defaultTitle })
                            replyCopy.target(node.destination, outer ?: node.destination)?.let {
                                append(" [$it]")
                            }
                            copiedImages++
                            return
                        }
                        val name = source?.let { replyCopy.authorizedNames[it] }
                        append(description.ifBlank { name ?: replyCopy.imageLabel })
                        if (source != null && name != null) {
                            replyCopy.target(source, outer)?.let { append(" [$it]") }
                        }
                        copiedImages++
                        return
                    }
                    if (images != null && (artifact == null || artifact.mayRenderInlineMedia)) {
                        val start = length
                        append(description.ifBlank { "\uFFFC" })
                        images.add(
                            MarkdownImage(start, length, images.size, source, description, outer),
                        )
                        return
                    }
                }
                if (readOnlyImageLabel != null && images == null) {
                    val fallbackLabel =
                        when (artifact) {
                            is MessageArtifact.AuthenticatedFile ->
                                artifact.filename ?: readOnlyImageLabel
                            is MessageArtifact.Reference ->
                                if (artifact.mayRenderInlineMedia) readOnlyImageLabel
                                else artifact.defaultTitle
                            is MessageArtifact.PublishedFile,
                            is MessageArtifact.PublishedSite,
                            is MessageArtifact.HostedSite -> artifact.defaultTitle
                            null -> readOnlyImageLabel
                        }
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

            override fun visit(node: BlockQuote) {
                append("│ ")
                visitChildren(node)
            }

            override fun visit(node: ThematicBreak) {
                append("────────\n")
            }

            override fun visit(node: ListItem) {
                val parent = node.parent
                val taskChecked = node.taskListCheckedState()
                if (parent is OrderedList) {
                    val number = listNumbers[parent] ?: checkNotNull(parent.markerStartNumber)
                    listNumbers[parent] = number + 1
                    append("$number. ")
                    if (taskChecked != null) append(if (taskChecked) "[x] " else "[ ] ")
                } else if (taskChecked != null) {
                    append(if (taskChecked) "[x] " else "[ ] ")
                } else {
                    append("• ")
                }
                visitChildren(node)
            }
        },
    )
}

private fun SafeHtmlKind.spanStyle(): SpanStyle =
    when (this) {
        SafeHtmlKind.Bold -> SpanStyle(fontWeight = FontWeight.Bold)
        SafeHtmlKind.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
        SafeHtmlKind.Strikethrough -> SpanStyle(textDecoration = TextDecoration.LineThrough)
        SafeHtmlKind.Superscript ->
            SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = 0.75.em)
        SafeHtmlKind.Subscript ->
            SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = 0.75.em)
        SafeHtmlKind.Keyboard ->
            SpanStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
    }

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
