package ai.okou.android.artifacts

import ai.okou.android.chat.ConversationMathAnnotation
import ai.okou.android.chat.MarkdownFind
import ai.okou.android.chat.MarkdownFindDecoration
import ai.okou.android.designsystem.foundations.okouBrandColorScheme
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

internal class MarkdownFindRun(val path: String, val text: AnnotatedString) {
    var highlight by mutableStateOf<MarkdownHighlight?>(null)
}

internal class MarkdownHighlight(val text: AnnotatedString, val activeRange: IntRange? = null)

internal class MarkdownRunMatches(
    val run: MarkdownFindRun,
    val firstIndex: Int,
    val ranges: List<IntRange>,
) {
    fun highlight(colors: ColorScheme, index: Int = -1): MarkdownHighlight {
        val local = index - firstIndex
        return MarkdownHighlight(
            applyTextFindHighlights(
                base = run.text,
                matches = ranges,
                activeIndex = local,
                matchBackground = colors.secondaryContainer,
                matchForeground = colors.onSecondaryContainer,
                activeBackground = colors.primary,
                activeForeground = colors.onPrimary,
            ),
            ranges.getOrNull(local),
        )
    }
}

internal class MarkdownMatches(
    val runs: List<MarkdownRunMatches>,
    val count: Int,
    val hasMore: Boolean,
)

// Table and math text can be composed later than the following paragraph. Sort the
// numeric path components once per run, including the offset of any split around an image.
internal fun orderMarkdownRuns(runs: Collection<MarkdownFindRun>): List<MarkdownFindRun> =
    runs
        .map { run ->
            run to run.path.split('/').joinToString("") { it.padStart(10, '0') }
        }
        .sortedBy { it.second }
        .map { it.first }

internal suspend fun findMarkdownMatches(
    orderedRuns: List<MarkdownFindRun>,
    query: String,
): MarkdownMatches {
    val results = mutableListOf<MarkdownRunMatches>()
    var count = 0
    val context = currentCoroutineContext()
    for (run in orderedRuns) {
        context.ensureActive()
        val text = run.text
        val formulas = text.getStringAnnotations(ConversationMathAnnotation, 0, text.length)
        val first = count
        val ranges = mutableListOf<IntRange>()
        var start = 0
        // Search each side independently so a hit cannot include or straddle a formula.
        for (part in 0..formulas.size) {
            val end = formulas.getOrNull(part)?.start ?: text.length
            val found =
                findTextMatchesSuspend(
                    text.text.substring(start, end),
                    query,
                    maxMatches = MAX_PREVIEW_TEXT_MATCHES - count + 1,
                )
            for (range in found.ranges) {
                if (count == MAX_PREVIEW_TEXT_MATCHES) {
                    if (ranges.isNotEmpty()) results.add(MarkdownRunMatches(run, first, ranges))
                    return MarkdownMatches(results, count, hasMore = true)
                }
                ranges.add((range.first + start)..(range.last + start))
                count++
            }
            start = formulas.getOrNull(part)?.end ?: text.length
        }
        if (ranges.isNotEmpty()) results.add(MarkdownRunMatches(run, first, ranges))
    }
    return MarkdownMatches(results, count, hasMore = false)
}

private class MarkdownFindSession : MarkdownFind {
    val runs = mutableStateMapOf<String, MarkdownFindRun>()

    @Composable
    override fun decorate(path: String, text: AnnotatedString): MarkdownFindDecoration? {
        val run = remember(this, path, text) { MarkdownFindRun(path, text) }
        DisposableEffect(run) {
            runs[path] = run
            onDispose { runs.remove(path) }
        }
        val highlight = run.highlight ?: return null
        val requester = remember { BringIntoViewRequester() }
        val layout = remember(run) { mutableStateOf<TextLayoutResult?>(null) }
        if (highlight.activeRange != null) {
            BringMarkdownMatchIntoView(requester, layout, highlight)
        }
        return remember(highlight, requester, layout) {
            MarkdownFindDecoration(highlight.text, Modifier.bringIntoViewRequester(requester)) {
                layout.value = it
            }
        }
    }
}

// Read layout in its own restart scope. Recreating the layout callback during composition of
// linked text invalidates measurement and can keep the text measuring itself indefinitely.
@Composable
private fun BringMarkdownMatchIntoView(
    requester: BringIntoViewRequester,
    layout: State<TextLayoutResult?>,
    highlight: MarkdownHighlight,
) {
    BringTextRangeIntoView(
        requester,
        layout.value,
        highlight.activeRange,
        navigationKey = highlight,
    )
}

@Composable
internal fun rememberMarkdownFind(
    document: ArtifactMarkdownContent,
    controller: PreviewFindController?,
): MarkdownFind? {
    if (controller == null) return null
    val session = remember(document, controller) { MarkdownFindSession() }
    // The active match is the brand amber with an ink label, as the filled primary commit.
    val colors = okouBrandColorScheme()
    LaunchedEffect(session, colors) {
        snapshotFlow { session.runs.toMap() }
            .collectLatest { runs ->
                val ordered = withContext(Dispatchers.Default) { orderMarkdownRuns(runs.values) }
                snapshotFlow { controller.debouncedQuery }
                    .collectLatest { query ->
                        if (query.isBlank()) {
                            controller.updateStatus(PreviewFindStatus.Idle)
                        } else {
                            showMarkdownMatches(ordered, query, controller, colors)
                        }
                    }
            }
    }
    return session
}

private suspend fun showMarkdownMatches(
    ordered: List<MarkdownFindRun>,
    query: String,
    controller: PreviewFindController,
    colors: ColorScheme,
) {
    val matches = withContext(Dispatchers.Default) { findMarkdownMatches(ordered, query) }
    val inactive =
        withContext(Dispatchers.Default) {
            matches.runs.associateWith {
                currentCoroutineContext().ensureActive()
                it.highlight(colors)
            }
        }
    controller.updateStatus(
        PreviewFindStatus.Matches(controller.activeMatchIndex, matches.count, matches.hasMore),
    )
    if (matches.count == 0) return
    inactive.forEach { (hit, highlight) -> hit.run.highlight = highlight }
    try {
        var previous: MarkdownRunMatches? = null
        snapshotFlow { controller.activeMatchIndex to controller.navigationEpoch }
            .collectLatest { (index, _) ->
                val hit = matches.runs.last { it.firstIndex <= index }
                val active = withContext(Dispatchers.Default) { hit.highlight(colors, index) }
                previous?.let { it.run.highlight = inactive.getValue(it) }
                hit.run.highlight = active
                previous = hit
            }
    } finally {
        matches.runs.forEach { it.run.highlight = null }
    }
}
