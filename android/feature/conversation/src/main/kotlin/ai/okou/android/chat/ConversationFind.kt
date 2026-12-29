package ai.okou.android.chat

import ai.okou.android.CommittedSearchInput
import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFeedback
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalCalendarDay
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceSearchBackButton
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.directoryReturnRowFocus
import ai.okou.android.feature.conversation.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.searchClearAction
import ai.okou.android.state.DirectoryOpeningRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

/** The snapshot and native search state live for one visit in the current conversation. */
class ConversationFindVisit(
    transcript: HistoryTranscript?,
    rows: List<HistoryEvent>,
    artifactCards: Boolean,
    val restoreActionsFocus: Boolean,
    imageNames: Flow<Map<String, String>>? = null,
    val threadId: String = rows.firstOrNull()?.threadId.orEmpty(),
    actionOrgId: String? = null,
    actionUserId: String? = null,
    initialQuery: String = "",
    initialSelection: TextRange = TextRange(initialQuery.length),
    initialFirstVisibleItemIndex: Int = 0,
    initialFirstVisibleItemScrollOffset: Int = 0,
    initialFocusedResult: String? = null,
    initialOpeningRow: DirectoryOpeningRow? = null,
    initialTarget: ConversationFindTarget? = null,
    initialFocusOnEntry: Boolean = true,
    awaitingSnapshot: Boolean = false,
) {
    private class Snapshot(
        messages: List<HistoryMessage>,
        rows: List<HistoryEvent>,
        val artifactCards: Boolean,
        val imageNames: Flow<Map<String, String>>?,
        val actionContext: ConversationActionContext?,
    ) {
        val searchRows = ConversationFindRows(messages, rows)
    }

    private var snapshot by
        mutableStateOf<Snapshot?>(
            if (awaitingSnapshot) null
            else
                Snapshot(
                    transcript?.messages.orEmpty(),
                    rows,
                    artifactCards,
                    imageNames,
                    threadId
                        .takeIf { it.isNotEmpty() }
                        ?.let {
                            ConversationActionContext(it, actionOrgId, actionUserId)
                        },
                ),
        )
    private var resultImageNames: Map<String, String>? = null
    private var resultTimeFormat: MarkdownTimeFormat? = null
    private var resultOptions: OptionsText? = null
    private var resultArtifactParserKey: Any? = null
    private var resultExternalActionsKey: Any? = null
    private val queryInput = CommittedSearchInput(initialQuery, initialSelection)

    val needsSnapshot: Boolean
        get() = snapshot == null

    val hasLoadedMessages: Boolean
        get() = snapshot?.searchRows?.hasMessages == true

    val position = LazyListState(initialFirstVisibleItemIndex, initialFirstVisibleItemScrollOffset)
    val input: TextFieldState
        get() = queryInput.state

    var inputFocused by mutableStateOf(false)
        private set

    var results by mutableStateOf<List<FindResult>?>(null)
        private set

    private class Query(val keyword: String)

    private var query by mutableStateOf(Query(normalizeFindText(initialQuery)))
    val keyword: String
        get() = query.keyword

    var target by mutableStateOf(initialTarget)
        private set

    var focusedResult by mutableStateOf(initialFocusedResult)
        private set

    var openingRow: DirectoryOpeningRow? = initialOpeningRow
        private set

    val returnFocus = DirectoryReturnFocus()
    var focusOnEntry = initialFocusOnEntry
        private set

    fun hydrateSnapshot(
        transcript: HistoryTranscript?,
        rows: List<HistoryEvent>,
        artifactCards: Boolean,
        imageNames: Flow<Map<String, String>>?,
        actionOrgId: String? = null,
        actionUserId: String? = null,
    ) {
        if (snapshot != null) return
        snapshot =
            Snapshot(
                transcript?.messages.orEmpty(),
                rows,
                artifactCards,
                imageNames,
                threadId
                    .takeIf { it.isNotEmpty() }
                    ?.let {
                        ConversationActionContext(it, actionOrgId, actionUserId)
                    },
            )
    }

    fun onComposingChange(active: Boolean) = queryInput.onComposingChange(active)

    fun savedQuery(): TextFieldValue = queryInput.savedQuery()

    fun entryFocused() {
        focusOnEntry = false
    }

    fun onInputFocusChanged(focused: Boolean) {
        inputFocused = focused
        if (focused) returnFocus.cancel()
    }

    suspend fun search(
        cacheDirectory: File? = null,
        dispatcher: CoroutineDispatcher =
            if (cacheDirectory == null) Dispatchers.Default else Dispatchers.IO,
        timeFormats: Flow<MarkdownTimeFormat?> = flowOf(null),
        artifactParser: ConversationArtifactParser? = null,
        externalActions: ConversationExternalActions? = null,
        readOptions: () -> OptionsText? = { null },
    ) {
        val textCache = ConversationFindTextCache(cacheDirectory)
        try {
            collectResults(
                dispatcher,
                textCache,
                timeFormats,
                readOptions,
                artifactParser,
                externalActions,
            )
        } finally {
            withContext(NonCancellable + dispatcher) { textCache.close() }
        }
    }

    private suspend fun collectResults(
        dispatcher: CoroutineDispatcher,
        textCache: ConversationFindTextCache,
        timeFormats: Flow<MarkdownTimeFormat?>,
        readOptions: () -> OptionsText?,
        artifactParser: ConversationArtifactParser?,
        externalActions: ConversationExternalActions?,
    ) {
        val loaded = snapshotFlow { snapshot }.filterNotNull().first()
        val actionContext = loaded.actionContext
        // A restored visit needs the transcript receipts before picking the visible previews.
        val optionsText = readOptions()
        val artifactParserKey = artifactParser?.cacheKey
        val externalActionsKey = externalActions?.cacheKey
        combine(
                snapshotFlow { query },
                loaded.imageNames ?: flowOf(emptyMap()),
                timeFormats,
                ::Triple,
            )
            .collectLatest { (request, names, timeFormat) ->
                if (request !== query) return@collectLatest
                if (
                    resultOptions != optionsText ||
                        resultTimeFormat != timeFormat ||
                        resultArtifactParserKey != artifactParserKey ||
                        resultExternalActionsKey != externalActionsKey ||
                        resultImageNames.orEmpty().any { (source, name) -> names[source] != name }
                ) {
                    results = null
                }
                if (results != null && (request.keyword.isEmpty() || resultImageNames == names)) {
                    return@collectLatest
                }
                val matches =
                    withContext(dispatcher) {
                        loaded.searchRows.results(
                            loaded.artifactCards,
                            names,
                            request.keyword,
                            textCache,
                            actionContext,
                            timeFormat,
                            optionsText,
                            artifactParser = artifactParser,
                            externalActions = externalActions,
                        )
                    }
                if (input.composition != null) {
                    snapshotFlow {
                        input.composition == null ||
                            normalizeFindText(input.text.toString()) == request.keyword
                    }
                        .first { it }
                }
                if (request === query) {
                    resultImageNames = names
                    resultTimeFormat = timeFormat
                    resultOptions = optionsText
                    resultArtifactParserKey = artifactParserKey
                    resultExternalActionsKey = externalActionsKey
                    results = matches
                }
            }
    }

    fun commitQuery(value: String) {
        queryInput.commit(value)
        val normalized = normalizeFindText(value)
        if (normalized == keyword) return
        results = null
        // Snapshot observation may conflate intermediate edits, including A → B → A.
        query = Query(normalized)
        focusedResult = null
        openingRow = null
        returnFocus.cancel()
        position.requestScrollToItem(0)
    }

    fun clearQuery() {
        queryInput.clear()
        commitQuery("")
    }

    fun cancelComposition() = queryInput.cancelComposition()

    fun open(result: FindResult) {
        cancelComposition()
        returnFocus.cancel()
        val row = position.layoutInfo.visibleItemsInfo.firstOrNull { it.key == result.id }
        openingRow = row?.let { DirectoryOpeningRow(it.index, it.offset) }
        focusedResult = result.id
        target =
            ConversationFindTarget(
                result.id,
                result.passage?.index?.toString().takeIf { result.role == HistoryRole.Assistant },
                bodyIndex = result.passage?.bodyIndex,
                markdownImage = result.passage?.imagePath,
            )
    }

    fun returnToResults() {
        returnFocus.returningFrom(
            focusedResult,
            previousIndex = openingRow?.index,
            rowOffset = openingRow?.offset,
        )
        openingRow = null
        target = null
    }
}

