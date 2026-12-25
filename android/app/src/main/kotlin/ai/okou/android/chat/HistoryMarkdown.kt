package ai.okou.android.chat

import ai.okou.android.core.media.R as MediaR
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.BlockQuote
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock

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

private fun baseParseHooks(artifactParser: ConversationArtifactParser?): MarkdownParseHooks =
    if (artifactParser == null) {
        MarkdownParseHooks()
    } else {
        MarkdownParseHooks(
            parseArtifact = artifactParser::parseArtifact,
            resolveInlineImage = artifactParser::resolveInlineImage,
        )
    }

private fun conversationParseHooks(
    actionContext: ConversationActionContext?,
    messageKey: String? = null,
    optionsText: OptionsText? = null,
    optionsPreviewHooks: MarkdownParseHooks? = null,
    artifactParser: ConversationArtifactParser? = null,
    externalActions: ConversationExternalActions? = null,
    replyExternalAction: ConversationReplyExternalAction? = null,
    blockText: String? = null,
    inlineMediaLinks: Boolean = false,
): MarkdownParseHooks {
    val base = baseParseHooks(artifactParser)
    if (actionContext == null && optionsText == null && !inlineMediaLinks) return base
    val threadId = optionsText?.threadId ?: actionContext?.takeIf { it.chatFormsEnabled }?.threadId
    val optionsFence: ((String, Int) -> MarkdownContent?)? =
        if (threadId != null && messageKey != null) {
            { json, index ->
                parseOptionsFence(json, threadId, messageKey, index)?.let { request ->
                    optionsText?.content(request, optionsPreviewHooks) ?: request.cardContent(json)
                }
            }
        } else null
    if (actionContext == null) {
        return MarkdownParseHooks(
            parseArtifact = base.parseArtifact,
            resolveInlineImage = base.resolveInlineImage,
            optionsFence = optionsFence,
            inlineMediaLinks = inlineMediaLinks,
        )
    }
    return MarkdownParseHooks(
        parseArtifact = base.parseArtifact,
        classifyAction = { destination, inTable, link ->
            val matched =
                blockText?.let { replyExternalAction?.match(it, destination, link) }
                    ?: classifyBuiltInConversationActionUrl(destination, actionContext)
                    ?: externalActions?.classifyUrl(destination, actionContext)
            matched?.takeIf { !inTable || it is ConversationActionBlock.Unavailable }
        },
        standaloneParagraphAction =
            externalActions?.let { actions ->
                { destination -> actions.classifyStandaloneUrl(destination) }
            },
        resolveRootQuery = externalActions?.resolveRootQuery,
        resolveInlineImage = base.resolveInlineImage,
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
    artifactParser: ConversationArtifactParser? = null,
    externalActions: ConversationExternalActions? = null,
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
            artifactParser = artifactParser,
            externalActions = externalActions,
            isOutputReply = isOutputReply(),
            hasSourceSeqId = sourceSeqId != null,
        )
        .hasOptionsCard()
}

internal fun imageFocusKey(messageBlock: String, path: String, source: String?): String =
    "image/$messageBlock/$path/${source.hashCode()}"

internal fun MarkdownInsert.Card.toConversationReplyArtifact(
    parser: ConversationArtifactParser?,
): ConversationReplyArtifact =
    ConversationReplyArtifact(
        link = link,
        title = title,
        identity = parser?.parseArtifact(link)?.identityKey ?: link,
    )

