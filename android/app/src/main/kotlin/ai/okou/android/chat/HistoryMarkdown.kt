package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.artifacts.ArtifactDocumentActions
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactMarkdownContent
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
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
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.restoreFocusIfKeyboard
import android.graphics.Bitmap
import androidx.compose.foundation.Image as ComposeImage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okio.ByteString.Companion.encodeUtf8
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.BlockQuote
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock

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

private fun MessageArtifact.toMarkdownArtifactMatch(): MarkdownArtifactMatch =
    MarkdownArtifactMatch(
        identityKey = identityKey,
        defaultTitle = defaultTitle,
        previewLink = previewLink,
        isImage = kind == ArtifactKind.Image,
        mayRenderInlineMedia = mayRenderInlineMedia,
        readOnlyFallbackLabel =
            when (this) {
                is MessageArtifact.AuthenticatedFile -> filename
                is MessageArtifact.Reference -> if (mayRenderInlineMedia) null else defaultTitle
                is MessageArtifact.PublishedFile,
                is MessageArtifact.PublishedSite,
                is MessageArtifact.HostedSite -> defaultTitle
            },
    )

private val BaseConversationParseHooks =
    MarkdownParseHooks(
        parseArtifact = { parseMessageArtifact(it)?.toMarkdownArtifactMatch() },
        resolveInlineImage = ::inlineImageSource,
    )

private val SharePreviewHooks = MarkdownParseHooks(linkLabelsOnly = true)

internal data class OptionsText(
    val threadId: String,
    private val selected: Map<String, String> = emptyMap(),
    private val unavailable: Set<String> = emptySet(),
    private val hasModel: Boolean = true,
) {
    fun content(
        request: OptionsActionRequest,
        previewHooks: MarkdownParseHooks? = null,
    ): MarkdownContent {
        // Cached chat can render a placeholder before the workspace attaches its card models.
        if (!hasModel || request.requestId in unavailable)
            return MarkdownContent(AnnotatedString(""))
        val payload = request.payload
        val option = payload.selectedOption(selected[request.requestId])
        // Match the card's link labels, then discard the link annotations for read-only text.
        val preview =
            optionsPreviewBlocks(option.preview, interactiveLinks = true, parseHooks = previewHooks)
                .markdownFindPassages()
                .joinToString("\n\n") { it.text.trimEnd('\n') }
        val text =
            listOfNotNull(
                    payload.title,
                    option.label.takeIf { payload.options.size > 1 },
                    preview,
                    payload.note,
                )
                .joinToString("\n")
        return MarkdownContent(AnnotatedString(text))
    }
}

private fun OptionsActionRequest.cardContent(json: String): MarkdownContent {
    val action = ConversationActionBlock.Options("#okou-options-$requestId", this)
    return MarkdownContent(
        AnnotatedString(json),
        actions = listOf(MarkdownInsert.Action(0, json.length, action)),
    )
}

private fun conversationParseHooks(
    actionContext: ConversationActionContext?,
    messageKey: String? = null,
    optionsText: OptionsText? = null,
    optionsPreviewHooks: MarkdownParseHooks? = null,
    gmailAttachment: GmailAttachmentRequest? = null,
): MarkdownParseHooks {
    if (actionContext == null && optionsText == null) return BaseConversationParseHooks
    val threadId = optionsText?.threadId ?: actionContext?.takeIf { it.chatFormsEnabled }?.threadId
    val optionsFence: ((String, Int) -> MarkdownContent?)? =
        if (threadId != null && messageKey != null) {
            { json, index ->
                parseOptionsFence(json, threadId, messageKey, index)?.let { request ->
                    optionsText?.content(request, optionsPreviewHooks) ?: request.cardContent(json)
                }
            }
        } else null
    if (actionContext == null)
        return MarkdownParseHooks(
            parseArtifact = BaseConversationParseHooks.parseArtifact,
            resolveInlineImage = BaseConversationParseHooks.resolveInlineImage,
            optionsFence = optionsFence,
        )
    return MarkdownParseHooks(
        parseArtifact = BaseConversationParseHooks.parseArtifact,
        classifyAction = { destination, inTable ->
            if (!inTable && gmailAttachment != null && destination == gmailAttachment.sourceUrl) {
                ConversationActionBlock.GmailAttachment(destination, gmailAttachment)
            } else
                classifyConversationActionUrl(destination, actionContext)?.takeIf {
                    !inTable || it is ConversationActionBlock.Unavailable
                }
        },
        standaloneParagraphAction = { destination ->
            mailReviewLink(destination)?.let { ConversationActionBlock.Mail(destination, it) }
        },
        resolveInlineImage = BaseConversationParseHooks.resolveInlineImage,
        optionsFence = optionsFence,
    )
}

