package ai.okou.android.artifacts

import ai.okou.android.CommittedSearchInput
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.WorkspaceSearchBackButton
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.committedSearchText
import ai.okou.android.contentFade
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import ai.okou.android.searchClearAction
import android.graphics.RectF
import android.util.SparseArray
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.pdf.Highlight
import androidx.pdf.PdfPoint
import androidx.pdf.PdfRect
import androidx.pdf.content.PageMatchBounds
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

const val MAX_PREVIEW_TEXT_MATCHES = 1_000
const val PREVIEW_FIND_DEBOUNCE_MS = 150L
const val PDF_SEARCH_CHUNK_SIZE = 16

// White-paper-safe PorterDuff.Mode.MULTIPLY highlight tints (registered in foundations.md).
const val PdfHighlightMatchColor = 0x99FFEB3B.toInt()
const val PdfHighlightActiveColor = 0xCCFF9800.toInt()

private const val MAX_INLINE_HIGHLIGHTS_PER_TEXT = 256
private const val CANCELLATION_CHECK_STRIDE = 64
private val PreviewFindBarMaxWidth = 768.dp
private val PreviewFindBarMinPillWidth = 136.dp
private val PreviewFindButtonSize = 48.dp
private val PreviewFindCompactGap = 4.dp
private val PreviewFindCounterGap = 8.dp

enum class PreviewFindMode {
    NavigateMatches,
    FilterFiles,
    FilterRows,
}

sealed interface PreviewFindStatus {
    data object Idle : PreviewFindStatus

    data object Searching : PreviewFindStatus

    data class Matches(
        val activeIndex: Int,
        val count: Int,
        val hasMore: Boolean = false,
        val searching: Boolean = false,
    ) : PreviewFindStatus

    sealed interface Filtered : PreviewFindStatus {
        val matched: Int
        val total: Int
    }
}

data class TextFindMatches(val ranges: List<IntRange>, val hasMore: Boolean = false)

data class PdfSearchMatch(val pageNum: Int, val bounds: List<RectF>)

fun findTextMatches(
    text: String,
    query: String,
    maxMatches: Int = MAX_PREVIEW_TEXT_MATCHES,
): TextFindMatches {
    if (query.isBlank() || text.isEmpty() || maxMatches <= 0) {
        return TextFindMatches(emptyList(), hasMore = false)
    }
    val ranges = ArrayList<IntRange>()
    var start = 0
    while (start <= text.length - query.length) {
        val found = text.indexOf(query, startIndex = start, ignoreCase = true)
        if (found < 0) break
        if (ranges.size >= maxMatches) {
            return TextFindMatches(ranges, hasMore = true)
        }
        ranges.add(found until (found + query.length))
        start = found + query.length
    }
    return TextFindMatches(ranges, hasMore = false)
}

suspend fun findTextMatchesSuspend(
    text: String,
    query: String,
    maxMatches: Int = MAX_PREVIEW_TEXT_MATCHES,
): TextFindMatches {
    if (query.isBlank() || text.isEmpty() || maxMatches <= 0) {
        return TextFindMatches(emptyList(), hasMore = false)
    }
    val context = currentCoroutineContext()
    val ranges = ArrayList<IntRange>()
    var start = 0
    var iterations = 0
    while (start <= text.length - query.length) {
        if ((iterations++ and (CANCELLATION_CHECK_STRIDE - 1)) == 0) context.ensureActive()
        val found = text.indexOf(query, startIndex = start, ignoreCase = true)
        if (found < 0) break
        if (ranges.size >= maxMatches) {
            return TextFindMatches(ranges, hasMore = true)
        }
        ranges.add(found until (found + query.length))
        start = found + query.length
    }
    return TextFindMatches(ranges, hasMore = false)
}

fun cycleMatchIndex(current: Int, count: Int, forward: Boolean): Int {
    if (count <= 0) return 0
    val safeCurrent = if (current in 0 until count) current else 0
    return if (forward) (safeCurrent + 1) % count else (safeCurrent - 1 + count) % count
}

fun applyTextFindHighlights(
    base: AnnotatedString,
    matches: List<IntRange>,
    activeIndex: Int,
    matchBackground: Color,
    matchForeground: Color,
    activeBackground: Color,
    activeForeground: Color,
): AnnotatedString {
    if (matches.isEmpty() || base.isEmpty()) return base
    val matchStyle = SpanStyle(background = matchBackground, color = matchForeground)
    val activeStyle = SpanStyle(background = activeBackground, color = activeForeground)
    return buildAnnotatedString {
        append(base)
        matches.forEachIndexed { index, range ->
            val start = range.first.coerceIn(0, base.length)
            val end = (range.last + 1).coerceIn(start, base.length)
            if (end > start) {
                addStyle(if (index == activeIndex) activeStyle else matchStyle, start, end)
            }
        }
    }
}