internal fun MarkdownInsert.viewerFocusKey(
    messageBlock: String,
    path: String,
    parser: ConversationArtifactParser? = null,
): String =
    when (this) {
        is MarkdownInsert.Card ->
            inlineKey
                ?: "image/$messageBlock/$path/card/${toConversationReplyArtifact(parser).focusId}"
        is MarkdownInsert.Image -> imageFocusKey(messageBlock, "$path/$ordinal", source)
        is MarkdownInsert.Action ->
            imageFocusKey(
                messageBlock,
                "$path/action/$start",
                (payload as ConversationActionBlock).originalUrl,
            )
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

// Keep the body, trailing cards and preview candidates on the same displayed revision.
internal class ReplyMarkdown(
    val blocks: List<HistoryBlock>,
    interactiveLinks: Boolean,
    earlier: List<ConversationReplyArtifact> = emptyList(),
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
    artifactParser: ConversationArtifactParser? = null,
    externalActions: ConversationExternalActions? = null,
    isOutputReply: Boolean = true,
    hasSourceSeqId: Boolean = true,
) {
    private val replyExternalAction =
        if (
            actionContext != null &&
                externalActions != null &&
                messageId != null &&
                !requireUrlTerminator &&
                readOnlyOptions == null
        ) {
            externalActions.prepareReply(
                blocks = blocks,
                context = actionContext,
                messageId = messageId,
                isOutputReply = isOutputReply,
                hasSourceSeqId = hasSourceSeqId,
            )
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
                        actionContext = actionContext,
                        // A shared snapshot already supplies the original message/block key.
                        messageKey =
                            if (readOnlyOptions != null && messageId?.contains('/') == true) {
                                messageId
                            } else messageId?.let { "$it/$index" },
                        optionsText = readOnlyOptions,
                        optionsPreviewHooks = SharePreviewHooks,
                        artifactParser = artifactParser,
                        externalActions = externalActions,
                        replyExternalAction = replyExternalAction,
                        blockText = block.text,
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
        else earlier.afterLatestReply(parsed, artifactParser)

    fun hasOptionsCard(): Boolean = parsed.any { markdown ->
        markdown.hasAction { it.payload is ConversationActionBlock.Options }
    }

    @Composable
    fun Content(
        index: Int,
        layoutCurrent: Boolean,
        style: TextStyle,
        artifacts: ConversationArtifactPresentation?,
        messageId: String,
        artifactTurnKey: String,
        highlight: ConversationFindHighlight?,
        links: ConversationLinkActions?,
        compactReply: Boolean,
        code: ConversationCodeBody?,
        restoreLinkReply: (() -> Unit)?,
        proseStartInset: Dp = 0.dp,
        externalActions: ConversationExternalActions? = null,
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
            val renderedArtifacts = if (layoutCurrent) artifacts else artifacts?.withoutRestoreKey()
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
                externalActions = externalActions,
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
        val artifactParserKey: Any? = null,
        val externalActionsKey: Any? = null,
        val isOutputReply: Boolean = true,
        val hasSourceSeqId: Boolean = true,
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
    private data class Snapshot(
        val earlier: List<HistoryMessage>,
        val parserKey: Any?,
        val cards: List<ConversationReplyArtifact>,
    )

    @Volatile private var last: Snapshot? = null

    fun artifactsFor(
        earlier: List<HistoryMessage>,
        parser: ConversationArtifactParser?,
    ): List<ConversationReplyArtifact> {
        val parserKey = parser?.cacheKey
        val cached = last
        if (cached != null && cached.earlier == earlier && cached.parserKey == parserKey) {
            return cached.cards
        }
        return earlierReplyArtifacts(earlier, parser).also {
            last = Snapshot(earlier, parserKey, it)
        }
    }
}

/** Lay out the first visible reply with formatting and keep it while the next chunk is parsed. */
@Composable
internal fun rememberReplyMarkdown(
    messageId: String,
    blocks: List<HistoryBlock>,
    earlier: List<HistoryMessage>,
    artifacts: ConversationArtifactPresentation?,
    interactiveLinks: Boolean,
    showCode: Boolean,
    requireUrlTerminator: Boolean,
    actionContext: ConversationActionContext?,
    beforeParsedLayout: (() -> Unit)?,
    readOnlyImageLabel: String? = null,
    readOnlyOptions: OptionsText? = null,
    readOnlyHtmlPreview: Boolean = false,
    externalActions: ConversationExternalActions? = null,
    isOutputReply: Boolean = true,
    hasSourceSeqId: Boolean = true,
    artifactParser: ConversationArtifactParser? = artifacts?.parser,
): Pair<ReplyMarkdown, Boolean> {
    val cache = LocalReplyMarkdownCache.current
    val artifactCards = artifacts != null
    val inlineImages = artifacts?.hasInlineImages == true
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
            artifactParserKey = artifactParser?.cacheKey,
            externalActionsKey = externalActions?.cacheKey,
            isOutputReply = isOutputReply,
            hasSourceSeqId = hasSourceSeqId,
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
                    earlierMemo.artifactsFor(input.earlier, artifactParser)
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
                artifactParser = artifactParser,
                externalActions = externalActions,
                isOutputReply = input.isOutputReply,
                hasSourceSeqId = input.hasSourceSeqId,
            )
        }
    }
}