class ConversationFindTarget(
    val id: String,
    val markdownBlockPath: String?,
    val isRun: Boolean = false,
    val bodyIndex: Int? = null,
    val markdownImage: String? = null,
    initiallyPositioned: Boolean = false,
    initiallyHighlighted: Boolean = !initiallyPositioned,
) {
    var positioned by mutableStateOf(initiallyPositioned)
        private set

    var highlighted by mutableStateOf(initiallyHighlighted)
        private set

    fun finishPositioning() {
        positioned = true
    }

    suspend fun expireHighlight() {
        if (!highlighted) return
        try {
            delay(FindHighlightDurationMillis)
        } finally {
            highlighted = false
        }
    }
}

private const val FindHighlightDurationMillis = 2_000L

private val findWhitespace = Regex("[\\s\\p{Z}]+")

private fun normalizeFindText(text: String): String = text.replace(findWhitespace, " ").trim()

data class FindPassage(
    val index: Int,
    val start: Int,
    val end: Int,
    val bodyIndex: Int,
    val imagePath: String?,
)

data class FindResult(
    val id: String,
    val role: HistoryRole,
    val text: String,
    val occurredAtMillis: Long?,
    val attachmentOnly: Boolean = false,
    val match: Int = 0,
    val matchEnd: Int = 0,
    val passage: FindPassage? = null,
)

