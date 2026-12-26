package ai.okou.android.artifacts

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.InputLayer
import ai.okou.android.LatestCopyJob
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPagerSettled
import ai.okou.android.OkouTextStyles
import ai.okou.android.chat.ConversationBlockHeader
import ai.okou.android.chat.codeHighlight
import ai.okou.android.chat.pagerAwareHorizontalScroll
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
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

// iOS's CSV reader pads every cell by 12 pt on all sides.
private val StructuredTablePadding = 12.dp
internal val StructuredTableCellPadding = PaddingValues(StructuredTablePadding)
private val StructuredTableMinimumColumnWidth = 64.dp
private val StructuredTableMaximumColumnWidth = 240.dp

@Composable
fun ArtifactStructuredTextPreview(
    structured: ArtifactStructuredText,
    onCopyFeedback: ((CopyFeedbackNotice) -> Unit)?,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    find: PreviewFindController? = null,
    selectionActive: () -> Boolean = { false },
) {
    when (structured) {
        is ArtifactStructuredText.Table ->
            ArtifactTablePreview(
                table = structured,
                onCopyFeedback = onCopyFeedback,
                modifier = modifier,
                active = active,
                find = find,
                selectionActive = selectionActive,
            )
        is ArtifactStructuredText.FormattedJson ->
            ArtifactCodePreview(
                label = "JSON",
                language = "json",
                structure = structured.structure,
                displayText = structured.formatted,
                copyText = structured.formatted,
                previewTag = "artifact_json_preview",
                sourceTag = "artifact_json_source",
                onCopyFeedback = onCopyFeedback,
                modifier = modifier,
                active = active,
                find = find,
                selectionActive = selectionActive,
            )
        is ArtifactStructuredText.Code ->
            ArtifactCodePreview(
                label = structured.label,
                language = structured.language,
                diff = structured.diff,
                structure = structured.structure,
                displayText = structured.displayText,
                copyText = structured.copyText,
                previewTag = "artifact_code_preview",
                sourceTag = "artifact_code_source",
                onCopyFeedback = onCopyFeedback,
                modifier = modifier,
                active = active,
                find = find,
                selectionActive = selectionActive,
            )
    }
}