@Composable
internal fun HistoryMarkdown(
    source: String,
    style: TextStyle,
    artifacts: ConversationArtifactPresentation?,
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
    externalActions: ConversationExternalActions? = null,
    artifactParser: ConversationArtifactParser? = artifacts?.parser,
) {
    val readOnlyImageLabel =
        if (readOnlyLabels) stringResource(MediaR.string.artifact_image) else null
    val (layout, current) =
        rememberReplyMarkdown(
            messageId = messageId,
            blocks = listOf(HistoryBlock(HistoryBlockKind.Text, source)),
            earlier = emptyList(),
            artifacts = artifacts,
            interactiveLinks = links != null,
            showCode = code != null,
            requireUrlTerminator = requireUrlTerminator,
            actionContext = actionContext,
            beforeParsedLayout = beforeParsedLayout,
            readOnlyImageLabel = readOnlyImageLabel,
            readOnlyOptions = readOnlyOptions,
            readOnlyHtmlPreview = readOnlyHtmlPreview,
            externalActions = externalActions,
            artifactParser = artifactParser,
        )
    layout.Content(
        index = 0,
        layoutCurrent = current,
        style = style,
        artifacts = artifacts,
        messageId = messageId,
        artifactTurnKey = artifactTurnKey,
        highlight = highlight,
        links = links,
        compactReply = compactReply,
        code = code,
        restoreLinkReply = restoreLinkReply,
        proseStartInset = proseStartInset,
        externalActions = externalActions,
    )
}