private const val FindTextCacheBudget = 128 * 1024

class ConversationFindTextCache(private val directory: File? = null) : AutoCloseable {
    private var imageNames: Map<String, String> = emptyMap()
    private var timeFormat: MarkdownTimeFormat? = null
    private var artifactParserKey: Any? = null
    private var externalActionsKey: Any? = null
    private var remaining = FindTextCacheBudget
    private val entries = mutableMapOf<String, FindText>()
    private var spool: ConversationFindSpool? = null
    private var canSpill = directory != null

    fun forRenderInputs(
        names: Map<String, String>,
        format: MarkdownTimeFormat?,
        artifactParserKey: Any? = null,
        externalActionsKey: Any? = null,
    ) {
        if (
            imageNames == names &&
                timeFormat == format &&
                this.artifactParserKey == artifactParserKey &&
                this.externalActionsKey == externalActionsKey
        )
            return
        imageNames = names
        timeFormat = format
        this.artifactParserKey = artifactParserKey
        this.externalActionsKey = externalActionsKey
        entries.clear()
        discardSpool()
        remaining = FindTextCacheBudget
    }

    fun text(id: String, build: () -> FindText): FindText {
        entries[id]?.let {
            return it
        }
        if (spool != null)
            useSpool { it.read(id) }
                ?.let {
                    return it
                }
        val text = build()
        // Charge fixed entry and passage overhead as well as the copied text.
        val cost = 128L + text.value.length * 2L + text.passages.size * 64L
        if (cost <= remaining) {
            entries[id] = text
            remaining -= cost.toInt()
        } else {
            useSpool { it.write(id, text) }
        }
        return text
    }

    private fun <T> useSpool(operation: (ConversationFindSpool) -> T): T? {
        val folder = directory ?: return null
        if (!canSpill) return null
        return try {
            operation(spool ?: ConversationFindSpool.open(folder).also { spool = it })
        } catch (_: IOException) {
            canSpill = false
            discardSpool()
            null
        }
    }

