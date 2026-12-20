package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LatestCopyJob
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.chat.ConversationBlockHeader
import ai.okou.android.chat.codeHighlight
import ai.okou.android.chat.pagerAwareHorizontalScroll
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val StructuredTableHorizontalPadding = 12.dp
internal val StructuredTableCellPadding =
    PaddingValues(horizontal = StructuredTableHorizontalPadding, vertical = 8.dp)
private val StructuredTableMinimumColumnWidth = 64.dp
private val StructuredTableMaximumColumnWidth = 240.dp

@Composable
fun ArtifactStructuredTextPreview(
    structured: ArtifactStructuredText,
    onCopyFeedback: ((CopyFeedbackNotice) -> Unit)?,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    find: PreviewFindController? = null,
) {
    when (structured) {
        is ArtifactStructuredText.Table ->
            ArtifactTablePreview(
                table = structured,
                onCopyFeedback = onCopyFeedback,
                modifier = modifier,
                active = active,
                find = find,
            )
        is ArtifactStructuredText.FormattedJson ->
            ArtifactCodePreview(
                label = "JSON",
                language = "json",
                displayText = structured.formatted,
                copyText = structured.formatted,
                previewTag = "artifact_json_preview",
                sourceTag = "artifact_json_source",
                onCopyFeedback = onCopyFeedback,
                modifier = modifier,
                active = active,
                find = find,
            )
        is ArtifactStructuredText.Code ->
            ArtifactCodePreview(
                label = structured.label,
                language = structured.language,
                displayText = structured.displayText,
                copyText = structured.copyText,
                previewTag = "artifact_code_preview",
                sourceTag = "artifact_code_source",
                onCopyFeedback = onCopyFeedback,
                modifier = modifier,
                active = active,
                find = find,
            )
    }
}

private data class TableDisplayState(
    val query: String,
    val sort: TableSortState?,
    val rows: List<List<String>>,
)

private data class CodeTextFindState(val query: String, val matches: TextFindMatches)

