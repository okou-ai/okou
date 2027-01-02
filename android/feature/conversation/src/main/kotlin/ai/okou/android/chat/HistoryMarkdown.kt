package ai.okou.android.chat

import ai.okou.android.core.media.R as MediaR
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.BlockQuote
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock

private val SharePreviewHooks = MarkdownParseHooks(linkLabelsOnly = true)

data class OptionsText(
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
        classifyAction = { destination, inTable, _ ->
            val matched =
                PlatformUrlCandidate(destination).classifyAction(actionContext, externalActions)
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

private fun HistoryMessage.mayHaveOptions(): Boolean = blocks.any { block ->
    if (block.kind != HistoryBlockKind.Text) return@any false
    val text = block.text
    // CommonMark can decode a numeric entity in either the path or the fence info.
    "&#" in text ||
        ("options" in text && ('/' in text || '&' in text || "```" in text || "~~~" in text))
}

fun imageFocusKey(messageBlock: String, path: String, source: String?): String =
    "image/$messageBlock/$path/${source.hashCode()}"

/** The card payload supplied by [ConversationArtifactParser]. */
val MarkdownInsert.Card.artifact: ReplyArtifact
    get() = payload as ReplyArtifact

fun MarkdownInsert.viewerFocusKey(
    messageBlock: String,
    path: String,
): String =
    when (this) {
        is MarkdownInsert.Card -> inlineKey ?: "image/$messageBlock/$path/card/${artifact.focusId}"
        is MarkdownInsert.Image -> imageFocusKey(messageBlock, "$path/$ordinal", source)
        is MarkdownInsert.Action ->
            imageFocusKey(
                messageBlock,
                "$path/action/$start",
                (payload as ConversationActionBlock).originalUrl,
            )
    }

fun imageFocusReply(focusKey: String?): String? =
    focusKey?.takeIf { it.startsWith("image/") }?.substringAfter('/')?.substringBefore('/')

fun artifactCardFocusTurn(focusKey: String?): String? =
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
class ReplyMarkdown(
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
    artifactParser: ConversationArtifactParser? = null,
    externalActions: ConversationExternalActions? = null,
) {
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
                        inlineMediaLinks = inlineImages && interactiveLinks,
                    ),
                readOnlyImageLabel = readOnlyImageLabel,
                timeFormat = timeFormat,
                htmlPreview = readOnlyHtmlPreview || actionContext != null,
                foldSections = readOnlyImageLabel == null,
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
        measureFromEnd: (() -> MarkdownDemand)? = null,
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
                style,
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
                measureFromEnd = measureFromEnd,
            )
        }
}

val LocalReplyMarkdownCache = staticCompositionLocalOf<ReplyMarkdownCache?> { null }