    private fun discardSpool() {
        val file = spool ?: return
        spool = null
        try {
            file.close()
        } catch (_: IOException) {
            canSpill = false
        }
    }

    override fun close() = discardSpool()
}

data class FindText(val value: String, val passages: List<FindPassage>)

/** Stable association for one visit. Render inputs only affect the text cache. */
class ConversationFindRows(
    private val messages: List<HistoryMessage>,
    private val rows: List<HistoryEvent>,
) {
    // Store the two references together by position without allocating a pair per message.
    private class Index(capacity: Int) {
        val messages = ArrayList<HistoryMessage>(capacity)
        val events = ArrayList<HistoryEvent>(capacity)
    }

    @Volatile private var index: Index? = null

    internal val hasMessages: Boolean
        get() = messages.isNotEmpty()

    private fun indexMessages(context: CoroutineContext): Index {
        // Projection can reorder turns. Join in reverse event order to preserve timestamp ties.
        val byId =
            buildMap(messages.size) {
                for (message in messages) {
                    context.ensureActive()
                    put(message.id, message)
                }
            }
        val result = Index(minOf(messages.size, rows.size))
        for (row in rows.asReversed()) {
            context.ensureActive()
            val message = byId[row.id] ?: continue
            if (message.role == HistoryRole.System || message.rejected || message.queued) continue
            result.events.add(row)
            result.messages.add(message)
        }
        return result
    }

    suspend fun results(
        artifactCards: Boolean,
        imageNames: Map<String, String>,
        keyword: String,
        cache: ConversationFindTextCache = ConversationFindTextCache(),
        actionContext: ConversationActionContext? = null,
        timeFormat: MarkdownTimeFormat? = null,
        optionsText: OptionsText? = null,
        artifactParser: ConversationArtifactParser? = null,
        externalActions: ConversationExternalActions? = null,
    ): List<FindResult> {
        val context = currentCoroutineContext()
        cache.forRenderInputs(
            imageNames,
            timeFormat,
            artifactParser?.cacheKey,
            externalActions?.cacheKey,
        )
        val searchable = index ?: indexMessages(context).also { index = it }
        return searchable.messages
            .mapIndexedNotNull { position, message ->
                context.ensureActive()
                if (keyword.isEmpty() && message.role != HistoryRole.User)
                    return@mapIndexedNotNull null
                val row = searchable.events[position]

                val indexed =
                    if (keyword.isEmpty()) {
                        message.findText(
                            artifactCards,
                            imageNames,
                            withPassages = false,
                            context = context,
                            actionContext = actionContext,
                            artifactParser = artifactParser,
                            externalActions = externalActions,
                        )
                    } else {
                        cache.text(message.id) {
                            message.findText(
                                artifactCards,
                                imageNames,
                                withPassages = true,
                                context = context,
                                actionContext = actionContext,
                                timeFormat = timeFormat,
                                optionsText = optionsText,
                                artifactParser = artifactParser,
                                externalActions = externalActions,
                            )
                        }
                    }
                val text = indexed.value
                if (keyword.isNotEmpty()) {
                    val match = text.indexOf(keyword, ignoreCase = true)
                    if (match >= 0) {
                        val passage =
                            indexed.passages.firstOrNull {
                                match >= it.start && match + keyword.length <= it.end
                            }
                        return@mapIndexedNotNull message.excerpt(
                            text,
                            match,
                            keyword.length,
                            passage,
                            message.occurredAtMillis ?: row.timeMillis(),
                        )
                    }
                }
                if (message.role != HistoryRole.User) return@mapIndexedNotNull null
                val references =
                    message.blocks.filter {
                        it.kind == HistoryBlockKind.Attachment ||
                            it.kind == HistoryBlockKind.Reference ||
                            it.kind == HistoryBlockKind.Feedback
                    }
                if (keyword.isEmpty()) {
                    if (text.isEmpty() && references.isEmpty()) return@mapIndexedNotNull null
                    val end = text.codePointBoundary(minOf(text.length, FindPromptPreviewChars))
                    val preview = if (end == text.length) text else text.substring(0, end) + "…"
                    return@mapIndexedNotNull FindResult(
                        message.id,
                        message.role,
                        preview,
                        occurredAtMillis = message.occurredAtMillis ?: row.timeMillis(),
                        attachmentOnly =
                            text.isEmpty() && references.all { it.isAttachmentBlock() },
                    )
                }
                for (reference in references) {
                    if (!reference.isAttachmentBlock()) continue
                    val filename = (reference.attachment?.filename ?: reference.title) ?: continue
                    val normalized = normalizeFindText(filename)
                    val match = normalized.indexOf(keyword, ignoreCase = true)
                    if (match >= 0)
                        return@mapIndexedNotNull message.excerpt(
                            normalized,
                            match,
                            keyword.length,
                            null,
                            message.occurredAtMillis ?: row.timeMillis(),
                        )
                }
                null
            }
            .sortedByDescending { it.occurredAtMillis }
    }
}