internal fun HistoryMessage.hasOptionsCard(
    context: ConversationActionContext,
    interactiveLinks: Boolean = true,
    artifactCards: Boolean = true,
    inlineImages: Boolean = true,
    timeFormat: MarkdownTimeFormat? = null,
): Boolean {
    // CommonMark can decode numeric character references in a link destination or fence info.
    if (
        blocks.none {
            it.kind == HistoryBlockKind.Text && ("options" in it.text || "&#" in it.text)
        }
    )
        return false
    // An inline image or localized time can consume a link in its description.
    return ReplyMarkdown(
            blocks,
            interactiveLinks,
            requireUrlTerminator = streaming,
            actionContext = context,
            timeFormat = timeFormat,
            artifactCards = artifactCards,
            inlineImages = inlineImages,
            messageId = id,
        )
        .hasOptionsCard()
}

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
    if ("/card/" !in focus || entry.work.none { it.id == reply }) return this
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
    messageId: String? = null,
    readOnlyOptions: OptionsText? = null,
) {
    private val gmailAttachment =
        if (
            actionContext?.gmailAttachmentsEnabled == true &&
                messageId != null &&
                !requireUrlTerminator &&
                readOnlyOptions == null
        ) {
            blocks
                .singleOrNull {
                    it.kind == HistoryBlockKind.Text && "#gmail-attachment?" in it.text
                }
                ?.let { GmailAttachmentRequest.parse(actionContext.threadId, messageId, it.text) }
        } else null
    private val parsed = blocks.mapIndexed { index, block ->
        if (block.kind != HistoryBlockKind.Text) emptyList()
        else
            markdownBlocks(
                block.text,
                artifactCards = artifactCards,
                interactiveLinks = interactiveLinks,
                inlineImages = inlineImages,
                showCode = showCode,
                requireUrlTerminator = requireUrlTerminator,
                parseHooks =
                    conversationParseHooks(
                        actionContext,
                        // Share already supplies the original message/block key.
                        if (readOnlyOptions != null) messageId else messageId?.let { "$it/$index" },
                        readOnlyOptions,
                        optionsPreviewHooks = SharePreviewHooks,
                        gmailAttachment = gmailAttachment,
                    ),
                readOnlyImageLabel = readOnlyImageLabel,
                timeFormat = timeFormat,
                htmlPreview = actionContext?.htmlPreviewEnabled == true,
            )
    }
    private val recap = blocks.singleOrNull()?.kind == HistoryBlockKind.WorkflowRecap
    val startsWithCard =
        recap || parsed.firstOrNull()?.firstOrNull()?.startsWithVisibleCard(artifactCards) == true
    val footer =
        if (recap) ReplyArtifactGroup(earlier, followsCard = true)
        else earlier.afterLatestReply(parsed)

    fun hasOptionsCard(): Boolean = parsed.any { markdown ->
        markdown.hasAction { it.payload is ConversationActionBlock.Options }
    }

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

private fun MarkdownInsert.Card.toReplyArtifact(): ReplyArtifact = ReplyArtifact(link, title)

internal fun MarkdownInsert.viewerFocusKey(messageBlock: String, path: String): String =
    when (this) {
        is MarkdownInsert.Card ->
            inlineKey ?: "image/$messageBlock/$path/card/${toReplyArtifact().focusId}"
        is MarkdownInsert.Image -> imageFocusKey(messageBlock, "$path/$ordinal", source)
        is MarkdownInsert.Action ->
            imageFocusKey(
                messageBlock,
                "$path/action/$start",
                (payload as ConversationActionBlock).originalUrl,
            )
    }

private fun Sequence<Pair<String, MarkdownInsert>>.previewPages(
    messageBlock: String,
    canOpenLink: (ConversationLink) -> Boolean,
): List<Pair<String, ArtifactPreviewEntry>> = mapNotNull { (path, insert) ->
    when (insert) {
        is MarkdownInsert.Card ->
            insert.viewerFocusKey(messageBlock, path) to insert.toReplyArtifact().previewEntry()
        is MarkdownInsert.Image -> {
            val source = insert.source ?: return@mapNotNull null
            val outerArtifact = insert.outerLink?.let(::messageArtifactLink) != null
            if (
                insert.outerLink?.let(::conversationLink)?.let(canOpenLink) == true || outerArtifact
            )
                return@mapNotNull null
            insert.viewerFocusKey(messageBlock, path) to
                ArtifactPreviewEntry(source, insert.description)
        }
        is MarkdownInsert.Action -> null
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
    val readOnlyOptions: OptionsText?,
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
    readOnlyOptions: OptionsText? = null,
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
                readOnlyOptions,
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
                messageId = messageId,
                readOnlyOptions = input.readOnlyOptions,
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
    readOnlyOptions: OptionsText? = null,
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
            readOnlyOptions,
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
    blocks: List<MarkdownBlock>,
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
            val present =
                blocks.hasRenderedLinkFocusKey(messageId, linkRestore) { action, key ->
                    action.payload is ConversationActionBlock.Mail && key == linkRestore
                }
            if (!present) onRestoreLinkReply?.invoke()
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
    blocks: List<MarkdownBlock>,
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
    code: ConversationCodeBody? = null,
    parentHighlighted: Boolean = false,
    htmlBlockScope: String = focusPrefix,
) {
    val imageLabel = stringResource(ArtifactsR.string.artifact_image)
    val mermaidPreview = artifacts?.toMermaidPreviewActions()
    val htmlImages = artifacts?.images?.let { ChatHtmlPreviewImageResolver(it, artifacts.threadId) }
    val renderCard: (@Composable (MarkdownInsert.Card, String) -> Unit)? =
        if (artifacts == null) null
        else {
            { insert, path ->
                MessageArtifactCard(
                    insert.toReplyArtifact(),
                    artifactTurnKey,
                    artifacts,
                    imageKey = insert.viewerFocusKey(focusPrefix, path),
                )
            }
        }
    val renderImage: MarkdownImageSlot? =
        if (artifacts == null || artifacts.images == null) null
        else {
            { insert, path ->
                val imagePath = path?.let { "$it/${insert.ordinal}" }
                key(insert.ordinal, insert.source) {
                    ConversationInlineImage(
                        insert.description,
                        insert.source,
                        insert.outerLink,
                        imagePath?.let { imageFocusKey(focusPrefix, it, insert.source) },
                        artifacts,
                        links,
                        highlight.takeIf { imagePath != null && findImage == imagePath },
                    )
                }
            }
        }
    val galleries =
        remember(
            blocks,
            focusPrefix,
            artifacts?.mediaGalleryEnabled,
            renderImage != null,
            compactReply,
            links?.canOpenNonMail,
            findImage,
        ) {
            if (
                artifacts?.mediaGalleryEnabled == true &&
                    renderImage != null &&
                    !compactReply &&
                    findImage == null
            )
                blocks.replyMediaSpans(focusPrefix, links?.canOpenNonMail == true)
            else emptyMap()
        }
    val embeds =
        MarkdownEmbedSlots(
            media = galleries,
            renderMedia = { items ->
                if (artifacts != null) ConversationMediaGallery(items, artifacts, links)
            },
            mermaidPreview = mermaidPreview,
            htmlImages = htmlImages,
            renderCard = renderCard,
            renderAction = { insert, actionFocusPrefix, inlineText ->
                ConversationMarkdownActionCard(
                    insert = insert,
                    action = insert.payload as ConversationActionBlock,
                    messageBlock = focusPrefix,
                    focusPrefix = actionFocusPrefix,
                    links = links,
                    inlineText = inlineText,
                )
            },
            renderImage = renderImage,
            copyTable = { source, path ->
                withCurrentCopyImages(artifacts) { authorized ->
                    val document =
                        if (mayContainUrlCandidate(source.text)) {
                            parseConversationMarkdownWithLinks(source.text)
                        } else {
                            parseCodeMarkdownDocument(source.text)
                        }
                    (document.markdownBlockAt(path) as? TableBlock)?.markdownForCopy(
                        ReplyCopy(imageLabel, authorized).toMarkdownCopyHooks(),
                        source.timeFormat,
                        BaseConversationParseHooks,
                    )
                }
            },
        )
    val highlights =
        MarkdownHighlightSlots(
            isHighlighted = { path -> path == hit && highlight?.target?.highlighted == true },
            applyModifier = { base, path, padding ->
                base.conversationFindHighlight(highlight.takeIf { path == hit }, padding)
            },
        )
    MarkdownBlocks(
        blocks = blocks,
        style = style,
        focusPrefix = focusPrefix,
        modifier = modifier,
        embeds = embeds,
        highlights = highlights,
        links = links,
        compactReply = compactReply,
        code = code,
        parentHighlighted = parentHighlighted,
        htmlBlockScope = htmlBlockScope,
    )
}

@Composable
private fun ConversationMarkdownActionCard(
    insert: MarkdownInsert.Action,
    action: ConversationActionBlock,
    messageBlock: String,
    focusPrefix: String,
    links: ConversationLinkActions?,
    inlineText: @Composable () -> Unit,
) {
    when (action) {
        is ConversationActionBlock.Unavailable ->
            ConversationUnavailableActionCard(
                Modifier.conversationFrame(),
                retiredRemoteAccess = action.retiredRemoteAccess,
            )
        is ConversationActionBlock.RemoteDevice ->
            RemoteDeviceConversationCard(action.request, Modifier.conversationFrame())
        is ConversationActionBlock.Connector ->
            ConnectorConversationCard(action, messageBlock, Modifier.conversationFrame())
        is ConversationActionBlock.BrowserAuthorization ->
            BrowserAuthorizationCard(
                action.request,
                LocalConversationActionCards.current?.browserAuthorizations,
                Modifier.conversationFrame(),
            )
        is ConversationActionBlock.WorkspaceAction ->
            when (val request = action.request) {
                is ConversationWorkspaceRequest.Reset ->
                    CodexResetCard(request, Modifier.conversationFrame())
            }
        is ConversationActionBlock.Handoff ->
            ConversationHandoffCard(action.request, Modifier.conversationFrame())
        is ConversationActionBlock.BrowserSession ->
            BrowserSessionCard(
                action.originalUrl,
                action.threadId,
                LocalConversationActionCards.current?.browserSessions,
                Modifier.conversationFrame(),
            )
        is ConversationActionBlock.Elicitation ->
            ElicitationActionCard(action.request, Modifier.conversationFrame())
        is ConversationActionBlock.Options ->
            OptionsActionCard(
                action.request,
                links = links,
                modifier = Modifier.conversationFrame(),
            )
        is ConversationActionBlock.GmailAttachment ->
            if (action.request == null) GmailAttachmentCard(Modifier.conversationFrame())
            else GmailRunAttachmentCard(action.request, Modifier.conversationFrame())
        is ConversationActionBlock.BrowserUserAction ->
            BrowserUserActionConversationCard(action.request, Modifier.conversationFrame())
        is ConversationActionBlock.Banking ->
            BankingConversationCard(action, messageBlock, Modifier.conversationFrame())
        is ConversationActionBlock.Mail -> {
            val cardFocusKey = "$focusPrefix/${insert.start}"
            val link = conversationLink(action.originalUrl)
            MailReviewCard(
                review = action.review,
                model = LocalConversationActionCards.current?.mailDrafts,
                canOpen = link != null && links?.canOpen(link) == true,
                onOpen = { if (link != null) links?.open(link, cardFocusKey) },
                focusKey = cardFocusKey,
                restoreFocusKey = links?.restoreKey,
                onFocusRestored = { links?.restored() },
                modifier = Modifier.conversationFrame(),
                renderProviderMark = { mark, size ->
                    val providerMark =
                        checkNotNull(mark as? ConnectorMailProviderMark) {
                            "Unexpected MailProviderMark: ${mark::class.qualifiedName}"
                        }
                    ConnectorMark(providerMark.icon, size) {
                        Icon(painterResource(UiR.drawable.okou_ic_mail), null, Modifier.size(size))
                    }
                },
                unavailable = inlineText,
            )
        }
    }
}

@Composable
internal fun MessageArtifactCard(
    artifact: ReplyArtifact,
    turnKey: String,
    actions: ChatArtifactActions,
    imageKey: String? = null,
) {
    val inputMode = LocalInputModeManager.current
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
                if (latestInteractive && focus.restoreFocusIfKeyboard(inputMode)) restoreFocus()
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
                val images = actions.images
                val thumbnail =
                    if (visualCard && images != null) {
                        val thumbnailSource = remember(link) { inlineImageSource(link) ?: link }
                        remember(images, actions.threadId, thumbnailSource) {
                                images.observeThumbnail(actions.threadId, thumbnailSource)
                            }
                            .collectAsStateWithLifecycle(
                                images.thumbnail(actions.threadId, thumbnailSource),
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

internal fun ConversationLink.replyArtifact(): MessageArtifact? =
    if (this is ConversationLink.Web && !hasParentTraversal) parseMessageArtifact(url.toString())
    else null

// Table cells and repeated mentions can render an artifact as a text link instead of a card.
internal fun MarkdownContent.artifactLinks(
    prefix: String,
    canOpenLink: (ConversationLink) -> Boolean,
): List<MarkdownInsert.Card> =
    text.inlineLinks(prefix).mapNotNull { (range, link, key) ->
        val artifact = link.replyArtifact() ?: return@mapNotNull null
        if (!canOpenLink(link)) return@mapNotNull null
        MarkdownInsert.Card(
            range.start,
            range.end,
            artifact.previewLink,
            text.text.substring(range.start, range.end),
            inlineKey = "link/$key",
        )
    }

internal fun conversationMarkdownFindPassages(
    source: String,
    artifactCards: Boolean,
    imageNames: Map<String, String>,
    requireUrlTerminator: Boolean = false,
    actionContext: ConversationActionContext? = null,
    timeFormat: MarkdownTimeFormat? = null,
    messageKey: String? = null,
    optionsText: OptionsText? = null,
): List<MarkdownFindPassage> =
    markdownBlocks(
            source,
            artifactCards = artifactCards,
            interactiveLinks = true,
            inlineImages = artifactCards,
            requireUrlTerminator = requireUrlTerminator,
            parseHooks = conversationParseHooks(actionContext, messageKey, optionsText),
            timeFormat = timeFormat,
            htmlPreview = actionContext?.htmlPreviewEnabled == true,
        )
        .markdownFindPassages(imageNames)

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
                    markdownBlocks(
                        block.text,
                        artifactCards = true,
                        interactiveLinks = false,
                        inlineImages = true,
                        requireUrlTerminator = message.streaming,
                        parseHooks = BaseConversationParseHooks,
                    )
            }
        }
        .flatMap { it.cardInserts() }
        .map { it.toReplyArtifact() }
        .distinctBy { it.identity }
        .toList()

private fun List<ReplyArtifact>.afterLatestReply(
    blocks: List<List<MarkdownBlock>>,
): ReplyArtifactGroup {
    if (isEmpty()) return ReplyArtifactGroup()
    val latestIdentities = mutableSetOf<String>()
    var endsWithCard = false
    for (markdown in blocks) {
        markdown
            .asSequence()
            .flatMap { it.cardInserts() }
            .mapTo(latestIdentities) { it.toReplyArtifact().identity }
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

internal fun conversationMarkdownForCopy(
    source: String,
    imageLabel: String,
    authorizedImages: Map<String, String> = emptyMap(),
    timeFormat: MarkdownTimeFormat? = null,
    messageKey: String? = null,
    optionsText: OptionsText? = null,
    streaming: Boolean = false,
    htmlPreviewEnabled: Boolean = false,
): String {
    val document =
        if (mayContainUrlCandidate(source)) parseConversationMarkdownWithLinks(source)
        else parseHistoryMarkdownDocument(source)
    return document.markdownForCopy(
        ReplyCopy(imageLabel, authorizedImages).toMarkdownCopyHooks(),
        timeFormat,
        conversationParseHooks(null, messageKey, optionsText),
        streaming = streaming,
        htmlPreview = htmlPreviewEnabled,
    )
}

private class ReplyCopy(val imageLabel: String, val authorizedNames: Map<String, String>) {
    fun toMarkdownCopyHooks(): MarkdownCopyHooks =
        MarkdownCopyHooks(imageLabel, authorizedNames, ::target)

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
        markdownBlocks(
            source,
            artifactCards = false,
            interactiveLinks = true,
            inlineImages = inlineImages,
            showCode = true,
            parseHooks = BaseConversationParseHooks,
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
        images.isNotEmpty() || blocks.galleryInserts().any { it.second is MarkdownInsert.Image }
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
        val artifacts = actions?.media
        val links = actions?.links
        val code = actions?.let {
            ConversationCodeBody(it.code, "document", 0, it.media.restoreReply)
        }
        val feedback by rememberUpdatedState(actions?.code?.feedback)
        val copy =
            if (actions != null) remember { ConversationCopyActions { feedback?.invoke(it) } }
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