@Composable
fun rememberReplyMarkdownCache(history: ConversationHistoryModel?): ReplyMarkdownCache? {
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
// For a fresh medium reply, waiting for another frame costs more than parsing it inline.
private const val LargeReplyChars = 16 * 1024L

@Stable
class ReplyMarkdownCache(
    private val maxEntries: Int = DefaultReplyMarkdownCacheEntries,
    private val maxSourceChars: Int = DefaultReplyMarkdownCacheChars,
    private val isThreadUnavailable: (String) -> Boolean = { false },
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxSourceChars > 0) { "maxSourceChars must be positive" }
    }

    data class Key(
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
        val artifactParserKey: Any? = null,
        val externalActionsKey: Any? = null,
    ) {
        val threadId: String?
            get() =
                actionContext?.threadId?.takeIf { it.isNotBlank() }
                    ?: readOnlyOptions?.threadId?.takeIf { it.isNotBlank() }
    }

    private class Entry(val layout: ReplyMarkdown, val sourceChars: Long, val threadId: String?)

    private val lock = Any()
    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var totalSourceChars = 0L

    // Main owns active parses. A registered opening can outlive both the worker and its LRU entry.
    // Remove a task when the worker has stopped and the last opening has mounted or left.
    private val active = mutableMapOf<Key, Load>()

    private class Load(initial: ReplyMarkdown? = null) {
        var layout by mutableStateOf(initial)
        var pending by mutableStateOf<CompletableDeferred<ReplyMarkdown?>?>(null)
        var openings = 0
        var retired by mutableStateOf(false)
            private set

        fun retire() {
            retired = true
            layout = null
        }
    }

    private fun opening(input: Key, alongside: Key? = null): OpeningBody? {
        val chars = retainedChars(input) ?: return null
        // The combined budget limits starting new work, never sharing an existing parse.
        val answerChars = alongside?.let { retainedChars(it) }
        val prepare =
            chars >= LargeReplyChars &&
                (answerChars == null || maxEntries > 1 && chars + answerChars <= maxSourceChars)
        return OpeningBody(input, prepare)
    }

    internal fun openingReply(
        entry: ConversationMessage,
        rendering: ReplyRendering,
        linkedStep: HistoryMessage?,
        visible: ConversationMessage?,
    ): OpeningReply {
        val answer = rendering.key(entry)
        val bodies = mutableListOf<OpeningBody>()
        if (visible == null || rendering.key(visible) != answer) opening(answer)?.let(bodies::add)
        // A jump waits for its target before the disclosure even mounts. Hold the other
        // steps now so finishing the target cannot evict them in the meantime.
        if (linkedStep != null) {
            for (step in entry.work) {
                val input = rendering.key(entry, step)
                if (step.id == linkedStep.id) opening(input, alongside = answer)?.let(bodies::add)
                else bodies += OpeningBody(input, prepare = false)
            }
        }
        return OpeningReply(bodies)
    }

    // If any step must wait, reserve the whole group before an Options load can displace a hit.
    // A later load can also join an empty slot. Expansion itself starts no background work.
    internal fun openingWork(entry: ConversationMessage, rendering: ReplyRendering): OpeningReply {
        if (active.isEmpty()) return OpeningReply.Immediate
        val inputs = entry.work.map { rendering.key(entry, it) }
        if (inputs.none { active[it]?.pending != null }) return OpeningReply.Immediate
        return OpeningReply(inputs.map { OpeningBody(it, prepare = false) })
    }

    internal fun firstLayout(key: Key, threadId: String?): ReplyMarkdown? =
        active[key]?.layout?.takeIf { canRead(threadId) } ?: get(key, threadId)

    internal inner class OpeningBody(val input: Key, private val prepare: Boolean) {
        // Composition can read a hit immediately. Only a committed opening registers interest.
        private var task by mutableStateOf(active[input] ?: Load(get(input)))

        val layout
            get() = task.layout?.takeIf { canRead(input.threadId) }

        val waiting
            get() = !task.retired && task.layout == null && (prepare || task.pending != null)

        fun retain() {
            task = active.getOrPut(input) { task }
            task.openings++
        }

        fun release() {
            task.openings--
            if (task.openings == 0 && task.pending == null) active.remove(input, task)
        }

        @Composable
        fun ParseEffect(rendering: ReplyRendering) {
            if (prepare && waiting) {
                LaunchedEffect(this@ReplyMarkdownCache, input) {
                    load(input) { input.render(rendering.parser, rendering.actions) }
                }
            }
        }
    }

    private fun retainedChars(key: Key, threadId: String? = key.threadId): Long? {
        if (!isCacheable(key, threadId)) return null
        return key.estimatedSourceChars().takeIf { it <= maxSourceChars }
    }

    internal suspend fun load(
        key: Key,
        threadId: String? = key.threadId,
        parse: () -> ReplyMarkdown,
    ): ReplyMarkdown {
        if (!isCacheable(key, threadId)) return withContext(Dispatchers.Default) { parse() }
        while (true) {
            val task = active[key]
            task?.layout?.let {
                return it
            }
            get(key, threadId)?.let {
                task?.layout = it
                return it
            }
            val other = task?.pending ?: break
            // A completed layout can outlive its LRU entry, or be too large to store at all.
            other.await()?.let {
                return it
            }
        }
        val task = active.getOrPut(key) { Load() }
        val result = CompletableDeferred<ReplyMarkdown?>()
        task.pending = result
        var layout: ReplyMarkdown? = null
        try {
            layout = withContext(Dispatchers.Default) { parse() }
            if (!task.retired) put(key, layout, threadId)
            return layout
        } finally {
            // A missing result lets another reader take over. Eviction retires all waiters.
            task.pending = null
            if (task.retired) {
                result.cancel()
            } else {
                if (task.openings == 0) active.remove(key) else task.layout = layout
                result.complete(layout)
            }
        }
    }

    fun get(key: Key, threadId: String? = key.threadId): ReplyMarkdown? {
        val ownerThreadId = threadId?.takeIf { it.isNotBlank() }
        if (!isCacheable(key, ownerThreadId)) return null
        return synchronized(lock) { entries[key]?.layout }
    }

    fun put(key: Key, layout: ReplyMarkdown, threadId: String? = key.threadId) {
        val ownerThreadId = threadId?.takeIf { it.isNotBlank() }
        val sourceChars = retainedChars(key, ownerThreadId) ?: return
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
        active.entries.removeAll { (key, load) ->
            val remove = key.threadId == null || key.threadId in threadIds
            if (remove) load.retire()
            remove
        }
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
        active.values.forEach { it.retire() }
        active.clear()
        synchronized(lock) {
            entries.clear()
            totalSourceChars = 0L
        }
    }

    private fun isCacheable(key: Key, threadId: String?): Boolean =
        !key.requireUrlTerminator &&
            (!key.artifactCards || key.earlier.none { it.streaming }) &&
            canRead(threadId)

    private fun canRead(threadId: String?): Boolean =
        threadId == null || !isThreadUnavailable(threadId)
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
        val cards: List<ReplyArtifact>,
    )

    @Volatile private var last: Snapshot? = null

    fun artifactsFor(
        earlier: List<HistoryMessage>,
        parser: ConversationArtifactParser?,
    ): List<ReplyArtifact> {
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

private fun ReplyMarkdownCache.Key.render(
    parser: ConversationArtifactParser?,
    actions: ConversationExternalActions?,
    memo: EarlierReplyArtifactsMemo? = null,
): ReplyMarkdown {
    val cards =
        if (earlier.isEmpty()) emptyList()
        else memo?.artifactsFor(earlier, parser) ?: earlierReplyArtifacts(earlier, parser)
    return ReplyMarkdown(
        blocks,
        interactiveLinks,
        cards,
        requireUrlTerminator,
        actionContext,
        timeFormat,
        artifactCards = artifactCards,
        inlineImages = inlineImages,
        showCode = showCode,
        readOnlyImageLabel = readOnlyImageLabel,
        messageId = messageId,
        readOnlyOptions = readOnlyOptions,
        readOnlyHtmlPreview = readOnlyHtmlPreview,
        artifactParser = parser,
        externalActions = actions,
    )
}

internal data class ReplyRendering(
    val context: ConversationActionContext?,
    val interactiveLinks: Boolean,
    val showCode: Boolean,
    val artifactCards: Boolean,
    val inlineImages: Boolean,
    val timeFormat: MarkdownTimeFormat?,
    val parser: ConversationArtifactParser?,
    val actions: ConversationExternalActions?,
) {
    fun key(
        messageId: String,
        blocks: List<HistoryBlock>,
        earlier: List<HistoryMessage>,
        streaming: Boolean,
        readOnlyImageLabel: String? = null,
        readOnlyOptions: OptionsText? = null,
        readOnlyHtmlPreview: Boolean = false,
    ) =
        ReplyMarkdownCache.Key(
            messageId = messageId,
            blocks = blocks,
            earlier = if (artifactCards) earlier else emptyList(),
            requireUrlTerminator = streaming,
            actionContext = context,
            readOnlyImageLabel = readOnlyImageLabel,
            timeFormat = timeFormat?.takeIf { blocks.hasMarkdownTime() },
            readOnlyOptions = readOnlyOptions,
            artifactCards = artifactCards,
            inlineImages = inlineImages,
            interactiveLinks = interactiveLinks,
            showCode = showCode,
            readOnlyHtmlPreview = readOnlyHtmlPreview,
            artifactParserKey = parser?.cacheKey,
            externalActionsKey = actions?.cacheKey,
        )

    fun key(entry: ConversationMessage, body: HistoryMessage = entry.message) =
        key(body.id, body.blocks, entry.earlierFor(body), body.streaming)
}

private fun List<HistoryBlock>.hasMarkdownTime() = any {
    it.kind == HistoryBlockKind.Text && it.text.mayContainMarkdownTime()
}

/** One display holds its layouts until their first committed mount or the display is abandoned. */
internal class OpeningReply(bodies: List<ReplyMarkdownCache.OpeningBody>) {
    private val unmounted = bodies.associateByTo(mutableMapOf()) { it.input.messageId }

    @Composable
    fun RetainEffect() {
        if (unmounted.isEmpty()) return
        DisposableEffect(this) {
            unmounted.values.forEach { it.retain() }
            onDispose { unmounted.values.forEach { it.release() } }
        }
    }

    @Composable
    fun PreparationEffect(rendering: ReplyRendering) {
        RetainEffect()
        unmounted.values.forEach { it.ParseEffect(rendering) }
    }

    val waiting
        get() = unmounted.values.any { it.waiting }

    fun waitingFor(message: HistoryMessage?) = unmounted[message?.id]?.waiting == true

    @Composable
    fun layout(input: ReplyMarkdownCache.Key): ReplyMarkdown? {
        // The answer and a linked step can mount in different frames.
        val body = unmounted[input.messageId] ?: return null
        SideEffect { unmounted.remove(input.messageId)?.release() }
        return if (body.input == input) body.layout else null
    }

    companion object {
        val Immediate = OpeningReply(emptyList())
    }
}

internal val LocalOpeningReply = compositionLocalOf { OpeningReply.Immediate }
internal val LocalReplyRendering = compositionLocalOf<ReplyRendering?> { null }

/** Null delays the first display or a new jump while the current transcript stays visible. */
@Composable
internal fun rememberOpeningReply(
    entry: ConversationMessage?,
    rendering: ReplyRendering,
    linkedStep: HistoryMessage? = null,
    displayed: OpeningReply? = null,
    visible: ConversationMessage? = null,
): OpeningReply? {
    val cache = LocalReplyMarkdownCache.current ?: return OpeningReply.Immediate
    val opening =
        displayed
            ?: remember(cache, entry, rendering, linkedStep, visible) {
                if (entry == null || entry.message.role != HistoryRole.Assistant)
                    OpeningReply.Immediate
                else cache.openingReply(entry, rendering, linkedStep, visible)
            }
    opening.PreparationEffect(rendering)
    // Only the answer and destination gate positioning. The disclosure waits for the group.
    return opening.takeIf {
        displayed != null || !it.waitingFor(entry?.message) && !it.waitingFor(linkedStep)
    }
}

private class OptionsCheck(
    val found: Boolean,
    val missing: List<ReplyMarkdownCache.Key> = emptyList(),
)

// Check every available layout before a miss can evict another candidate from the LRU.
private fun List<ReplyMarkdownCache.Key>.checkReadyOptions(
    cache: ReplyMarkdownCache?,
    rendering: ReplyRendering,
): OptionsCheck {
    val missing = mutableListOf<ReplyMarkdownCache.Key>()
    for (input in this) {
        val reply =
            if (cache == null) input.render(rendering.parser, rendering.actions)
            else cache.get(input)
        if (reply == null) missing += input
        else if (reply.hasOptionsCard()) return OptionsCheck(found = true)
    }
    return OptionsCheck(found = false, missing = missing)
}

/** A pending answer cannot authorize a suggestion that would contradict an Options card. */
@Composable
internal fun rememberHasOptions(
    candidate: ConversationCompletion?,
    rendering: ReplyRendering,
): Boolean? {
    val entry = candidate?.reply ?: return false
    val cache = LocalReplyMarkdownCache.current
    val inputs =
        remember(entry, rendering) {
            buildList {
                // Join the visible answer's parse first if it is still running.
                for (result in entry.results) {
                    if (result.mayHaveOptions()) add(rendering.key(entry, result))
                }
                for (step in entry.work) {
                    if (step.mayHaveOptions()) add(rendering.key(entry, step))
                }
            }
        }
    if (inputs.isEmpty()) return false
    val check = remember(cache, inputs) { inputs.checkReadyOptions(cache, rendering) }
    if (check.missing.isEmpty() || cache == null) return check.found
    var result by remember(check) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(check) {
        // Visible rows can supply more layouts during the first frame.
        withFrameNanos {}
        val visible = check.missing.checkReadyOptions(cache, rendering)
        result =
            visible.found ||
                visible.missing.any { input ->
                    cache
                        .load(input) { input.render(rendering.parser, rendering.actions) }
                        .hasOptionsCard()
                }
    }
    return result
}

/** Lay out the first visible reply with formatting and keep it while the next chunk is parsed. */
@Composable
fun rememberReplyMarkdown(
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
    artifactParser: ConversationArtifactParser? = artifacts?.parser,
): Pair<ReplyMarkdown, Boolean> {
    val cache = LocalReplyMarkdownCache.current
    val cacheThreadId =
        actionContext?.threadId?.takeIf { it.isNotBlank() }
            ?: readOnlyOptions?.threadId?.takeIf { it.isNotBlank() }
            ?: artifacts?.threadId?.takeIf { it.isNotBlank() }
    val timeFormat =
        LocalMarkdownTimeFormat.current
            ?: if (blocks.hasMarkdownTime()) rememberMarkdownTimeFormat() else null
    val input =
        ReplyRendering(
                actionContext,
                interactiveLinks,
                showCode,
                artifacts != null,
                artifacts?.hasInlineImages == true,
                timeFormat,
                artifactParser,
                externalActions,
            )
            .key(
                messageId,
                blocks,
                earlier,
                requireUrlTerminator,
                readOnlyImageLabel,
                readOnlyOptions,
                readOnlyHtmlPreview,
            )
    return key(
        cache,
        cacheThreadId,
        messageId,
        input.artifactCards,
        input.inlineImages,
        interactiveLinks,
        showCode,
        readOnlyImageLabel,
        readOnlyHtmlPreview,
    ) {
        val earlierMemo = remember { EarlierReplyArtifactsMemo() }
        val prepared = LocalOpeningReply.current.layout(input)
        var parsed: ReplyMarkdown? = null
        val layout =
            rememberCurrentMarkdownLayout(
                input,
                beforeParsedLayout,
                initial = { first ->
                    prepared
                        ?: cache?.firstLayout(first, cacheThreadId)
                        ?: first.render(artifactParser, externalActions, earlierMemo).also {
                            parsed = it
                        }
                },
            ) { next ->
                if (cache == null)
                    withContext(Dispatchers.Default) {
                        next.render(artifactParser, externalActions, earlierMemo)
                    }
                else
                    cache.load(next, cacheThreadId) {
                        next.render(artifactParser, externalActions, earlierMemo)
                    }
            }
        // Let every body in this composition read its cache hit before a sibling can evict it.
        parsed?.let { body -> SideEffect { cache?.put(input, body, cacheThreadId) } }
        layout
    }
}

@Composable
fun HistoryMarkdown(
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
fun RestoreMarkdownFocus(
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
fun HistoryMarkdownBlocks(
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
    measureFromEnd: (() -> MarkdownDemand)? = null,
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
    val revealBlock =
        if (highlight?.reveal != null && !highlight.target.positioned)
            (findImage ?: hit)?.substringBefore('/')?.toIntOrNull()
        else null
    val highlights =
        if (hit == null && revealBlock == null) NoOpMarkdownHighlightSlots
        else
            remember(hit, highlight, revealBlock) {
                MarkdownHighlightSlots(
                    revealBlock = revealBlock,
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
        measureFromEnd = measureFromEnd,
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
            ConversationUnavailableActionCard(Modifier.conversationFrame())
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

fun conversationMarkdownFindPassages(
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
            htmlPreview = true,
        )
        .markdownFindPassages(imageNames)

fun HistoryMessage.workspaceSearchTarget(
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

data class ReplyArtifactGroup(
    val cards: List<ReplyArtifact> = emptyList(),
    val followsCard: Boolean = false,
)

/** Keep earlier results available when their reply text is collapsed. */
fun earlierReplyArtifacts(
    earlier: List<HistoryMessage>,
    parser: ConversationArtifactParser? = null,
): List<ReplyArtifact> {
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
        .map { it.artifact }
        .distinctBy { it.identity }
        .toList()
}

private fun List<ReplyArtifact>.afterLatestReply(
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
            .mapTo(latestIdentities) { it.artifact.identity }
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

fun conversationMarkdownForCopy(
    source: String,
    imageLabel: String,
    authorizedImages: Map<String, String> = emptyMap(),
    timeFormat: MarkdownTimeFormat? = null,
    messageKey: String? = null,
    optionsText: OptionsText? = null,
    streaming: Boolean = false,
    htmlPreview: Boolean = false,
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
        htmlPreview = htmlPreview,
    )
}