@Composable
internal fun RestoreMarkdownFocus(
    blocks: List<MarkdownBlock>,
    messageId: String,
    artifacts: ConversationArtifactPresentation?,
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
                        artifacts?.canOpenPreview == true
                } else {
                    blocks.galleryInserts().any { (path, insert) ->
                        insert.viewerFocusKey(messageId, path, artifacts?.parser) == restore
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
    artifacts: ConversationArtifactPresentation?,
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
    externalActions: ConversationExternalActions? = null,
) {
    val imageLabel = stringResource(MediaR.string.artifact_image)
    val currentExternalActions by rememberUpdatedState(externalActions)
    val renderAction: MarkdownActionSlot =
        remember(focusPrefix, links) {
            { insert, actionFocusPrefix, inlineText ->
                ConversationMarkdownActionCard(
                    insert = insert,
                    messageBlock = focusPrefix,
                    focusPrefix = actionFocusPrefix,
                    links = links,
                    externalActions = currentExternalActions,
                    inlineText = inlineText,
                )
            }
        }
    val embeds =
        if (artifacts != null) {
            artifacts.rememberMarkdownEmbeds(
                blocks = blocks,
                compactReply = compactReply,
                focusPrefix = focusPrefix,
                artifactTurnKey = artifactTurnKey,
                links = links,
                highlight = highlight,
                findImage = findImage,
                renderAction = renderAction,
            )
        } else {
            remember(renderAction, imageLabel) {
                MarkdownEmbedSlots(
                    renderAction = renderAction,
                    copyTable = { source, path ->
                        val document =
                            if (mayContainUrlCandidate(source.text)) {
                                parseConversationMarkdownWithLinks(source.text)
                            } else {
                                parseCodeMarkdownDocument(source.text)
                            }
                        (document.markdownBlockAt(path) as? TableBlock)?.markdownForCopy(
                            MarkdownCopyHooks(imageLabel),
                            source.timeFormat,
                            MarkdownParseHooks(),
                        )
                    },
                )
            }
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
    externalActions: ConversationExternalActions?,
    inlineText: @Composable () -> Unit,
) {
    when (val action = insert.payload as ConversationActionBlock) {
        is ConversationActionBlock.Unavailable ->
            ConversationUnavailableActionCard(
                Modifier.conversationFrame(),
                retiredRemoteAccess = action.retiredRemoteAccess,
            )
        is ConversationActionBlock.External ->
            if (externalActions != null) {
                externalActions.Card(
                    action = action,
                    messageBlock = messageBlock,
                    focusPrefix = "$focusPrefix/${insert.start}",
                    links = links,
                    modifier = Modifier.conversationFrame(),
                    inlineText = inlineText,
                )
            } else {
                inlineText()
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
    artifactParser: ConversationArtifactParser? = null,
    externalActions: ConversationExternalActions? = null,
): List<MarkdownFindPassage> =
    markdownBlocks(
            source,
            artifactCards = artifactCards,
            interactiveLinks = true,
            inlineImages = artifactCards,
            requireUrlTerminator = requireUrlTerminator,
            parseHooks =
                conversationParseHooks(
                    actionContext = actionContext,
                    messageKey = messageKey,
                    optionsText = optionsText,
                    artifactParser = artifactParser,
                    externalActions = externalActions,
                ),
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
    val cards: List<ConversationReplyArtifact> = emptyList(),
    val followsCard: Boolean = false,
)

/** Keep earlier results available when their reply text is collapsed. */
internal fun earlierReplyArtifacts(
    earlier: List<HistoryMessage>,
    parser: ConversationArtifactParser? = null,
): List<ConversationReplyArtifact> {
    if (parser == null) return emptyList()
    val hooks = baseParseHooks(parser)
    return earlier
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
                        parseHooks = hooks,
                    )
            }
        }
        .flatMap { it.cardInserts() }
        .map { it.toConversationReplyArtifact(parser) }
        .distinctBy { it.identity }
        .toList()
}

private fun List<ConversationReplyArtifact>.afterLatestReply(
    blocks: List<List<MarkdownBlock>>,
    parser: ConversationArtifactParser?,
): ReplyArtifactGroup {
    if (isEmpty()) return ReplyArtifactGroup()
    val latestIdentities = mutableSetOf<String>()
    var endsWithCard = false
    for (markdown in blocks) {
        markdown
            .asSequence()
            .flatMap { it.cardInserts() }
            .mapTo(latestIdentities) { it.toConversationReplyArtifact(parser).identity }
        markdown.indexedImages().forEach { (_, image) ->
            image.source?.let { source ->
                latestIdentities.add(source)
                parser?.replyArtifactIdentity(source)?.let(latestIdentities::add)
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
    artifacts: ConversationArtifactPresentation? = null,
    artifactParser: ConversationArtifactParser? = artifacts?.parser,
    copyHooks: MarkdownCopyHooks =
        artifacts?.copyHooks(imageLabel, authorizedImages)
            ?: MarkdownCopyHooks(imageLabel, authorizedImages),
): String {
    val document =
        if (mayContainUrlCandidate(source)) parseConversationMarkdownWithLinks(source)
        else parseHistoryMarkdownDocument(source)
    return document.markdownForCopy(
        copyHooks,
        timeFormat,
        conversationParseHooks(
            actionContext = null,
            messageKey = messageKey,
            optionsText = optionsText,
            artifactParser = artifactParser,
        ),
        streaming = streaming,
        htmlPreview = htmlPreviewEnabled,
    )
}