fun highlightInlineMatches(
    text: String,
    query: String,
    matchBackground: Color,
    matchForeground: Color,
): AnnotatedString {
    if (query.isBlank() || text.isEmpty()) return AnnotatedString(text)
    val found = findTextMatches(text, query, maxMatches = MAX_INLINE_HIGHLIGHTS_PER_TEXT)
    if (found.ranges.isEmpty()) return AnnotatedString(text)
    val style =
        SpanStyle(
            background = matchBackground,
            color = matchForeground,
            fontWeight = FontWeight.SemiBold,
        )
    return buildAnnotatedString {
        append(text)
        for (range in found.ranges) {
            addStyle(style, range.first, range.last + 1)
        }
    }
}

fun filterTableDataRows(rows: List<List<String>>, query: String): List<List<String>> {
    if (rows.size <= 1) return emptyList()
    val dataRows = rows.subList(1, rows.size)
    if (query.isBlank()) return dataRows
    return dataRows.filter { row -> row.any { cell -> cell.contains(query, ignoreCase = true) } }
}

fun filterZipArchiveGroups(
    groups: List<ZipDirectoryGroup>,
    query: String,
): List<ZipDirectoryGroup> {
    if (query.isBlank()) return groups
    return groups.mapNotNull { group ->
        val matching =
            group.entries.filter { entry ->
                entry.filename.contains(query, ignoreCase = true) ||
                    entry.normalizedPath.contains(query, ignoreCase = true)
            }
        if (matching.isEmpty()) null else group.copy(entries = matching)
    }
}

fun pdfSearchChunks(pageCount: Int, chunkSize: Int = PDF_SEARCH_CHUNK_SIZE): List<IntRange> {
    if (pageCount <= 0 || chunkSize <= 0) return emptyList()
    return buildList {
        var start = 0
        while (start < pageCount) {
            val end = minOf(start + chunkSize - 1, pageCount - 1)
            add(start..end)
            start = end + 1
        }
    }
}

internal data class PdfPageSearchMatches(
    val pageNum: Int,
    val matches: List<PdfSearchMatch>,
)

internal class PdfPageMatchGroup(
    val pageNum: Int,
    val startIndex: Int,
    val matches: List<PdfSearchMatch>,
) {
    val endIndexExclusive: Int
        get() = startIndex + matches.size
}

internal class PdfSearchResults
private constructor(
    private val pageGroups: List<PdfPageMatchGroup>,
    val pageGroupCount: Int,
    val size: Int,
) {
    val lastIndex: Int
        get() = size - 1

    fun isEmpty(): Boolean = size == 0

    fun isNotEmpty(): Boolean = size > 0

    fun matchAt(index: Int): PdfSearchMatch? {
        val group = pageGroupForMatchIndex(index) ?: return null
        return group.matches[index - group.startIndex]
    }

    fun pageGroupForMatchIndex(index: Int): PdfPageMatchGroup? {
        if (index !in 0 until size) return null
        var low = 0
        var high = pageGroupCount - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val group = pageGroups[mid]
            when {
                index < group.startIndex -> high = mid - 1
                index >= group.endIndexExclusive -> low = mid + 1
                else -> return group
            }
        }
        return null
    }

    fun forEachPageGroupInRange(
        startPage: Int,
        endPageInclusive: Int,
        action: (PdfPageMatchGroup) -> Unit,
    ) {
        if (pageGroupCount == 0 || startPage > endPageInclusive) return
        var groupIndex = firstPageGroupAtOrAfter(startPage)
        while (groupIndex < pageGroupCount) {
            val group = pageGroups[groupIndex]
            if (group.pageNum > endPageInclusive) break
            action(group)
            groupIndex += 1
        }
    }

    private fun firstPageGroupAtOrAfter(targetPage: Int): Int {
        var low = 0
        var high = pageGroupCount
        while (low < high) {
            val mid = (low + high) ushr 1
            if (pageGroups[mid].pageNum < targetPage) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PdfSearchResults) return false
        if (size == 0 && other.size == 0) return true
        return pageGroups === other.pageGroups &&
            pageGroupCount == other.pageGroupCount &&
            size == other.size
    }

    override fun hashCode(): Int {
        if (size == 0) return 0
        var result = System.identityHashCode(pageGroups)
        result = 31 * result + pageGroupCount
        result = 31 * result + size
        return result
    }

    companion object {
        val Empty: PdfSearchResults = PdfSearchResults(emptyList(), pageGroupCount = 0, size = 0)

        fun snapshot(
            pageGroups: List<PdfPageMatchGroup>,
            pageGroupCount: Int,
            size: Int,
        ): PdfSearchResults =
            if (size == 0) {
                Empty
            } else {
                PdfSearchResults(
                    pageGroups = pageGroups,
                    pageGroupCount = pageGroupCount,
                    size = size,
                )
            }
    }
}