@Composable
private fun ArtifactTablePreview(
    table: ArtifactStructuredText.Table,
    onCopyFeedback: ((CopyFeedbackNotice) -> Unit)?,
    selectionActive: () -> Boolean,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    find: PreviewFindController? = null,
) {
    val rows = table.rows
    if (rows.firstOrNull().isNullOrEmpty()) return
    val colors = MaterialTheme.colorScheme
    val okouColors = LocalOkouColors.current
    val interactiveActive = active && LocalDestinationInteractive.current
    val totalDataRows = (rows.size - 1).coerceAtLeast(0)
    val hasSortableRows = totalDataRows > 1
    BindPreviewFindMode(
        find = find,
        enabled = active && find != null && totalDataRows > 0,
        mode = PreviewFindMode.FilterRows,
    )
    val allDataRows = remember(rows) { rows.drop(1) }
    val display =
        rememberTableDisplayState(
            tableKey = rows,
            allRows = allDataRows,
            find = find,
            active = active,
        ) { query, sort ->
            filterAndSortCsvTableRows(rows, query, sort)
        }
    val copy =
        rememberStructuredCopyAction(
            text = { table.toClipboardTsv() },
            copiedMessage = UiR.string.conversation_table_copied,
            failedMessage = UiR.string.conversation_table_copy_failed,
            onFeedback = onCopyFeedback,
        )
    val horizontalScroll = rememberScrollState()
    // Right-click can offer native Select all before there is any selected text. Compose
    // registers only mounted cells, so include the rest before the menu action can run.
    var expandForMouseMenu by remember(display.rows) { mutableStateOf(false) }
    val tableModifier =
        modifier.fillMaxWidth().pointerInput(display.rows) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    when (event.type) {
                        PointerEventType.Press ->
                            expandForMouseMenu = event.buttons.isSecondaryPressed
                        PointerEventType.Scroll -> expandForMouseMenu = false
                    }
                }
            }
        }
    BoxWithConstraints(tableModifier) {
        val widths =
            structuredTableColumnWidths(
                rows = rows,
                available = maxWidth,
                headerExtraWidth = if (hasSortableRows) TableHeaderSortIndicatorWidth else 0.dp,
            )
        val gridWidth = widths.fold(0.dp, Dp::plus)
        // iOS `OkouMarkdownTableStyle`: a gray-400 hairline at the 8dp corner, the header on the
        // selected layer and every second row on the hover layer, with no cell dividers.
        Surface(
            modifier = Modifier.width(minOf(gridWidth, maxWidth)).testTag("artifact_csv_table"),
            shape = RoundedCornerShape(OkouRadius.small),
            color = colors.background,
            contentColor = colors.onSurface,
            border = BorderStroke(OkouSpace.hairline, okouColors.tokens.gray400),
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
                    TableHeaderRow(
                        titles = rows.first(),
                        widths = widths,
                        sortState = display.sortState,
                        hasSortableRows = hasSortableRows,
                        interactive = interactiveActive,
                        style =
                            MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                        onToggleColumn = display.onToggleColumn,
                        rowTag = "artifact_csv_table_header",
                        cellTagPrefix = "artifact_csv_header_",
                    )
                    TableBodyRows(
                        rows = display.rows,
                        widths = widths,
                        highlightQuery = display.activeHighlightQuery,
                        selectionActive = { expandForMouseMenu || selectionActive() },
                    )
                }
                if (display.emptyFilter) {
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

@Composable
private fun TableBodyRows(
    rows: List<List<String>>,
    widths: List<Dp>,
    highlightQuery: String,
    selectionActive: () -> Boolean,
) {
    val scroll = LocalReadingScroll.current
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val density = LocalDensity.current
    val bodyStyle = MaterialTheme.typography.bodyMedium
    val minHeight = with(density) { bodyStyle.lineHeight.toDp() + StructuredTablePadding * 2 }
    val minHeightPx = with(density) { minHeight.roundToPx() }
    val total = rows.size
    // Wrapping and the header can only push a row farther down. Include one extra batch
    // ahead of the screen and retain the same row identities when selection expands the table.
    val count by
        remember(scroll, windowHeight, minHeightPx, total, selectionActive) {
            derivedStateOf {
                if (scroll == null || selectionActive()) total
                else {
                    val batch = 8
                    val bottom = (scroll.value + windowHeight) / minHeightPx
                    minOf(total, (bottom / batch + 2) * batch)
                }
            }
        }
    val stripe = LocalOkouColors.current.fillHover
    val plainRow = Modifier.heightIn(min = minHeight)
    val stripedRow = plainRow.background(stripe)
    for (index in 0 until count) {
        TableBodyRow(
            rows[index],
            widths,
            highlightQuery,
            if (index % 2 == 1) stripedRow else plainRow,
        )
    }
    if (count < total) {
        // Reserve the unrendered rows at their minimum height, rounding each row separately.
        val remaining = with(density) { (minHeightPx * (total - count)).toDp() }
        Spacer(Modifier.size(width = 0.dp, height = remaining))
    }
}

@Composable
private fun TableBodyRow(
    row: List<String>,
    widths: List<Dp>,
    highlightQuery: String,
    modifier: Modifier,
) {
    val bodyStyle = MaterialTheme.typography.bodyMedium
    val numberStyle = bodyStyle.copy(fontFeatureSettings = "tnum")
    Row(modifier) {
        for ((column, value) in row.withIndex()) {
            val numeric = remember(value) { isNumericTableCell(value) }
            TableCellText(
                text = value,
                highlightQuery = highlightQuery,
                style = if (numeric) numberStyle else bodyStyle,
                modifier = Modifier.width(widths[column]).padding(StructuredTableCellPadding),
            )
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
private fun rememberHighlightedCode(
    language: String,
    displayText: String,
    colors: ColorScheme,
    background: Color,
): AnnotatedString {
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
    return if (
        highlighted.language == language &&
            highlighted.colors == colors &&
            highlighted.background == background &&
            highlighted.text.text == displayText
    ) {
        highlighted.text
    } else {
        AnnotatedString(displayText)
    }
}

private class RetainedTextHolder(var value: AnnotatedString)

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
    diff: UnifiedDiff? = null,
    structure: DocumentStructure? = null,
    active: Boolean = true,
    find: PreviewFindController? = null,
    selectionActive: () -> Boolean = { false },
) {
    val colors = MaterialTheme.colorScheme
    // iOS `OkouCodeBlockStyle` (web `.wmde-markdown pre`): the hover layer and the
    // small corner, so code reads as a quiet block rather than another card.
    val background = LocalOkouColors.current.fillHover
    val outline = remember(structure) { structure?.let(::StructureState) }
    val tree = outline?.takeIf { it.showing }
    val searchText = tree?.document?.searchText ?: displayText
    val interactive = active && LocalDestinationInteractive.current && LocalPagerSettled.current
    val findOpen = active && find?.isOpen == true
    val copy =
        rememberStructuredCopyAction(
            text = { copyText },
            copiedMessage = UiR.string.conversation_code_copied,
            failedMessage = UiR.string.conversation_code_copy_failed,
            onFeedback = onCopyFeedback,
        )
    var wrapLines by remember(language, displayText) { mutableStateOf(false) }
    val horizontalScroll = rememberScrollState()
    val resolvedBaseText =
        if (diff != null || tree != null) remember(searchText) { AnnotatedString(searchText) }
        else rememberHighlightedCode(language, displayText, colors, background)
    val retainedBaseText = remember(searchText) { RetainedTextHolder(resolvedBaseText) }
    val hasActiveSelection by remember(selectionActive) { derivedStateOf { selectionActive() } }
    // Hold style-only highlight swaps while text is selected so Compose's SelectionController
    // does not reset the active selection or dismiss the context menu.
    val baseText = if (hasActiveSelection) retainedBaseText.value else resolvedBaseText
    SideEffect { retainedBaseText.value = baseText }
    // A later search or page change takes over navigation. Do not replay the old jump on return.
    if (findOpen || !interactive) SideEffect { outline?.sourceTarget = null }
    val target = outline?.sourceTarget?.takeIf { tree == null && !findOpen && interactive }
    val fallbackHighlights =
        remember(displayText, target) {
            if (target == null) {
                emptyList()
            } else {
                val end =
                    displayText.indexOf('\n', target).let {
                        if (it == -1) displayText.length else it
                    }
                listOf(target until end)
            }
        }
    val textFind =
        rememberSingleTextFind(
            searchText = searchText,
            baseText = baseText,
            active = active,
            find = find,
            enabled = displayText.isNotEmpty(),
            fallbackHighlights = fallbackHighlights,
        )
    val bringIntoView = remember { BringIntoViewRequester() }
    var textLayout by
        remember(wrapLines, displayText, tree) { mutableStateOf<TextLayoutResult?>(null) }
    if (tree == null) {
        BringTextRangeIntoView(
            bringIntoView = bringIntoView,
            textLayout = textLayout,
            activeRange = target?.let { it..it } ?: textFind.activeRange,
            navigationKey = target ?: (textFind.navigationKey to wrapLines),
        )
    }
    val navigation = LocalDiffNavigation.current
    if (navigation != null) {
        val jump = navigation.jump
        BringTextRangeIntoView(
            bringIntoView,
            textLayout,
            jump?.let { it.offset..it.offset },
            jump,
            viewportHeightPx = navigation.scrollState.viewportSize,
        )
    }
    Surface(
        modifier = modifier.fillMaxWidth().testTag(previewTag),
        shape = RoundedCornerShape(OkouRadius.small),
        color = background,
        contentColor = colors.onSurface,
    ) {
        Column {
            DisableSelection {
                if (outline != null) StructureTabs(outline, interactive)
                CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                    InputLayer(interactive) {
                        ConversationBlockHeader(
                            label = label,
                            copyLabel = UiR.string.conversation_code_copy,
                            onCopy = copy,
                            extraAction = {
                                if (tree != null) {
                                    StructureActions(tree)
                                } else {
                                    IconToggleButton(
                                        checked = wrapLines,
                                        onCheckedChange = { wrapLines = it },
                                        // On is the neutral selected layer, never amber.
                                        colors =
                                            IconButtonDefaults.iconToggleButtonColors(
                                                checkedContainerColor = colors.secondaryContainer,
                                                checkedContentColor = colors.onSecondaryContainer,
                                            ),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.okou_ic_wrap_text),
                                            stringResource(R.string.artifact_wrap_lines),
                                            Modifier.size(OkouIconSize.large),
                                        )
                                    }
                                }
                            },
                        )
                    }
                    if (tree != null) {
                        StructureRows(
                            tree,
                            textFind.shownText,
                            textFind.activeRange,
                            textFind.navigationKey,
                            interactive,
                            onCopyFeedback,
                        ) { node ->
                            find?.close()
                            tree.sourceTarget = node.sourceOffset
                            tree.showing = false
                        }
                    }
                }
            }
            if (tree == null)
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    val scrolling =
                        if (wrapLines) Modifier
                        else Modifier.pagerAwareHorizontalScroll(horizontalScroll)
                    Box(
                        Modifier.fillMaxWidth()
                            .then(scrolling)
                            .diffBackgrounds(diff, navigation) { textLayout }
                            .padding(
                                start = OkouSpace.md,
                                end = OkouSpace.md,
                                bottom = OkouSpace.md,
                            )
                            .testTag(sourceTag),
                    ) {
                        Text(
                            text = textFind.shownText,
                            modifier = Modifier.bringIntoViewRequester(bringIntoView),
                            softWrap = wrapLines,
                            onTextLayout = { textLayout = it },
                            // iOS `OkouCodeBlockStyle`: Body mono at 85 % on a 1.45 line.
                            style =
                                OkouTextStyles.code.copy(
                                    color = colors.onSurface,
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
    val copy = rememberStructuredPayloadCopy(copiedMessage, failedMessage, onFeedback)
    val latestText by rememberUpdatedState(text)
    return { copy { latestText() } }
}

@Composable
internal fun rememberStructuredPayloadCopy(
    @StringRes copiedMessage: Int,
    @StringRes failedMessage: Int,
    onFeedback: ((CopyFeedbackNotice) -> Unit)?,
): (() -> String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copyJob = remember { LatestCopyJob() }
    val latestInteractive by rememberUpdatedState(LocalDestinationInteractive.current)
    val latestFeedback by rememberUpdatedState(onFeedback)
    return { text ->
        if (latestInteractive) {
            copyJob.launch(scope) {
                val payload = withContext(Dispatchers.Default) { text() }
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
            val padding = StructuredTablePadding.roundToPx() * 2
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