@Composable
private fun ArtifactTablePreview(
    table: ArtifactStructuredText.Table,
    onCopyFeedback: ((CopyFeedbackNotice) -> Unit)?,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    find: PreviewFindController? = null,
) {
    val rows = table.rows
    if (rows.firstOrNull().isNullOrEmpty()) return
    val colors = MaterialTheme.colorScheme
    val interactiveActive = active && LocalDestinationInteractive.current
    val totalDataRows = (rows.size - 1).coerceAtLeast(0)
    val hasSortableRows = totalDataRows > 1
    BindPreviewFindMode(
        find = find,
        enabled = active && find != null && totalDataRows > 0,
        mode = PreviewFindMode.FilterRows,
    )
    val activeFind = find?.takeIf { active && it.isOpen }
    val filterQuery = activeFind?.debouncedQuery.orEmpty()
    val allDataRows = remember(rows) { rows.drop(1) }
    var sortState by remember(rows) { mutableStateOf<TableSortState?>(null) }
    var displayState by remember(rows) { mutableStateOf(TableDisplayState("", null, allDataRows)) }
    LaunchedEffect(rows, allDataRows, activeFind, filterQuery, sortState, totalDataRows) {
        val hasQuery = activeFind != null && filterQuery.isNotBlank()
        if (!hasQuery && sortState == null) {
            displayState = TableDisplayState("", null, allDataRows)
            activeFind?.updateStatus(PreviewFindStatus.Idle)
            return@LaunchedEffect
        }
        val effectiveQuery = if (hasQuery) filterQuery else ""
        val processed =
            withContext(Dispatchers.Default) {
                filterAndSortCsvTableRows(rows, effectiveQuery, sortState)
            }
        displayState = TableDisplayState(effectiveQuery, sortState, processed)
        if (hasQuery) {
            activeFind.updateStatus(
                PreviewFindStatus.Filtered(matched = processed.size, total = totalDataRows),
            )
        } else {
            activeFind?.updateStatus(PreviewFindStatus.Idle)
        }
    }
    val displayedDataRows = displayState.rows
    val activeHighlightQuery =
        if (activeFind != null && displayState.query == filterQuery) filterQuery else ""
    val copy =
        rememberStructuredCopyAction(
            text = { table.toClipboardTsv() },
            copiedMessage = UiR.string.conversation_table_copied,
            failedMessage = UiR.string.conversation_table_copy_failed,
            onFeedback = onCopyFeedback,
        )
    val horizontalScroll = rememberScrollState()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val widths =
            structuredTableColumnWidths(
                rows = rows,
                available = maxWidth,
                headerExtraWidth = if (hasSortableRows) TableHeaderSortIndicatorWidth else 0.dp,
            )
        val gridWidth = widths.fold(0.dp, Dp::plus)
        val headerRow = rows.first()
        val emptyFilter =
            filterQuery.isNotBlank() &&
                displayState.query == filterQuery &&
                displayedDataRows.isEmpty()
        Surface(
            modifier = Modifier.width(minOf(gridWidth, maxWidth)).testTag("artifact_csv_table"),
            shape = RoundedCornerShape(12.dp),
            color = colors.background,
            contentColor = colors.onSurface,
            border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            Column {
                DisableSelection {
                    ConversationBlockHeader(
                        label = table.formatLabel,
                        copyLabel = UiR.string.conversation_table_copy,
                        onCopy = copy,
                    )
                }
                Column(
                    Modifier.pagerAwareHorizontalScroll(horizontalScroll)
                        .width(gridWidth)
                        .testTag("artifact_csv_table_grid"),
                ) {
                    val bodyStyle = MaterialTheme.typography.bodyMedium
                    val numberStyle = bodyStyle.copy(fontFeatureSettings = "tnum")
                    val headerStyle = bodyStyle.copy(fontWeight = FontWeight.SemiBold)
                    DisableSelection {
                        Row(
                            Modifier.height(IntrinsicSize.Min)
                                .background(colors.surfaceContainerHigh)
                                .testTag("artifact_csv_table_header"),
                        ) {
                            for ((column, value) in headerRow.withIndex()) {
                                TableColumnHeaderCell(
                                    title = value,
                                    width = widths[column],
                                    sortDirection = sortState.directionFor(column),
                                    hasSortableRows = hasSortableRows,
                                    interactive = interactiveActive,
                                    style = headerStyle,
                                    onToggleSort = { sortState = sortState.toggleColumn(column) },
                                    testTag = "artifact_csv_header_$column",
                                )
                            }
                        }
                    }
                    for ((dataIndex, row) in displayedDataRows.withIndex()) {
                        HorizontalDivider(color = colors.outlineVariant)
                        Row(
                            if (dataIndex % 2 == 1) Modifier.background(colors.surfaceContainerLow)
                            else Modifier,
                        ) {
                            for ((column, value) in row.withIndex()) {
                                val cellModifier =
                                    Modifier.width(widths[column])
                                        .padding(StructuredTableCellPadding)
                                val cellStyle =
                                    if (isNumericTableCell(value)) numberStyle else bodyStyle
                                if (activeHighlightQuery.isBlank()) {
                                    Text(text = value, modifier = cellModifier, style = cellStyle)
                                } else {
                                    val highlightedCell =
                                        remember(
                                            value,
                                            activeHighlightQuery,
                                            colors.secondaryContainer,
                                            colors.onSecondaryContainer,
                                        ) {
                                            highlightInlineMatches(
                                                value,
                                                activeHighlightQuery,
                                                colors.secondaryContainer,
                                                colors.onSecondaryContainer,
                                            )
                                        }
                                    Text(
                                        text = highlightedCell,
                                        modifier = cellModifier,
                                        style = cellStyle,
                                    )
                                }
                            }
                        }
                    }
                }
                if (emptyFilter) {
                    HorizontalDivider(color = colors.outlineVariant)
                    DisableSelection {
                        Text(
                            text = stringResource(R.string.artifact_find_no_matching_rows),
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 20.dp)
                                    .then(
                                        if (interactiveActive) {
                                            Modifier.semantics {
                                                liveRegion = LiveRegionMode.Polite
                                            }
                                        } else Modifier,
                                    )
                                    .testTag("artifact_csv_empty_filter"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

private data class HighlightedCode(
    val language: String,
    val colors: ColorScheme,
    val background: Color,
    val text: AnnotatedString,
)

@Composable
private fun ArtifactCodePreview(
    label: String,
    language: String,
    displayText: String,
    copyText: String,
    previewTag: String,
    sourceTag: String,
    onCopyFeedback: ((CopyFeedbackNotice) -> Unit)?,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    find: PreviewFindController? = null,
) {
    val colors = MaterialTheme.colorScheme
    val background = colors.surfaceContainerLow
    BindPreviewFindMode(
        find = find,
        enabled = active && find != null && displayText.isNotEmpty(),
        mode = PreviewFindMode.NavigateMatches,
    )
    val activeFind = find?.takeIf { active && it.isOpen }
    val findQuery = activeFind?.debouncedQuery.orEmpty()
    var findState by
        remember(displayText) {
            mutableStateOf(CodeTextFindState("", TextFindMatches(emptyList())))
        }
    LaunchedEffect(displayText, activeFind, findQuery) {
        if (activeFind == null || findQuery.isBlank()) {
            findState = CodeTextFindState("", TextFindMatches(emptyList()))
            activeFind?.updateStatus(PreviewFindStatus.Idle)
            return@LaunchedEffect
        }
        val found =
            withContext(Dispatchers.Default) { findTextMatchesSuspend(displayText, findQuery) }
        findState = CodeTextFindState(findQuery, found)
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
    val copy =
        rememberStructuredCopyAction(
            text = { copyText },
            copiedMessage = UiR.string.conversation_code_copied,
            failedMessage = UiR.string.conversation_code_copy_failed,
            onFeedback = onCopyFeedback,
        )
    val horizontalScroll = rememberScrollState()
    val highlighted by
        produceState(
            initialValue =
                HighlightedCode(language, colors, background, AnnotatedString(displayText)),
            displayText,
            language,
            colors,
            background,
        ) {
            value =
                HighlightedCode(
                    language = language,
                    colors = colors,
                    background = background,
                    text =
                        withContext(Dispatchers.Default) {
                            codeHighlight(displayText, language, colors, background)
                        },
                )
        }
    val baseText =
        if (
            highlighted.language == language &&
                highlighted.colors == colors &&
                highlighted.background == background &&
                highlighted.text.text == displayText
        ) {
            highlighted.text
        } else {
            AnnotatedString(displayText)
        }
    val currentMatches =
        if (activeFind != null && findState.query == findQuery) findState.matches.ranges
        else emptyList()
    val activeMatchIndex = activeFind?.activeMatchIndex ?: 0
    val shownText =
        remember(baseText, currentMatches, activeMatchIndex, colors) {
            if (currentMatches.isEmpty()) {
                baseText
            } else {
                applyTextFindHighlights(
                    base = baseText,
                    matches = currentMatches,
                    activeIndex = activeMatchIndex,
                    matchBackground = colors.secondaryContainer,
                    matchForeground = colors.onSecondaryContainer,
                    activeBackground = colors.primary,
                    activeForeground = colors.onPrimary,
                )
            }
        }
    val bringIntoView = remember { BringIntoViewRequester() }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val activeRange =
        if (currentMatches.isNotEmpty()) {
            currentMatches.getOrNull(activeMatchIndex.coerceIn(0, currentMatches.lastIndex))
        } else null
    BringTextRangeIntoView(
        bringIntoView = bringIntoView,
        textLayout = textLayout,
        activeRange = activeRange,
        navigationKey = Triple(findQuery, activeMatchIndex, activeFind?.navigationEpoch ?: 0),
    )
    Surface(
        modifier = modifier.fillMaxWidth().testTag(previewTag),
        shape = MaterialTheme.shapes.medium,
        color = background,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column {
            DisableSelection {
                ConversationBlockHeader(
                    label = label,
                    copyLabel = UiR.string.conversation_code_copy,
                    onCopy = copy,
                )
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box(
                    Modifier.fillMaxWidth()
                        .pagerAwareHorizontalScroll(horizontalScroll)
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                        .testTag(sourceTag),
                ) {
                    Text(
                        text = shownText,
                        modifier = Modifier.bringIntoViewRequester(bringIntoView),
                        softWrap = false,
                        onTextLayout = { textLayout = it },
                        style =
                            MaterialTheme.typography.bodyMedium.copy(
                                color = colors.onSurface,
                                fontFamily = FontFamily.Monospace,
                                textDirection = TextDirection.Ltr,
                                textAlign = TextAlign.Start,
                            ),
                    )
                }
            }
        }
    }
}

@Composable
internal fun rememberStructuredCopyAction(
    text: () -> String,
    @StringRes copiedMessage: Int,
    @StringRes failedMessage: Int,
    onFeedback: ((CopyFeedbackNotice) -> Unit)?,
): () -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copyJob = remember { LatestCopyJob() }
    val latestInteractive by rememberUpdatedState(LocalDestinationInteractive.current)
    val latestText by rememberUpdatedState(text)
    val latestFeedback by rememberUpdatedState(onFeedback)
    return {
        if (latestInteractive) {
            copyJob.launch(scope) {
                val payload = withContext(Dispatchers.Default) { latestText() }
                clipboard.copyPlainTextWithFeedback(payload, copiedMessage, failedMessage)?.let {
                    notice ->
                    latestFeedback?.invoke(notice)
                }
            }
        }
    }
}

@Composable
internal fun structuredTableColumnWidths(
    rows: List<List<String>>,
    available: Dp,
    headerExtraWidth: Dp = 0.dp,
): List<Dp> {
    val measurer = rememberTextMeasurer()
    val body = MaterialTheme.typography.bodyMedium
    val density = LocalDensity.current
    return remember(rows, measurer, body, density, available, headerExtraWidth) {
        with(density) {
            val headerStyle = body.copy(fontWeight = FontWeight.SemiBold)
            // Modifier.padding rounds each side separately.
            val padding = StructuredTableHorizontalPadding.roundToPx() * 2
            val maxTextPx =
                (StructuredTableMaximumColumnWidth.roundToPx() - padding).coerceAtLeast(1)
            val constraints = Constraints(maxWidth = maxTextPx)
            fun measureCell(text: String, style: TextStyle, extraWidth: Dp = 0.dp): Dp {
                if (text.isEmpty()) return extraWidth
                if (text.length > 96) return StructuredTableMaximumColumnWidth
                val textWidth = measurer.measure(text, style, constraints = constraints).size.width
                return (textWidth + padding).toDp() + extraWidth
            }
            // Bound extra text layout to the header and one body sample per column.
            val preferred =
                rows.first().mapIndexed { column, header ->
                    var longest = ""
                    for (index in 1 until rows.size) {
                        val candidate = rows[index][column]
                        if (candidate.length > longest.length) longest = candidate
                    }
                    maxOf(
                            measureCell(header, headerStyle, headerExtraWidth),
                            measureCell(longest, body),
                        )
                        .coerceIn(
                            StructuredTableMinimumColumnWidth,
                            StructuredTableMaximumColumnWidth,
                        )
                }
            val total = preferred.fold(0.dp, Dp::plus)
            val widest = preferred.max()
            val scale =
                if (total > 0.dp && widest > 0.dp) {
                    (available / total).coerceIn(
                        1f,
                        (StructuredTableMaximumColumnWidth / widest).coerceAtLeast(1f),
                    )
                } else 1f
            preferred.map { it * scale }
        }
    }
}