internal class PdfSearchResultsBuilder {
    private val pageGroups = ArrayList<PdfPageMatchGroup>()
    private var totalMatches = 0
    private var lastPageNum = -1

    fun appendPages(pages: List<PdfPageSearchMatches>): PdfSearchResults {
        for (page in pages) {
            require(page.matches.isNotEmpty()) { "Page ${page.pageNum} matches must not be empty" }
            require(page.pageNum > lastPageNum) {
                "Pages must be appended in ascending order: ${page.pageNum} <= $lastPageNum"
            }
            pageGroups.add(
                PdfPageMatchGroup(
                    pageNum = page.pageNum,
                    startIndex = totalMatches,
                    matches = page.matches,
                ),
            )
            totalMatches += page.matches.size
            lastPageNum = page.pageNum
        }
        return snapshot()
    }

    fun snapshot(): PdfSearchResults =
        PdfSearchResults.snapshot(
            pageGroups = pageGroups,
            pageGroupCount = pageGroups.size,
            size = totalMatches,
        )
}

internal fun collectPdfSearchChunkPages(
    pageRange: IntRange,
    results: SparseArray<List<PageMatchBounds>>,
): List<PdfPageSearchMatches> {
    if (pageRange.isEmpty()) return emptyList()
    return buildList {
        for (page in pageRange) {
            val pageResults = results.get(page) ?: continue
            var pageMatches: ArrayList<PdfSearchMatch>? = null
            for (match in pageResults) {
                if (match.bounds.isNotEmpty()) {
                    if (pageMatches == null) {
                        pageMatches = ArrayList(pageResults.size)
                    }
                    pageMatches.add(PdfSearchMatch(pageNum = page, bounds = match.bounds))
                }
            }
            if (pageMatches != null) {
                add(PdfPageSearchMatches(pageNum = page, matches = pageMatches))
            }
        }
    }
}

internal fun buildScopedPdfHighlights(
    results: PdfSearchResults,
    activeIndex: Int,
    firstVisiblePage: Int,
    visiblePagesCount: Int,
    pageCount: Int,
    matchColor: Int = PdfHighlightMatchColor,
    activeColor: Int = PdfHighlightActiveColor,
): List<Highlight> {
    if (results.isEmpty() || pageCount <= 0) return emptyList()
    val lastPage = (pageCount - 1).toLong()
    val visibleStart = (firstVisiblePage.toLong() - 1L).coerceAtLeast(0L).toInt()
    val visibleEnd =
        (firstVisiblePage.toLong() + visiblePagesCount.coerceAtLeast(1).toLong() + 1L)
            .coerceAtMost(lastPage)
            .toInt()
    val visibleEmpty = visibleStart > visibleEnd
    val activeGroup = results.pageGroupForMatchIndex(activeIndex)
    val activePage = activeGroup?.pageNum
    val activeInVisible =
        !visibleEmpty && activePage != null && activePage in visibleStart..visibleEnd
    val activeBefore = activeGroup?.takeIf {
        !activeInVisible && (visibleEmpty || it.pageNum < visibleStart)
    }
    val activeAfter = activeGroup?.takeIf { !activeInVisible && activeBefore == null }
    return buildList {
        fun appendGroup(group: PdfPageMatchGroup) {
            val baseIndex = group.startIndex
            val matches = group.matches
            for (offset in matches.indices) {
                val color = if (baseIndex + offset == activeIndex) activeColor else matchColor
                val match = matches[offset]
                for (rect in match.bounds) {
                    add(Highlight(PdfRect(match.pageNum, rect), color))
                }
            }
        }

        if (activeBefore != null) appendGroup(activeBefore)
        if (!visibleEmpty) {
            results.forEachPageGroupInRange(visibleStart, visibleEnd) { appendGroup(it) }
        }
        if (activeAfter != null) appendGroup(activeAfter)
    }
}

internal fun pdfMatchCenterPoint(match: PdfSearchMatch): PdfPoint? {
    val rect = match.bounds.firstOrNull() ?: return null
    return PdfPoint(match.pageNum, rect.centerX(), rect.centerY())
}

@Stable
class PreviewFindController {
    private var bindingOwner: Any? = null

    var mode by mutableStateOf<PreviewFindMode?>(null)
        private set

    val canFind: Boolean
        get() = mode != null

    var isOpen by mutableStateOf(false)
        private set

    val queryInput = CommittedSearchInput()

    var committedQuery by mutableStateOf("")
        private set

    var debouncedQuery by mutableStateOf("")
        private set