private fun HistoryMessage.findText(
    artifactCards: Boolean,
    imageNames: Map<String, String>,
    withPassages: Boolean,
    context: CoroutineContext,
    actionContext: ConversationActionContext? = null,
    timeFormat: MarkdownTimeFormat? = null,
    optionsText: OptionsText? = null,
    artifactParser: ConversationArtifactParser? = null,
    externalActions: ConversationExternalActions? = null,
): FindText {
    if (isWorkflowRecap) return FindText(normalizeFindText(blocks.single().text), emptyList())
    val buffer = StringBuilder()
    val passages = buildList {
        if (role == HistoryRole.Assistant) {
            for ((bodyIndex, block) in blocks.withIndex()) {
                if (block.kind != HistoryBlockKind.Text) continue
                context.ensureActive()
                val parts =
                    conversationMarkdownFindPassages(
                        block.text,
                        artifactCards,
                        imageNames,
                        requireUrlTerminator = streaming,
                        actionContext = actionContext,
                        timeFormat = timeFormat?.takeIf { block.text.mayContainMarkdownTime() },
                        messageKey = optionsText?.let { "$id/$bodyIndex" },
                        optionsText = optionsText,
                        artifactParser = artifactParser,
                        externalActions = externalActions,
                    )
                for (part in parts) {
                    val normalized = normalizeFindText(part.text)
                    if (normalized.isEmpty()) continue
                    if (buffer.isNotEmpty()) buffer.append(' ')
                    val start = buffer.length
                    buffer.append(normalized)
                    if (withPassages)
                        add(
                            FindPassage(
                                part.block,
                                start,
                                buffer.length,
                                bodyIndex,
                                part.imagePath,
                            ),
                        )
                }
            }
        } else {
            appendUserFindPassages(blocks, buffer, withPassages, context)
        }
    }
    return FindText(buffer.toString(), passages)
}

private fun MutableList<FindPassage>.appendUserFindPassages(
    blocks: List<HistoryBlock>,
    buffer: StringBuilder,
    withPassages: Boolean,
    context: CoroutineContext,
    bodyIndexOverride: Int? = null,
) {
    val inline = StringBuilder()
    var inlineBodyIndex = -1

    fun appendNormalized(raw: String, bodyIndex: Int) {
        val normalized = normalizeFindText(raw)
        if (normalized.isEmpty()) return
        if (buffer.isNotEmpty()) buffer.append(' ')
        val start = buffer.length
        buffer.append(normalized)
        if (withPassages) add(FindPassage(0, start, buffer.length, bodyIndex, null))
    }

    fun flushInline() {
        if (inline.isEmpty()) return
        appendNormalized(inline.toString(), inlineBodyIndex)
        inline.clear()
        inlineBodyIndex = -1
    }

    for ((index, block) in blocks.withIndex()) {
        context.ensureActive()
        val bodyIndex = bodyIndexOverride ?: index
        when {
            block.kind == HistoryBlockKind.Attachment -> Unit
            block.isInlineUserContent() -> {
                if (inlineBodyIndex < 0) inlineBodyIndex = bodyIndex
                inline.append(
                    if (block.kind == HistoryBlockKind.Text) block.text else block.referenceLabel(),
                )
            }
            block.kind == HistoryBlockKind.Feedback -> {
                flushInline()
                val feedback = checkNotNull(block.feedback)
                appendNormalized(feedback.displayQuote, bodyIndex)
                appendUserFindPassages(
                    feedback.note,
                    buffer,
                    withPassages,
                    context,
                    bodyIndexOverride = bodyIndex,
                )
            }
            block.kind == HistoryBlockKind.QuestionAnswer -> {
                flushInline()
                appendNormalized(block.text, bodyIndex)
            }
            else -> flushInline()
        }
    }
    flushInline()
}

