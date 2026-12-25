package ai.okou.android.chat

import ai.okou.android.artifacts.label
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.BlockQuote
import org.commonmark.node.Document
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import org.commonmark.node.Paragraph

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
    gmailAction: GmailActionLink? = null,
    inlineMediaLinks: Boolean = false,
): MarkdownParseHooks {
    if (actionContext == null && optionsText == null && !inlineMediaLinks)
        return BaseConversationParseHooks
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
            inlineMediaLinks = inlineMediaLinks,
        )
    return MarkdownParseHooks(
        parseArtifact = BaseConversationParseHooks.parseArtifact,
        classifyAction = { destination, inTable, link ->
            gmailAction?.match(destination, link)
                ?: classifyConversationActionUrl(destination, actionContext)?.takeIf {
                    !inTable || it is ConversationActionBlock.Unavailable
                }
        },
        standaloneParagraphAction = ::classifyStandaloneConversationAction,
        resolveRootQuery = resolvePlanQuery,
        resolveInlineImage = BaseConversationParseHooks.resolveInlineImage,
        optionsFence = optionsFence,
        inlineMediaLinks = inlineMediaLinks,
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

// The transcript also uses the assistant role for run.completed messages.
internal fun ConversationActionContext.forReply(
    message: HistoryMessage,
): ConversationActionContext =
    if (gmailTriggersEnabled && (!message.isOutputReply() || message.sourceSeqId == null))
        copy(gmailTriggersEnabled = false)
    else this

private fun String.hasGmailRequest() = "#gmail-trigger?" in this || "#gmail-attachment?" in this

private class GmailActionLink(
    val source: String,
    private val action: ConversationActionBlock.External,
) {
    private val offset = source.indexOf(action.originalUrl)

    fun match(destination: String, node: Node): ConversationActionBlock.External? {
        if (destination != action.originalUrl) return null
        // CommonMark lets a quote or list continue on a line without its marker.
        val paragraph = node.parent as? Paragraph ?: return null
        val document = paragraph.parent as? Document ?: return null
        // A decoded link elsewhere must not promote a literal example in a code block.
        val span = node.sourceSpans.singleOrNull() ?: return null
        if (offset !in span.inputIndex until span.inputIndex + span.length) return null
        // CommonMark decodes escapes and character references in Markdown destinations.
        var duplicate = false
        document.accept(
            object : AbstractVisitor() {
                override fun visit(link: Link) {
                    if (link !== node && link.destination.hasGmailRequest()) duplicate = true
                }
            },
        )
        return action.takeUnless { duplicate }
    }
}

// Eligibility is per assistant event, even if Markdown splits it into several blocks.
private fun gmailAction(
    blocks: List<HistoryBlock>,
    context: ConversationActionContext,
    messageId: String,
): GmailActionLink? {
    val source =
        blocks.singleOrNull { it.kind == HistoryBlockKind.Text && it.text.hasGmailRequest() }?.text
            ?: return null
    if ("#gmail-trigger?" in source) {
        if (
            !context.gmailTriggersEnabled ||
                "#gmail-attachment?" in source ||
                source.indexOf("#gmail-trigger?") != source.lastIndexOf("#gmail-trigger?")
        )
            return null
        return GmailTriggerRequest.parse(context.threadId, messageId, source)?.let {
            GmailActionLink(source, ConversationActionBlock.GmailTrigger(it))
        }
    }
    if (!context.gmailAttachmentsEnabled) return null
    return GmailAttachmentRequest.parse(context.threadId, messageId, source)?.let {
        GmailActionLink(source, ConversationActionBlock.GmailAttachment(it.sourceUrl, it))
    }
}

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
    readOnlyHtmlPreview: Boolean = false,
    inlineMediaLinks: Boolean = false,
) {
    private val gmailAction =
        if (
            actionContext != null &&
                (actionContext.gmailAttachmentsEnabled || actionContext.gmailTriggersEnabled) &&
                messageId != null &&
                !requireUrlTerminator &&
                readOnlyOptions == null
        ) {
            gmailAction(blocks, actionContext, messageId)
        } else null
    val parsed = blocks.mapIndexed { index, block ->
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
                        actionContext, // A shared snapshot already supplies the original
                        // message/block key.
                        if (readOnlyOptions != null && messageId?.contains('/') == true) messageId
                        else messageId?.let { "$it/$index" },
                        readOnlyOptions,
                        optionsPreviewHooks = SharePreviewHooks,
                        gmailAction = gmailAction?.takeIf { it.source == block.text },
                        inlineMediaLinks = inlineMediaLinks,
                    ),
                readOnlyImageLabel = readOnlyImageLabel,
                timeFormat = timeFormat,
                htmlPreview = readOnlyHtmlPreview || actionContext?.htmlPreviewEnabled == true,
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
        proseStartInset: Dp = 0.dp,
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
                RestoreMarkdownFocus(blocks, messageId, artifacts, links, code, restoreLinkReply)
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
                Modifier,
                hit.takeIf { findImage == null },
                highlight,
                renderedLinks,
                compactReply,
                findImage,
                code = code,
                parentHighlighted = whole?.target?.highlighted == true,
                proseStartInset = proseStartInset,
                wholeHighlight = whole,
            )
        }
}