    var status by mutableStateOf<PreviewFindStatus>(PreviewFindStatus.Idle)
        private set

    var activeMatchIndex by mutableIntStateOf(0)
        private set

    var navigationEpoch by mutableIntStateOf(0)
        private set

    var focusOnOpen by mutableStateOf(false)
        private set

    var pendingRestoreTriggerFocus by mutableStateOf(false)
        private set

    fun bind(owner: Any, findMode: PreviewFindMode) {
        bindingOwner = owner
        mode = findMode
    }

    fun unbind(owner: Any) {
        if (bindingOwner === owner) {
            bindingOwner = null
            if (!isOpen) mode = null
        }
    }

    fun open() {
        if (mode == null) return
        pendingRestoreTriggerFocus = false
        focusOnOpen = true
        isOpen = true
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        focusOnOpen = false
        resetSearchState()
        if (bindingOwner == null) mode = null
        pendingRestoreTriggerFocus = true
    }

    fun disable() {
        bindingOwner = null
        mode = null
        pendingRestoreTriggerFocus = false
        if (!isOpen) return
        isOpen = false
        focusOnOpen = false
        resetSearchState()
    }

    fun consumeOpenFocus() {
        focusOnOpen = false
    }

    fun consumeRestoreTriggerFocus() {
        pendingRestoreTriggerFocus = false
    }

    fun onComposingChange(active: Boolean) = queryInput.onComposingChange(active)

    fun commitQuery(value: String) {
        queryInput.commit(value)
        if (committedQuery == value) return
        committedQuery = value
        if (value.isEmpty()) {
            debouncedQuery = ""
            activeMatchIndex = 0
            status = PreviewFindStatus.Idle
        }
    }

    fun clearQuery() {
        queryInput.clear()
        commitQuery("")
    }

    internal val isComposing: Boolean
        get() = queryInput.state.composition != null

    internal fun applyDebouncedQuery(value: String) {
        if (debouncedQuery == value) return
        debouncedQuery = value
        activeMatchIndex = 0
        if (value.isBlank()) status = PreviewFindStatus.Idle
    }

    internal fun flushDebounce(): Boolean {
        val committed = queryInput.state.committedSearchText() ?: return false
        val previousDebounced = debouncedQuery
        if (committedQuery != committed) {
            commitQuery(committed)
        }
        if (debouncedQuery != committedQuery) {
            applyDebouncedQuery(committedQuery)
        }
        return debouncedQuery != previousDebounced
    }

    fun updateStatus(newStatus: PreviewFindStatus) {
        if (newStatus is PreviewFindStatus.Matches) {
            val clampedIndex =
                if (newStatus.count == 0) 0
                else newStatus.activeIndex.coerceIn(0, newStatus.count - 1)
            activeMatchIndex = clampedIndex
            status =
                if (newStatus.activeIndex == clampedIndex) {
                    newStatus
                } else {
                    newStatus.copy(activeIndex = clampedIndex)
                }
        } else {
            status = newStatus
        }
    }

    fun navigateMatch(forward: Boolean) {
        val current = status as? PreviewFindStatus.Matches ?: return
        if (current.count <= 0) return
        activeMatchIndex = cycleMatchIndex(activeMatchIndex, current.count, forward)
        navigationEpoch += 1
        status = current.copy(activeIndex = activeMatchIndex)
    }

    fun resetSearchState() {
        queryInput.clear()
        committedQuery = ""
        debouncedQuery = ""
        activeMatchIndex = 0
        navigationEpoch = 0
        status = PreviewFindStatus.Idle
    }
}

/**
 * Keeps the active page's [PreviewFindController] alive across overlay pushes (such as archive
 * entry drill-down) while resetting cleanly whenever the pager switches to a different page.
 */
@Stable
class PreviewFindStore {
    private var activeKey: Any? = null
    private var controller: PreviewFindController? = null

    fun controllerFor(pageKey: Any): PreviewFindController {
        val existing = controller
        if (existing != null && activeKey == pageKey) return existing
        val created = PreviewFindController()
        activeKey = pageKey
        controller = created
        return created
    }
}

@Composable
fun rememberPreviewFindController(
    pageKey: Any,
    store: PreviewFindStore? = null,
): PreviewFindController {
    val controller =
        if (store != null) {
            remember(store, pageKey) { store.controllerFor(pageKey) }
        } else {
            remember(pageKey) { PreviewFindController() }
        }
    LaunchedWhileInteractive(controller) {
        snapshotFlow { controller.committedQuery }
            .collectLatest { query ->
                if (query.isEmpty()) {
                    controller.applyDebouncedQuery("")
                } else {
                    delay(PREVIEW_FIND_DEBOUNCE_MS)
                    controller.applyDebouncedQuery(query)
                }
            }
    }
    return controller
}

