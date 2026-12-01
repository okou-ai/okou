package ai.okou.android.chat

import ai.okou.android.ContentEmpty
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.R
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.WorkspaceSearchToolbar
import ai.okou.android.committedSearchText
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.searchClearAction
import ai.okou.android.workspaceSearchControlHeight
import ai.okou.android.workspaceSearchFocusOutline
import ai.okou.android.workspaceSearchTextStyle
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** The snapshot and native search state live for one visit in the current conversation. */
internal class ConversationFindVisit(
    transcript: HistoryTranscript?,
    private val rows: List<HistoryEvent>,
    private val artifactCards: Boolean,
    val restoreActionsFocus: Boolean,
    private val imageNames: Flow<Map<String, String>>? = null,
) {
    private val messages = transcript?.messages.orEmpty()
    private val pendingInputIds = transcript?.pendingInputIds.orEmpty()
    private var resultImageNames: Map<String, String>? = null

    val hasLoadedMessages: Boolean
        get() = messages.isNotEmpty()

    val position = LazyListState()
    val input = TextFieldState()
    var inputFocused by mutableStateOf(false)
        private set

    var results by mutableStateOf<List<FindResult>?>(null)
        private set

    private class Query(val keyword: String)

    private var query by mutableStateOf(Query(""))
    val keyword: String
        get() = query.keyword

    var target by mutableStateOf<ConversationFindTarget?>(null)
        private set

    var focusedResult by mutableStateOf<String?>(null)
        private set

    val returnFocus = DirectoryReturnFocus()
    var focusOnEntry = true
        private set

    fun entryFocused() {
        focusOnEntry = false
    }

    fun onInputFocusChanged(focused: Boolean) {
        inputFocused = focused
    }

    suspend fun search(
        cacheDirectory: File? = null,
        dispatcher: CoroutineDispatcher =
            if (cacheDirectory == null) Dispatchers.Default else Dispatchers.IO,
    ) {
        val textCache = ConversationFindTextCache(cacheDirectory)
        try {
            collectResults(dispatcher, textCache)
        } finally {
            withContext(NonCancellable + dispatcher) { textCache.close() }
        }
    }

    private suspend fun collectResults(
        dispatcher: CoroutineDispatcher,
        textCache: ConversationFindTextCache,
    ) {
        snapshotFlow { query }
            .combine(imageNames ?: flowOf(emptyMap())) { query, names -> query to names }
            .collectLatest { (request, names) ->
                if (request !== query) return@collectLatest
                if (resultImageNames.orEmpty().any { (source, name) -> names[source] != name }) {
                    results = null
                }
                if (results != null && (request.keyword.isEmpty() || resultImageNames == names)) {
                    return@collectLatest
                }
                val matches =
                    withContext(dispatcher) {
                        conversationFindResults(
                            messages,
                            rows,
                            pendingInputIds,
                            artifactCards,
                            names,
                            request.keyword,
                            textCache,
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
                    results = matches
                }
            }
    }

    fun commitQuery(value: String) {
        val normalized = normalizeFindText(value)
        if (normalized == keyword) return
        results = null
        // Snapshot observation may conflate intermediate edits, including A → B → A.
        query = Query(normalized)
        focusedResult = null
        returnFocus.cancel()
        position.requestScrollToItem(0)
    }

    fun open(result: FindResult) {
        returnFocus.cancel()
        focusedResult = result.id
        target =
            ConversationFindTarget(
                result.id,
                result.passage?.index?.toString().takeIf { result.role == HistoryRole.Assistant },
                bodyIndex = result.passage?.bodyIndex,
                markdownImage = result.passage?.imagePath,
            )
    }

    fun returnToResults(inputMode: InputMode) {
        returnFocus.returningFrom(focusedResult, inputMode, keyboardOnly = false)
        target = null
    }
}

internal class ConversationFindTarget(
    val id: String,
    val markdownBlockPath: String?,
    val isRun: Boolean = false,
    val bodyIndex: Int? = null,
    val markdownImage: String? = null,
) {
    var positioned by mutableStateOf(false)
        private set

    var highlighted by mutableStateOf(true)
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

internal data class FindPassage(
    val index: Int,
    val start: Int,
    val end: Int,
    val bodyIndex: Int,
    val imagePath: String?,
)

internal data class FindResult(
    val id: String,
    val role: HistoryRole,
    val text: String,
    val attachmentOnly: Boolean = false,
    val match: Int = 0,
    val matchEnd: Int = 0,
    val passage: FindPassage? = null,
)

private const val FindTextCacheBudget = 128 * 1024

internal class ConversationFindTextCache(private val directory: File? = null) : AutoCloseable {
    private var imageNames: Map<String, String> = emptyMap()
    private var remaining = FindTextCacheBudget
    private val entries = mutableMapOf<String, FindText>()
    private var spool: ConversationFindSpool? = null
    private var canSpill = directory != null

    internal fun forImageNames(names: Map<String, String>) {
        if (imageNames == names) return
        imageNames = names
        entries.clear()
        discardSpool()
        remaining = FindTextCacheBudget
    }

    internal fun text(id: String, build: () -> FindText): FindText {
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

internal data class FindText(val value: String, val passages: List<FindPassage>)

internal suspend fun conversationFindResults(
    messages: List<HistoryMessage>,
    rows: List<HistoryEvent>,
    pendingInputIds: Set<String>,
    artifactCards: Boolean,
    imageNames: Map<String, String>,
    keyword: String,
    cache: ConversationFindTextCache = ConversationFindTextCache(),
): List<FindResult> {
    val context = currentCoroutineContext()
    cache.forImageNames(imageNames)
    val byId = messages.associateBy { it.id }
    return rows.asReversed().mapNotNull { row ->
        context.ensureActive()
        val message = byId[row.id] ?: return@mapNotNull null
        if (message.role == HistoryRole.System || message.rejected || row.id in pendingInputIds)
            return@mapNotNull null
        if (keyword.isEmpty() && message.role != HistoryRole.User) return@mapNotNull null

        val indexed =
            if (keyword.isEmpty()) {
                message.findText(artifactCards, imageNames, withPassages = false, context = context)
            } else {
                cache.text(message.id) {
                    message.findText(
                        artifactCards,
                        imageNames,
                        withPassages = true,
                        context = context,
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
                return@mapNotNull message.excerpt(text, match, keyword.length, passage)
            }
        }
        if (message.role != HistoryRole.User) return@mapNotNull null
        val references =
            message.blocks.filter {
                it.kind == HistoryBlockKind.Attachment || it.kind == HistoryBlockKind.Reference
            }
        if (keyword.isEmpty()) {
            if (text.isEmpty() && references.isEmpty()) return@mapNotNull null
            val end = text.codePointBoundary(minOf(text.length, FindPromptPreviewChars))
            val preview = if (end == text.length) text else text.substring(0, end) + "…"
            return@mapNotNull FindResult(
                message.id,
                message.role,
                preview,
                attachmentOnly = text.isEmpty() && references.all { it.isFindAttachment() },
            )
        }
        for (reference in references) {
            if (!reference.isFindAttachment()) continue
            val filename = (reference.attachment?.filename ?: reference.title) ?: continue
            val normalized = normalizeFindText(filename)
            val match = normalized.indexOf(keyword, ignoreCase = true)
            if (match >= 0)
                return@mapNotNull message.excerpt(normalized, match, keyword.length, null)
        }
        null
    }
}

private fun HistoryMessage.findText(
    artifactCards: Boolean,
    imageNames: Map<String, String>,
    withPassages: Boolean,
    context: CoroutineContext,
): FindText {
    val buffer = StringBuilder()
    val passages = buildList {
        for ((bodyIndex, block) in blocks.withIndex()) {
            if (block.kind != HistoryBlockKind.Text) continue
            context.ensureActive()
            val parts =
                if (role == HistoryRole.Assistant)
                    conversationMarkdownFindPassages(block.text, artifactCards, imageNames)
                else listOf(MarkdownFindPassage(0, block.text))
            for (part in parts) {
                val normalized = normalizeFindText(part.text)
                if (normalized.isEmpty()) continue
                if (buffer.isNotEmpty()) buffer.append(' ')
                val start = buffer.length
                buffer.append(normalized)
                if (withPassages)
                    add(FindPassage(part.block, start, buffer.length, bodyIndex, part.imagePath))
            }
        }
    }
    return FindText(buffer.toString(), passages)
}

private const val FindPromptPreviewChars = 512

// Keep only what the two-line result can display, plus the original navigation target.
private fun HistoryMessage.excerpt(
    text: String,
    match: Int,
    matchLength: Int,
    passage: FindPassage?,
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
        match = prefix.length + match - start,
        matchEnd = prefix.length + visibleMatchEnd - start,
        passage = passage,
    )
}

private fun HistoryBlock.isFindAttachment(): Boolean {
    if (kind == HistoryBlockKind.Attachment) return true
    val part = Json.parseToJsonElement(text) as? JsonObject
    return when (part?.text("type")) {
        "attachment",
        "file",
        "image" -> true
        else -> false
    }
}

@Composable
internal fun ConversationFind(visit: ConversationFindVisit, onClose: () -> Unit) {
    val cacheDirectory = LocalContext.current.cacheDir
    val colors = MaterialTheme.colorScheme
    val titleStyle = workspaceSearchTextStyle().copy(fontSize = 16.sp, lineHeight = 24.sp)
    val summaryStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 20.sp)
    val label = stringResource(R.string.conversation_find)
    val keyboard = LocalSoftwareKeyboardController.current
    val inputFocus = remember { FocusRequester() }
    val resultFocus = remember { FocusRequester() }
    val focusColor = colors.onSurface
    val keyboardMode = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val rowShape = RoundedCornerShape(8.dp)
    LaunchedEffect(visit, cacheDirectory) { visit.search(cacheDirectory) }
    LaunchedEffect(visit) {
        snapshotFlow { visit.input.committedSearchText() }
            .filterNotNull()
            .collect(visit::commitQuery)
    }
    val keyword = visit.keyword
    val results = visit.results
    val returnRow = visit.returnFocus.pending?.rowKey
    LaunchedEffect(visit) {
        if (visit.focusOnEntry && inputFocus.requestFocus()) {
            visit.entryFocused()
            keyboard?.show()
        }
    }
    Column(
        Modifier.fillMaxSize()
            .restoreDirectoryFocus(
                visit.returnFocus,
                ready = results != null,
                position = visit.position,
                row = resultFocus,
                fallback = inputFocus,
                rowEnabled = returnRow != null && results?.any { it.id == returnRow } == true,
            )
            .testTag("conversation_find"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.widthIn(max = 720.dp)) {
            WorkspaceSearchToolbar(
                currentWindowSizeDp().width,
                null,
                leading = {
                    IconButton(
                        onClick = onClose,
                        modifier =
                            Modifier.size(workspaceSearchControlHeight())
                                .workspaceSearchFocusOutline(CircleShape),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_arrow_back),
                            stringResource(R.string.back),
                        )
                    }
                },
                field = { modifier ->
                    WorkspaceSearchInput(
                        state = visit.input,
                        label = label,
                        onClear = searchClearAction(inputFocus) { visit.input.clearText() },
                        modifier =
                            modifier
                                .focusRequester(inputFocus)
                                .onFocusChanged { visit.onInputFocusChanged(it.isFocused) }
                                .testTag("conversation_find_query"),
                    )
                },
            )
        }
        if (results != null) {
            BoxWithConstraints(
                Modifier.widthIn(max = 720.dp)
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 16.dp),
            ) {
                val viewport = maxHeight
                LazyColumn(Modifier.fillMaxSize(), state = visit.position) {
                    if (keyword.isNotEmpty() && results.isEmpty() && visit.hasLoadedMessages) {
                        item(key = "find_empty") {
                            ContentEmpty(
                                R.string.conversation_find_no_match,
                                viewport,
                                supportingText = R.string.conversation_find_loaded_scope,
                            )
                        }
                        return@LazyColumn
                    }
                    item {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(
                                when {
                                    keyword.isEmpty() && results.isEmpty() ->
                                        stringResource(R.string.conversation_find_empty)
                                    keyword.isEmpty() ->
                                        stringResource(R.string.conversation_find_turns)
                                    results.isEmpty() ->
                                        stringResource(R.string.conversation_find_no_match)
                                    else ->
                                        pluralStringResource(
                                            R.plurals.conversation_find_matches,
                                            results.size,
                                            results.size,
                                        )
                                },
                                Modifier.semantics { heading() },
                                style = summaryStyle.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.onSurfaceVariant,
                            )
                            Text(
                                stringResource(R.string.conversation_find_loaded_scope),
                                style = summaryStyle,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                    items(results, key = { it.id }) { result ->
                        var rowFocused by remember { mutableStateOf(false) }
                        Column(
                            Modifier.fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .clip(rowShape)
                                .then(
                                    if (rowFocused && keyboardMode)
                                        Modifier.border(2.dp, focusColor, rowShape)
                                    else Modifier,
                                )
                                .onFocusChanged { rowFocused = it.isFocused }
                                .then(
                                    if (visit.focusedResult == result.id)
                                        Modifier.focusProperties { canFocus = true }
                                    else Modifier,
                                )
                                .then(
                                    if (returnRow == result.id) Modifier.focusRequester(resultFocus)
                                    else Modifier,
                                )
                                .clickable(role = Role.Button) {
                                    keyboard?.hide()
                                    visit.open(result)
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement =
                                Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                        ) {
                            if (keyword.isEmpty()) {
                                Text(
                                    result.text.ifEmpty {
                                        stringResource(
                                            if (result.attachmentOnly)
                                                R.string.conversation_find_attachment
                                            else R.string.history_reference,
                                        )
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    style = titleStyle,
                                )
                            } else {
                                Text(
                                    stringResource(
                                        if (result.role == HistoryRole.User)
                                            R.string.conversation_find_you
                                        else R.string.app_name,
                                    ),
                                    style = titleStyle,
                                )
                                FindExcerpt(result, summaryStyle)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FindExcerpt(result: FindResult, style: TextStyle) {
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
        style = style,
        color = colors.onSurfaceVariant,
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