internal val LocalReplyMarkdownCache = staticCompositionLocalOf<ReplyMarkdownCache?> { null }

@Composable
internal fun rememberReplyMarkdownCache(history: ConversationHistoryModel?): ReplyMarkdownCache? {
    if (history == null) return null
    val cache =
        remember(history) {
            ReplyMarkdownCache(isThreadUnavailable = { it in history.unavailableThreads.value })
        }
    DisposableEffect(history, cache) { onDispose { cache.clear() } }
    LaunchedEffect(history, cache) {
        history.unavailableThreads.collect { unavailable ->
            if (unavailable.isNotEmpty()) cache.evictThreads(unavailable)
        }
    }
    return cache
}

private const val DefaultReplyMarkdownCacheEntries = 128
private const val DefaultReplyMarkdownCacheChars = 512 * 1024

@Stable
internal class ReplyMarkdownCache(
    private val maxEntries: Int = DefaultReplyMarkdownCacheEntries,
    private val maxSourceChars: Int = DefaultReplyMarkdownCacheChars,
    private val isThreadUnavailable: (String) -> Boolean = { false },
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxSourceChars > 0) { "maxSourceChars must be positive" }
    }

    internal data class Key(
        val messageId: String,
        val blocks: List<HistoryBlock>,
        val earlier: List<HistoryMessage>,
        val requireUrlTerminator: Boolean,
        val actionContext: ConversationActionContext?,
        val readOnlyImageLabel: String?,
        val timeFormat: MarkdownTimeFormat?,
        val readOnlyOptions: OptionsText?,
        val artifactCards: Boolean,
        val inlineImages: Boolean,
        val interactiveLinks: Boolean,
        val showCode: Boolean,
        val readOnlyHtmlPreview: Boolean,
        val inlineMediaLinks: Boolean = false,
    ) {
        internal val threadId: String?
            get() =
                actionContext?.threadId?.takeIf { it.isNotBlank() }
                    ?: readOnlyOptions?.threadId?.takeIf { it.isNotBlank() }
    }

    private class Entry(val layout: ReplyMarkdown, val sourceChars: Long, val threadId: String?)

    private val lock = Any()
    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var totalSourceChars = 0L

    fun get(key: Key, threadId: String? = key.threadId): ReplyMarkdown? {
        val ownerThreadId = threadId?.takeIf { it.isNotBlank() }
        if (!isCacheable(key, ownerThreadId)) return null
        return synchronized(lock) { entries[key]?.layout }
    }

    fun put(key: Key, layout: ReplyMarkdown, threadId: String? = key.threadId) {
        val ownerThreadId = threadId?.takeIf { it.isNotBlank() }
        if (!isCacheable(key, ownerThreadId)) return
        val sourceChars = key.estimatedSourceChars()
        if (sourceChars > maxSourceChars.toLong()) return
        synchronized(lock) {
            if (ownerThreadId != null && isThreadUnavailable(ownerThreadId)) return
            entries.put(key, Entry(layout, sourceChars, ownerThreadId))?.let { previous ->
                totalSourceChars -= previous.sourceChars
            }
            totalSourceChars += sourceChars
            val iterator = entries.entries.iterator()
            while (
                iterator.hasNext() &&
                    (entries.size > maxEntries || totalSourceChars > maxSourceChars.toLong())
            ) {
                val eldest = iterator.next()
                totalSourceChars -= eldest.value.sourceChars
                iterator.remove()
            }
        }
    }

    fun evictThreads(threadIds: Set<String>) {
        if (threadIds.isEmpty()) return
        synchronized(lock) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (entry.threadId == null || entry.threadId in threadIds) {
                    totalSourceChars -= entry.sourceChars
                    iterator.remove()
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            totalSourceChars = 0L
        }
    }

    private fun isCacheable(key: Key, threadId: String?): Boolean =
        !key.requireUrlTerminator &&
            (!key.artifactCards || key.earlier.none { it.streaming }) &&
            (threadId == null || !isThreadUnavailable(threadId))
}