@Composable
fun DisablePreviewFind(find: PreviewFindController?) {
    LaunchedEffect(find) { find?.disable() }
}

@Composable
fun BindPreviewFindMode(
    find: PreviewFindController?,
    enabled: Boolean,
    mode: PreviewFindMode,
) {
    val owner = remember { Any() }
    LaunchedEffect(find, enabled) {
        if (find != null && !enabled) {
            find.disable()
        }
    }
    DisposableEffect(find, enabled, mode) {
        if (find != null && enabled) {
            find.bind(owner, mode)
        }
        onDispose { find?.unbind(owner) }
    }
}

internal data class SingleTextFindResult(
    val shownText: AnnotatedString,
    val activeRange: IntRange?,
    val navigationKey: Any,
)

private data class SingleTextFindState(
    val text: String,
    val query: String,
    val matches: TextFindMatches,
)

// Plain text and code previews have only syntax spans. Markdown keeps its richer annotations
// through applyTextFindHighlights.
private class SingleTextFindHighlights(
    private val text: String,
    syntax: List<AnnotatedString.Range<SpanStyle>>,
    matches: List<IntRange>,
    matchStyle: SpanStyle,
    private val activeStyle: SpanStyle,
) {
    private val firstMatch = syntax.size
    private val spans =
        ArrayList<AnnotatedString.Range<SpanStyle>>(syntax.size + matches.size).apply {
            addAll(syntax)
            for (range in matches) {
                add(AnnotatedString.Range(matchStyle, range.first, range.last + 1))
            }
        }

    fun withActiveMatch(index: Int): AnnotatedString {
        // AnnotatedString retains this list, so earlier results must keep their own snapshot.
        val result = ArrayList(spans)
        val position = firstMatch + index
        result[position] = spans[position].copy(item = activeStyle)
        return AnnotatedString(text, spanStyles = result)
    }
}

@Composable
internal fun rememberSingleTextFind(
    searchText: String,
    baseText: AnnotatedString,
    active: Boolean,
    find: PreviewFindController?,
    enabled: Boolean = searchText.isNotEmpty(),
    fallbackHighlights: List<IntRange> = emptyList(),
): SingleTextFindResult {
    val colors = MaterialTheme.colorScheme
    val okou = LocalOkouColors.current
    BindPreviewFindMode(
        find = find,
        enabled = active && find != null && enabled,
        mode = PreviewFindMode.NavigateMatches,
    )
    val activeFind = find?.takeIf { active && it.isOpen }
    val findQuery = activeFind?.debouncedQuery.orEmpty()
    var findState by
        remember(searchText) {
            mutableStateOf(SingleTextFindState(searchText, "", TextFindMatches(emptyList())))
        }
    LaunchedEffect(searchText, activeFind, findQuery) {
        if (activeFind == null || findQuery.isBlank()) {
            findState = SingleTextFindState(searchText, "", TextFindMatches(emptyList()))
            activeFind?.updateStatus(PreviewFindStatus.Idle)
            return@LaunchedEffect
        }
        val found =
            withContext(Dispatchers.Default) { findTextMatchesSuspend(searchText, findQuery) }
        if (!activeFind.isOpen || activeFind.debouncedQuery != findQuery) return@LaunchedEffect
        findState = SingleTextFindState(searchText, findQuery, found)
        val activeIdx =
            if (found.ranges.isEmpty()) 0
            else activeFind.activeMatchIndex.coerceIn(0, found.ranges.lastIndex)
        activeFind.updateStatus(
            PreviewFindStatus.Matches(
                activeIndex = activeIdx,
                count = found.ranges.size,
                hasMore = found.hasMore,
            ),
        )
    }
    val currentMatches =
        when {
            activeFind != null && findState.text == searchText && findState.query == findQuery ->
                findState.matches.ranges
            activeFind == null -> fallbackHighlights
            else -> emptyList()
        }
    val activeMatchIndex = if (activeFind != null) activeFind.activeMatchIndex else -1
    val shownText =
        if (activeMatchIndex in currentMatches.indices) {
            val highlights =
                remember(baseText, findQuery, currentMatches, colors, okou) {
                    SingleTextFindHighlights(
                        text = baseText.text,
                        syntax = baseText.spanStyles,
                        matches = currentMatches,
                        matchStyle =
                            SpanStyle(
                                background = colors.secondaryContainer,
                                color = colors.onSecondaryContainer,
                            ),
                        activeStyle =
                            SpanStyle(
                                background = okou.primaryAction,
                                color = okou.primaryActionLabel,
                            ),
                    )
                }
            remember(highlights, activeMatchIndex) { highlights.withActiveMatch(activeMatchIndex) }
        } else {
            remember(baseText, currentMatches, colors, okou) {
                applyTextFindHighlights(
                    base = baseText,
                    matches = currentMatches,
                    activeIndex = -1,
                    matchBackground = colors.secondaryContainer,
                    matchForeground = colors.onSecondaryContainer,
                    activeBackground = okou.primaryAction,
                    activeForeground = okou.primaryActionLabel,
                )
            }
        }
    val activeRange =
        if (activeFind != null && currentMatches.isNotEmpty()) {
            currentMatches.getOrNull(activeMatchIndex.coerceIn(0, currentMatches.lastIndex))
        } else null
    val navigationKey: Any = Triple(findQuery, activeMatchIndex, activeFind?.navigationEpoch ?: 0)
    return SingleTextFindResult(
        shownText = shownText,
        activeRange = activeRange,
        navigationKey = navigationKey,
    )
}