private const val FindPromptPreviewChars = 512

// Keep only what the two-line result can display, plus the original navigation target.
private fun HistoryMessage.excerpt(
    text: String,
    match: Int,
    matchLength: Int,
    passage: FindPassage?,
    occurredAtMillis: Long?,
): FindResult {
    val first = passage?.start ?: 0
    val last = passage?.end ?: text.length
    val start = text.codePointBoundary((match - 24).coerceAtLeast(first))
    val endOfMatch = match + matchLength
    val visibleMatchEnd = text.codePointBoundary(match + minOf(matchLength, FindPromptPreviewChars))
    val end =
        if (visibleMatchEnd < endOfMatch) visibleMatchEnd
        else text.codePointBoundary(endOfMatch + minOf(160, last - endOfMatch))
    val prefix = if (start > first) "…" else ""
    val suffix = if (end < last) "…" else ""
    return FindResult(
        id,
        role,
        prefix + text.substring(start, end) + suffix,
        occurredAtMillis = occurredAtMillis,
        match = prefix.length + match - start,
        matchEnd = prefix.length + visibleMatchEnd - start,
        passage = passage,
    )
}

@Composable
fun ConversationFind(
    visit: ConversationFindVisit,
    history: ConversationUiState? = null,
    chatFormsEnabled: Boolean = false,
    artifactParser: ConversationArtifactParser? = null,
    externalActions: ConversationExternalActions? = null,
    onClose: () -> Unit,
) {
    val cacheDirectory = LocalContext.current.cacheDir
    val label = stringResource(R.string.conversation_find)
    val keyboard = LocalSoftwareKeyboardController.current
    val inputFocus = remember { FocusRequester() }
    val resultFocus = remember { FocusRequester() }
    val timeFormat by rememberUpdatedState(rememberMarkdownTimeFormat())
    val options = LocalConversationBuiltInCards.current?.optionsActions
    LaunchedWhileInteractive(
        visit,
        cacheDirectory,
        chatFormsEnabled,
        options,
        artifactParser,
        externalActions,
    ) {
        visit.search(
            cacheDirectory,
            timeFormats = snapshotFlow { timeFormat },
            readOptions = { options.textFor(visit.threadId, chatFormsEnabled) },
            artifactParser = artifactParser,
            externalActions = externalActions,
        )
    }
    ObserveCommittedSearchInput(visit.input, visit::onComposingChange, visit::commitQuery)
    LaunchedWhenInteractive(visit) {
        if (visit.focusOnEntry && inputFocus.requestFocus()) {
            visit.entryFocused()
            keyboard?.show()
        }
    }
    val keyword = visit.keyword
    val results = visit.results
    val dates = rememberLocalActivityDates()
    val groups =
        remember(results, dates) {
            dates.groupByDay(results.orEmpty()) { it.occurredAtMillis }
        }
    val matchCount = results?.size?.takeIf { keyword.isNotEmpty() }
    val announcement = matchCount?.let {
        pluralStringResource(R.plurals.conversation_find_matches, it, it)
    }
    val returnRequest = visit.returnFocus.pending
    val returnRow = returnRequest?.rowKey?.let(groups::findRowPosition)
    val canChooseAlternative =
        returnRequest != null && returnRow == null && !results.isNullOrEmpty()
    // On a live return with a hardware keyboard, Back can acquire focus before the
    // restored query finishes. Only moving into the query should cancel the pending row.
    val restoreResult =
        if (results == null) Modifier
        else
            Modifier.restoreDirectoryFocus(
                visit.returnFocus,
                ready = true,
                position = visit.position,
                row = resultFocus,
                fallback = inputFocus,
                rowEnabled = returnRow != null,
                requestMissingRowAlternative = { request ->
                    canChooseAlternative &&
                        visit.returnFocus.requestNearestVisibleRow(
                            visit.position,
                            request.previousIndex,
                        )
                },
                revealRow = returnRow,
            )
    Column(
        Modifier.fillMaxSize().then(restoreResult).testTag("conversation_find"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.widthIn(max = 720.dp)
                .fillMaxWidth()
                .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 4.dp),
        ) {
            WorkspaceSearchInput(
                state = visit.input,
                label = label,
                onClear = searchClearAction(inputFocus, visit::clearQuery),
                leadingAction = { WorkspaceSearchBackButton(onClose) },
                containerModifier = Modifier.testTag("conversation_find_bar"),
                modifier =
                    Modifier.focusRequester(inputFocus)
                        .onFocusChanged { visit.onInputFocusChanged(it.isFocused) }
                        .semantics {
                            if (announcement != null) {
                                stateDescription = announcement
                                liveRegion = LiveRegionMode.Polite
                            }
                        }
                        .testTag("conversation_find_query"),
            )
        }
        val bottomInset = rememberPageBottomInset()
        BoxWithConstraints(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().weight(1f).then(bottomInset.modifier),
        ) {
            val viewport = (maxHeight - 24.dp - bottomInset.height).coerceAtLeast(0.dp)
            val inlineTime = maxWidth - 64.dp >= with(LocalDensity.current) { 288.sp.toDp() }
            if (results == null) {
                when {
                    history?.initialReadFailed == true ->
                        ContentReadFeedback(
                            R.string.history_failed,
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        )
                    rememberContentPresentationSkeleton(history?.readRound, preparing = true) ->
                        FindLoadingRows(browsing = keyword.isEmpty(), inlineTime = inlineTime)
                }
                return@BoxWithConstraints
            }
            LazyColumn(
                Modifier.fillMaxSize(),
                state = visit.position,
                contentPadding = bottomInset.contentPadding(bottom = 24.dp),
            ) {
                if (results.isEmpty()) {
                    item(key = "find_empty") {
                        ContentEmpty(
                            if (keyword.isEmpty()) R.string.conversation_find_empty
                            else R.string.conversation_find_no_match,
                            viewport,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
                groups.entries.forEachIndexed { groupIndex, (day, matches) ->
                    item(key = "find_day_${day?.julianDay ?: "unavailable"}") {
                        WorkspaceSearchGroupHeading(
                            day?.let(dates::dayLabel)
                                ?: stringResource(R.string.conversation_find_date_unavailable),
                            Modifier.padding(horizontal = 16.dp),
                            topPadding = if (groupIndex == 0) 8.dp else 12.dp,
                        )
                    }
                    itemsIndexed(matches, key = { _, it -> it.id }) { index, result ->
                        val focusModifier =
                            Modifier.directoryReturnRowFocus(
                                returnFocus = visit.returnFocus,
                                rowKey = result.id,
                                returnRowKey = returnRow?.key,
                                requester = resultFocus,
                                canChooseAlternative = canChooseAlternative,
                                request = returnRequest,
                            )
                        FindResultRow(
                            result,
                            SegmentedRowPosition(index, matches.size),
                            browsing = keyword.isEmpty(),
                            timestamp = result.occurredAtMillis?.let(dates::clockTime),
                            inlineTime = inlineTime,
                            modifier = focusModifier,
                            onClick = {
                                keyboard?.hide()
                                visit.open(result)
                            },
                        )
                    }
                }
            }
        }
    }
}

private fun Map<LocalCalendarDay?, List<FindResult>>.findRowPosition(
    key: String,
): DirectoryReturnFocus.RowPosition? {
    var offset = 0
    for (matches in values) {
        val row = matches.indexOfFirst { it.id == key }
        if (row >= 0) return DirectoryReturnFocus.RowPosition(key, offset + 1 + row)
        offset += matches.size + 1
    }
    return null
}

@Composable
private fun FindLoadingRows(browsing: Boolean, inlineTime: Boolean) {
    val label = stringResource(R.string.history_loading)
    val type = MaterialTheme.typography
    val time: @Composable () -> Unit = {
        OkouSkeletonLine(type.bodySmall.lineHeight, Modifier.width(44.dp))
    }
    Column(Modifier.fillMaxWidth().semantics { contentDescription = label }) {
        WorkspaceSearchGroupHeading(null, Modifier.padding(horizontal = 16.dp), topPadding = 8.dp)
        repeat(4) { index ->
            OkouSegmentedItem(
                position = SegmentedRowPosition(index, 4),
                trailingContent = time.takeIf { inlineTime },
                supportingContent =
                    if (browsing && inlineTime) null
                    else
                        ({
                            Column {
                                if (!browsing)
                                    OkouSkeletonLine(
                                        type.bodyMedium.lineHeight,
                                        Modifier.fillMaxWidth(.85f),
                                    )
                                if (!inlineTime) time()
                            }
                        }),
            ) {
                OkouSkeletonLine(type.bodyLarge.lineHeight, Modifier.fillMaxWidth(.65f))
            }
        }
    }
}

@Composable
private fun FindResultRow(
    result: FindResult,
    position: SegmentedRowPosition,
    browsing: Boolean,
    timestamp: String?,
    inlineTime: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    OkouSegmentedItem(
        position = position,
        onClick = onClick,
        modifier = modifier,
        trailingContent =
            if (inlineTime && timestamp != null) ({ FindTimestamp(timestamp) }) else null,
        supportingContent =
            if (browsing && (inlineTime || timestamp == null)) null
            else {
                {
                    Column {
                        if (!browsing) FindExcerpt(result)
                        if (!inlineTime && timestamp != null) FindTimestamp(timestamp)
                    }
                }
            },
    ) {
        val title =
            if (browsing) {
                result.text.ifEmpty {
                    stringResource(
                        if (result.attachmentOnly) R.string.conversation_find_attachment
                        else R.string.history_reference,
                    )
                }
            } else {
                stringResource(
                    if (result.role == HistoryRole.User) R.string.conversation_find_you
                    else UiR.string.app_name,
                )
            }
        Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun FindTimestamp(timestamp: String) {
    Text(
        timestamp,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun FindExcerpt(result: FindResult) {
    val colors = MaterialTheme.colorScheme
    val windowSize = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    var startAtMatch by remember(result, windowSize, density) { mutableStateOf(false) }
    val text = result.text
    val start = if (startAtMatch) result.match else 0
    val end = result.matchEnd
    val snippet = buildAnnotatedString {
        append(text, start, result.match)
        withStyle(SpanStyle(color = colors.onSurface, fontWeight = FontWeight.Bold)) {
            append(text, result.match, end)
        }
        append(text, end, text.length)
    }
    val matchEndInSnippet = end - start
    Text(
        snippet,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layout ->
            if (
                !startAtMatch &&
                    start < result.match &&
                    layout.lineCount > 0 &&
                    layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) < matchEndInSnippet
            ) {
                startAtMatch = true
            }
        },
    )
}

private fun String.codePointBoundary(offset: Int): Int =
    if (offset in 1 until length && Character.isSurrogatePair(this[offset - 1], this[offset]))
        offset - 1
    else offset