private fun ReplyMarkdownCache.Key.estimatedSourceChars(): Long {
    var total = 0L
    for (block in blocks) {
        if (block.kind == HistoryBlockKind.Text) total += block.text.length
    }
    if (artifactCards) {
        for (message in earlier) {
            for (block in message.blocks) {
                if (block.kind == HistoryBlockKind.Text) total += block.text.length
            }
        }
    }
    return total
}

private class EarlierReplyArtifactsMemo {
    @Volatile private var last: Pair<List<HistoryMessage>, List<ReplyArtifact>>? = null

    fun artifactsFor(earlier: List<HistoryMessage>): List<ReplyArtifact> {
        val cached = last
        if (cached != null && cached.first == earlier) return cached.second
        return earlierReplyArtifacts(earlier).also { last = earlier to it }
    }
}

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
    readOnlyHtmlPreview: Boolean = false,
): Pair<ReplyMarkdown, Boolean> {
    val cache = LocalReplyMarkdownCache.current
    val artifactCards = artifacts != null
    val inlineImages = artifacts?.images != null
    val effectiveEarlier = if (artifactCards) earlier else emptyList()
    val cacheThreadId =
        actionContext?.threadId?.takeIf { it.isNotBlank() }
            ?: readOnlyOptions?.threadId?.takeIf { it.isNotBlank() }
            ?: artifacts?.threadId?.takeIf { it.isNotBlank() }
    val timeFormat =
        if (blocks.any { it.kind == HistoryBlockKind.Text && it.text.mayContainMarkdownTime() })
            LocalMarkdownTimeFormat.current ?: rememberMarkdownTimeFormat()
        else null
    val cacheKey =
        ReplyMarkdownCache.Key(
            messageId = messageId,
            blocks = blocks,
            earlier = effectiveEarlier,
            requireUrlTerminator = requireUrlTerminator,
            actionContext = actionContext,
            readOnlyImageLabel = readOnlyImageLabel,
            timeFormat = timeFormat,
            readOnlyOptions = readOnlyOptions,
            artifactCards = artifactCards,
            inlineImages = inlineImages,
            interactiveLinks = interactiveLinks,
            showCode = showCode,
            readOnlyHtmlPreview = readOnlyHtmlPreview,
            inlineMediaLinks = artifacts?.mediaGalleryEnabled == true && interactiveLinks,
        )
    return key(
        cache,
        messageId,
        artifactCards,
        inlineImages,
        cacheKey.inlineMediaLinks,
        interactiveLinks,
        showCode,
        readOnlyImageLabel,
        readOnlyHtmlPreview,
    ) {
        val earlierMemo = remember { EarlierReplyArtifactsMemo() }
        rememberCurrentMarkdownLayout(
            cacheKey,
            beforeParsedLayout,
            lookup =
                if (cache != null) {
                    { input -> cache.get(input, cacheThreadId) }
                } else null,
            store =
                if (cache != null) {
                    { input, layout -> cache.put(input, layout, cacheThreadId) }
                } else null,
        ) { input ->
            val cards =
                if (input.artifactCards && input.earlier.isNotEmpty()) {
                    earlierMemo.artifactsFor(input.earlier)
                } else emptyList()
            ReplyMarkdown(
                input.blocks,
                input.interactiveLinks,
                cards,
                input.requireUrlTerminator,
                input.actionContext,
                input.timeFormat,
                artifactCards = input.artifactCards,
                inlineImages = input.inlineImages,
                showCode = input.showCode,
                readOnlyImageLabel = input.readOnlyImageLabel,
                messageId = input.messageId,
                readOnlyOptions = input.readOnlyOptions,
                readOnlyHtmlPreview = input.readOnlyHtmlPreview,
                inlineMediaLinks = input.inlineMediaLinks,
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
    readOnlyHtmlPreview: Boolean = false,
    proseStartInset: Dp = 0.dp,
) {
    val readOnlyImageLabel = if (readOnlyLabels) artifactImageLabel() else null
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
            readOnlyHtmlPreview,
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
        proseStartInset,
    )
}

@Composable
internal fun RestoreMarkdownFocus(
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
                    key == linkRestore &&
                        (action.payload as? ConversationActionBlock.External)?.usesLinkFocus == true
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
internal fun HistoryMarkdownBlocks(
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
    proseStartInset: Dp = 0.dp,
    wholeHighlight: ConversationFindHighlight? = null,
) {
    val embeds =
        conversationMarkdownEmbeds(
            blocks,
            compactReply,
            artifacts,
            focusPrefix,
            artifactTurnKey,
            links,
            highlight,
            findImage,
        ) { insert, actionFocusPrefix, inlineText ->
            ConversationMarkdownActionCard(
                insert = insert,
                messageBlock = focusPrefix,
                focusPrefix = actionFocusPrefix,
                links = links,
                inlineText = inlineText,
            )
        }
    val highlights =
        if (hit == null) NoOpMarkdownHighlightSlots
        else
            remember(hit, highlight) {
                MarkdownHighlightSlots(
                    isHighlighted = { path ->
                        path == hit && highlight?.target?.highlighted == true
                    },
                    applyModifier = { base, path, padding ->
                        base.conversationFindHighlight(highlight.takeIf { path == hit }, padding)
                    },
                )
            }
    val wholeHighlightPadding =
        if (
            wholeHighlight != null &&
                proseStartInset > 0.dp &&
                !blocks.hasTopLevelFramedSurface(embeds, compactReply)
        ) {
            PaddingValues(start = proseStartInset)
        } else null
    MarkdownBlocks(
        blocks = blocks,
        style = style,
        focusPrefix = focusPrefix,
        modifier = modifier.conversationFindHighlight(wholeHighlight, wholeHighlightPadding),
        embeds = embeds,
        highlights = highlights,
        links = links,
        compactReply = compactReply,
        code = code,
        parentHighlighted = parentHighlighted,
        htmlBlockScope = htmlBlockScope,
        proseStartInset = proseStartInset,
    )
}

@Composable
private fun ConversationMarkdownActionCard(
    insert: MarkdownInsert.Action,
    messageBlock: String,
    focusPrefix: String,
    links: ConversationLinkActions?,
    inlineText: @Composable () -> Unit,
) {
    when (val action = insert.payload as ConversationActionBlock) {
        is ConversationActionBlock.Unavailable ->
            ConversationUnavailableActionCard(
                Modifier.conversationFrame(),
                retiredRemoteAccess = action.retiredRemoteAccess,
            )
        is ConversationActionBlock.External ->
            ExternalConversationCard(
                action,
                messageBlock,
                "$focusPrefix/${insert.start}",
                links,
                Modifier.conversationFrame(),
                inlineText,
            )
        is ConversationActionBlock.WorkspaceAction ->
            when (val request = action.request) {
                is ConversationWorkspaceRequest.Reset ->
                    CodexResetCard(request, Modifier.conversationFrame())
            }
        is ConversationActionBlock.Elicitation ->
            ElicitationActionCard(action.request, Modifier.conversationFrame())
        is ConversationActionBlock.Options ->
            OptionsActionCard(
                action.request,
                links = links,
                modifier = Modifier.conversationFrame(),
            )
    }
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

internal data class ReplyArtifactGroup(
    val cards: List<ReplyArtifact> = emptyList(),
    val followsCard: Boolean = false,
)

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
    return ReplyArtifactGroup(filterNot { it.identity in latestIdentities }, endsWithCard)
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
        replyCopyHooks(imageLabel, authorizedImages),
        timeFormat,
        conversationParseHooks(null, messageKey, optionsText),
        streaming = streaming,
        htmlPreview = htmlPreviewEnabled,
    )
}