@Composable
fun BringTextRangeIntoView(
    bringIntoView: BringIntoViewRequester,
    textLayout: TextLayoutResult?,
    activeRange: IntRange?,
    navigationKey: Any?,
    viewportHeightPx: Int? = null,
) {
    val density = LocalDensity.current
    var lastBroughtKey by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(textLayout, activeRange, navigationKey) {
        val range = activeRange
        if (range == null) {
            lastBroughtKey = null
            return@LaunchedEffect
        }
        val layout = textLayout ?: return@LaunchedEffect
        if (lastBroughtKey == navigationKey) return@LaunchedEffect
        val textLength = layout.layoutInput.text.length
        if (textLength <= 0 || range.first !in 0 until textLength) return@LaunchedEffect
        val endOffset = range.last.coerceIn(range.first, textLength - 1)
        val startBox = layout.getBoundingBox(range.first)
        val endBox = layout.getBoundingBox(endOffset)
        val targetBox =
            if (startBox.top == endBox.top) {
                Rect(
                    left = minOf(startBox.left, endBox.left),
                    top = minOf(startBox.top, endBox.top),
                    right = maxOf(startBox.right, endBox.right),
                    bottom = maxOf(startBox.bottom, endBox.bottom),
                )
            } else {
                startBox
            }
        val horizontalPad = with(density) { 24.dp.toPx() }
        val verticalPad = with(density) { 48.dp.toPx() }
        val maxW = layout.size.width.toFloat().coerceAtLeast(targetBox.right)
        val maxH = layout.size.height.toFloat().coerceAtLeast(targetBox.bottom)
        // A hunk starts at its header. Reserve the reading area below it for the edits.
        val top =
            if (viewportHeightPx != null) layout.getLineTop(layout.getLineForOffset(range.first))
            else (targetBox.top - verticalPad).coerceAtLeast(0f)
        val bottom =
            if (viewportHeightPx != null) top + viewportHeightPx else targetBox.bottom + verticalPad
        val padded =
            Rect(
                left = (targetBox.left - horizontalPad).coerceAtLeast(0f),
                top = top,
                right = (targetBox.right + horizontalPad).coerceAtMost(maxW),
                bottom = bottom.coerceAtMost(maxH),
            )
        bringIntoView.bringIntoView(padded)
        lastBroughtKey = navigationKey
    }
}

@Composable
fun PreviewFindToolbarHost(
    find: PreviewFindController,
    wide: Boolean,
    expanded: Boolean,
    wideDetailInset: Boolean,
    resetKey: Any? = null,
    toolbar: @Composable (onFind: (() -> Unit)?) -> Unit,
) {
    val onFind = if (find.canFind) find::open else null
    Box(Modifier.fillMaxWidth().contentFade(target = find.isOpen, resetKey = resetKey)) {
        if (find.isOpen && find.mode != null) {
            PreviewFindBar(
                controller = find,
                wide = wide,
                expanded = expanded,
                wideDetailInset = wideDetailInset,
            )
        } else {
            toolbar(onFind)
        }
    }
}

@Composable
fun PreviewFindBar(
    controller: PreviewFindController,
    wide: Boolean,
    expanded: Boolean,
    wideDetailInset: Boolean,
    modifier: Modifier = Modifier,
) {
    val mode = controller.mode ?: return
    val isNavigateMode = mode == PreviewFindMode.NavigateMatches
    val inputFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val interactive = LocalDestinationInteractive.current
    val locale = LocalLocale.current.platformLocale
    val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val colors = MaterialTheme.colorScheme

    key(wide && expanded) {
        LiveDestinationBackHandler(enabled = controller.isOpen, onBack = controller::close)
    }
    ObserveCommittedSearchInput(
        controller.queryInput.state,
        controller::onComposingChange,
        controller::commitQuery,
    )
    LaunchedWhenInteractive(controller, controller.focusOnOpen) {
        if (controller.focusOnOpen && inputFocus.requestFocus()) {
            controller.consumeOpenFocus()
            keyboard?.show()
        }
    }

    val hint =
        stringResource(
            when (mode) {
                PreviewFindMode.NavigateMatches -> R.string.artifact_find_hint
                PreviewFindMode.FilterFiles -> R.string.artifact_find_filter_files_hint
                PreviewFindMode.FilterRows -> R.string.artifact_find_filter_rows_hint
            },
        )
    val closeLabel = stringResource(R.string.artifact_find_close)
    val hasQuery = controller.debouncedQuery.isNotBlank()
    val status = controller.status
    val statusText: String? =
        if (!hasQuery) {
            null
        } else {
            when (status) {
                PreviewFindStatus.Idle -> null
                PreviewFindStatus.Searching -> stringResource(R.string.artifact_find_searching)
                is PreviewFindStatus.Matches ->
                    when {
                        status.searching && status.count == 0 ->
                            stringResource(R.string.artifact_find_searching)
                        status.count == 0 ->
                            stringResource(
                                R.string.artifact_find_count,
                                numberFormat.format(0),
                                numberFormat.format(0),
                            )
                        status.hasMore ->
                            stringResource(
                                R.string.artifact_find_count_capped,
                                numberFormat.format(status.activeIndex + 1),
                                numberFormat.format(status.count),
                            )
                        else ->
                            stringResource(
                                R.string.artifact_find_count,
                                numberFormat.format(status.activeIndex + 1),
                                numberFormat.format(status.count),
                            )
                    }
                is PreviewFindStatus.Filtered ->
                    stringResource(
                        R.string.artifact_find_count,
                        numberFormat.format(status.matched),
                        numberFormat.format(status.total),
                    )
            }
        }
    val announcement: String? =
        if (!hasQuery) {
            null
        } else {
            when (status) {
                PreviewFindStatus.Idle -> null
                PreviewFindStatus.Searching -> stringResource(R.string.artifact_find_searching)
                is PreviewFindStatus.Matches ->
                    when {
                        status.searching && status.count == 0 ->
                            stringResource(R.string.artifact_find_searching)
                        status.count == 0 -> stringResource(R.string.artifact_find_no_matches)
                        status.hasMore ->
                            stringResource(
                                R.string.artifact_find_match_position_capped,
                                numberFormat.format(status.activeIndex + 1),
                                numberFormat.format(status.count),
                            )
                        else ->
                            stringResource(
                                R.string.artifact_find_match_position,
                                numberFormat.format(status.activeIndex + 1),
                                numberFormat.format(status.count),
                            )
                    }
                is PreviewFindStatus.Filtered ->
                    when (mode) {
                        PreviewFindMode.FilterFiles ->
                            if (status.matched == 0) {
                                stringResource(R.string.artifact_find_no_matching_files)
                            } else {
                                pluralStringResource(
                                    R.plurals.artifact_find_filtered_files,
                                    status.total,
                                    status.matched,
                                    status.total,
                                )
                            }
                        PreviewFindMode.FilterRows ->
                            if (status.matched == 0) {
                                stringResource(R.string.artifact_find_no_matching_rows)
                            } else {
                                pluralStringResource(
                                    R.plurals.artifact_find_filtered_rows,
                                    status.total,
                                    status.matched,
                                    status.total,
                                )
                            }
                        PreviewFindMode.NavigateMatches -> null
                    }
            }
        }

    val navEnabled =
        isNavigateMode && hasQuery && (status as? PreviewFindStatus.Matches)?.count.orZero() > 0
    val counterStyle =
        MaterialTheme.typography.bodyMedium.copy(
            fontFeatureSettings = "tnum",
            color = colors.onSurfaceVariant,
        )
    val horizontalInset = if (wide && !expanded && wideDetailInset) 28.dp else 12.dp
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val searchingSample = stringResource(R.string.artifact_find_searching)
    val maxCountSamples =
        if (isNavigateMode) {
            val maxMatch = numberFormat.format(MAX_PREVIEW_TEXT_MATCHES)
            listOf(
                stringResource(R.string.artifact_find_count, maxMatch, maxMatch),
                stringResource(R.string.artifact_find_count_capped, maxMatch, maxMatch),
                searchingSample,
            )
        } else {
            val maxFiltered = numberFormat.format(MAX_ZIP_ENTRIES)
            listOf(stringResource(R.string.artifact_find_count, maxFiltered, maxFiltered))
        }
    val reservedCounterWidth =
        remember(measurer, counterStyle, density, maxCountSamples) {
            val maxPx = maxCountSamples.maxOf { measurer.measure(it, counterStyle).size.width }
            with(density) { maxPx.toDp() }
        }

    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (!interactive || event.key != Key.Escape) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyUp && !event.nativeKeyEvent.isCanceled) {
                        controller.close()
                    }
                    true
                }
                .testTag("artifact_find_bar"),
        color = colors.surface,
    ) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            BoxWithConstraints(
                Modifier.widthIn(max = PreviewFindBarMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = horizontalInset, vertical = 8.dp),
            ) {
                val trailingReserved =
                    if (isNavigateMode) {
                        PreviewFindCounterGap +
                            reservedCounterWidth +
                            PreviewFindCompactGap +
                            PreviewFindButtonSize * 2 +
                            PreviewFindCompactGap
                    } else {
                        PreviewFindCounterGap + reservedCounterWidth
                    }
                val singleRowPillWidth =
                    maxWidth - PreviewFindButtonSize - PreviewFindCompactGap - trailingReserved
                val twoRow = singleRowPillWidth < PreviewFindBarMinPillWidth

                val searchInput: @Composable (Modifier) -> Unit = { fieldModifier ->
                    Box(fieldModifier) {
                        WorkspaceSearchInput(
                            state = controller.queryInput.state,
                            label = hint,
                            onClear = searchClearAction(inputFocus, controller::clearQuery),
                            onSearchAction = {
                                if (!controller.isComposing && !controller.flushDebounce()) {
                                    if (isNavigateMode && navEnabled) {
                                        controller.navigateMatch(forward = true)
                                    } else {
                                        keyboard?.hide()
                                    }
                                }
                            },
                            modifier =
                                Modifier.focusRequester(inputFocus)
                                    .semantics {
                                        if (interactive && announcement != null) {
                                            stateDescription = announcement
                                            liveRegion = LiveRegionMode.Polite
                                        }
                                    }
                                    .testTag("artifact_find_input"),
                        )
                    }
                }

                val counterText: @Composable (Modifier) -> Unit = { counterModifier ->
                    if (statusText != null) {
                        Text(
                            text = statusText,
                            modifier = counterModifier.testTag("artifact_find_count"),
                            style = counterStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                val navButtons: @Composable () -> Unit = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(PreviewFindCompactGap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FindNavigationButton(
                            icon = R.drawable.okou_ic_keyboard_arrow_up,
                            label = R.string.artifact_find_previous,
                            enabled = navEnabled,
                            tag = "artifact_find_prev",
                            onClick = { controller.navigateMatch(forward = false) },
                        )
                        FindNavigationButton(
                            icon = R.drawable.okou_ic_keyboard_arrow_down,
                            label = R.string.artifact_find_next,
                            enabled = navEnabled,
                            tag = "artifact_find_next",
                            onClick = { controller.navigateMatch(forward = true) },
                        )
                    }
                }

                if (!twoRow) {
                    Row(
                        Modifier.fillMaxWidth()
                            .heightIn(min = PreviewFindButtonSize)
                            .testTag("artifact_find_bar_single_row"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WorkspaceSearchBackButton(onBack = controller::close, label = closeLabel)
                        Spacer(Modifier.width(PreviewFindCompactGap))
                        searchInput(Modifier.weight(1f))
                        if (statusText != null) {
                            Spacer(Modifier.width(PreviewFindCounterGap))
                            counterText(Modifier)
                        }
                        if (isNavigateMode) {
                            Spacer(Modifier.width(PreviewFindCompactGap))
                            navButtons()
                        }
                    }
                } else {
                    Column(
                        Modifier.fillMaxWidth().testTag("artifact_find_bar_two_row"),
                        verticalArrangement = Arrangement.spacedBy(PreviewFindCompactGap),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = PreviewFindButtonSize),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            WorkspaceSearchBackButton(
                                onBack = controller::close,
                                label = closeLabel,
                            )
                            Spacer(Modifier.width(PreviewFindCompactGap))
                            searchInput(Modifier.weight(1f))
                        }
                        if (isNavigateMode || statusText != null) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .heightIn(
                                        min = if (isNavigateMode) PreviewFindButtonSize else 24.dp,
                                    )
                                    .padding(start = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    counterText(Modifier)
                                }
                                if (isNavigateMode) {
                                    Spacer(Modifier.width(PreviewFindCompactGap))
                                    navButtons()
                                }
                            }
                        }
                    }
                }
            }
            HorizontalDivider(thickness = OkouSpace.hairline, color = colors.outlineVariant)
        }
    }
}

@Composable
private fun FindNavigationButton(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    enabled: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        modifier = Modifier.testTag(tag),
    ) {
        Icon(
            painterResource(icon),
            stringResource(label),
            Modifier.size(OkouIconSize.large),
        )
    }
}

private fun Int?.orZero(): Int = this ?: 0
