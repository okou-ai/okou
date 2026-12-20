package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceToolDirectoryMedia
import ai.okou.android.chat.CodeIconButton
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberImageViewerExpanded
import android.content.Context
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun sqliteDatabaseSummaryText(index: SqliteDatabaseIndex): String {
    val context = LocalContext.current
    val parts = mutableListOf<String>()
    if (index.tables.isNotEmpty()) {
        parts +=
            pluralStringResource(
                R.plurals.artifact_sqlite_table_count,
                index.tables.size,
                index.tables.size,
            )
    }
    if (index.views.isNotEmpty()) {
        parts +=
            pluralStringResource(
                R.plurals.artifact_sqlite_view_count,
                index.views.size,
                index.views.size,
            )
    }
    parts += Formatter.formatShortFileSize(context, index.fileSizeBytes)
    var summary = parts.first()
    for (i in 1 until parts.size) {
        summary = stringResource(UiR.string.artifact_metadata, summary, parts[i])
    }
    return summary
}

@Composable
private fun sqliteObjectSubtitle(schemaObject: SqliteSchemaObject): String {
    if (schemaObject.kind == SqliteObjectKind.VirtualTable) {
        return stringResource(R.string.artifact_sqlite_virtual_label)
    }
    val locale = LocalLocale.current.platformLocale
    val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val columnsPart =
        when {
            schemaObject.hasMoreColumns ->
                stringResource(
                    R.string.artifact_sqlite_column_count_capped,
                    numberFormat.format(schemaObject.columns.size),
                )
            schemaObject.columns.isNotEmpty() ->
                pluralStringResource(
                    R.plurals.artifact_sqlite_column_count,
                    schemaObject.columns.size,
                    schemaObject.columns.size,
                )
            else -> null
        }
    if (schemaObject.kind == SqliteObjectKind.View) {
        val viewLabel = stringResource(R.string.artifact_sqlite_view_label)
        return if (columnsPart != null) {
            stringResource(UiR.string.artifact_metadata, columnsPart, viewLabel)
        } else {
            viewLabel
        }
    }
    val rowCount = schemaObject.rowCount
    val rowsPart =
        when {
            rowCount == null -> null
            schemaObject.rowCountCapped ->
                stringResource(
                    R.string.artifact_sqlite_row_count_capped,
                    numberFormat.format(rowCount),
                )
            else ->
                pluralStringResource(
                    R.plurals.artifact_sqlite_row_count,
                    rowCount,
                    numberFormat.format(rowCount),
                )
        }
    return when {
        columnsPart != null && rowsPart != null ->
            stringResource(UiR.string.artifact_metadata, columnsPart, rowsPart)
        columnsPart != null -> columnsPart
        rowsPart != null -> rowsPart
        else -> ""
    }
}

@Composable
fun ArtifactSqliteOverviewBody(
    index: SqliteDatabaseIndex,
    active: Boolean,
    onOpenObject: (SqliteSchemaObject) -> Unit,
    modifier: Modifier = Modifier,
    returnFocusKey: String? = null,
    onReturnFocusConsumed: () -> Unit = {},
) {
    val interactiveActive = active && LocalDestinationInteractive.current
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            sqliteDatabaseSummaryText(index),
            modifier = Modifier.testTag("artifact_sqlite_summary"),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
        )
        if (index.truncatedObjects) {
            val locale = LocalLocale.current.platformLocale
            val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
            Text(
                stringResource(
                    R.string.artifact_sqlite_truncated_objects,
                    numberFormat.format(index.objects.size),
                ),
                modifier = Modifier.testTag("artifact_sqlite_truncated_objects"),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
        if (index.tables.isNotEmpty()) {
            SqliteObjectSection(
                heading = stringResource(R.string.artifact_sqlite_tables_section),
                sectionTag = "artifact_sqlite_section_tables",
                objects = index.tables,
                iconRes = R.drawable.ic_table_chart,
                enabled = true,
                active = active,
                interactiveActive = interactiveActive,
                returnFocusKey = returnFocusKey,
                onReturnFocusConsumed = onReturnFocusConsumed,
                onOpenObject = onOpenObject,
            )
        }
        if (index.views.isNotEmpty()) {
            SqliteObjectSection(
                heading = stringResource(R.string.artifact_sqlite_views_section),
                sectionTag = "artifact_sqlite_section_views",
                objects = index.views,
                iconRes = UiR.drawable.okou_ic_visibility,
                enabled = true,
                active = active,
                interactiveActive = interactiveActive,
                returnFocusKey = returnFocusKey,
                onReturnFocusConsumed = onReturnFocusConsumed,
                onOpenObject = onOpenObject,
            )
        }
        if (index.unsupportedObjects.isNotEmpty()) {
            SqliteObjectSection(
                heading = stringResource(R.string.artifact_sqlite_unsupported_section),
                sectionTag = "artifact_sqlite_section_unsupported",
                objects = index.unsupportedObjects,
                iconRes = UiR.drawable.okou_ic_block,
                enabled = false,
                active = active,
                interactiveActive = interactiveActive,
                returnFocusKey = returnFocusKey,
                onReturnFocusConsumed = onReturnFocusConsumed,
                onOpenObject = onOpenObject,
            )
        }
    }
}

@Composable
private fun SqliteObjectSection(
    heading: String,
    sectionTag: String,
    objects: List<SqliteSchemaObject>,
    @DrawableRes iconRes: Int,
    enabled: Boolean,
    active: Boolean,
    interactiveActive: Boolean,
    returnFocusKey: String?,
    onReturnFocusConsumed: () -> Unit,
    onOpenObject: (SqliteSchemaObject) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val latestOnReturnFocusConsumed by rememberUpdatedState(onReturnFocusConsumed)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            heading,
            modifier =
                Modifier.fillMaxWidth()
                    .padding(top = 4.dp)
                    .semantics { heading() }
                    .testTag(sectionTag),
            style = MaterialTheme.typography.titleSmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            objects.forEachIndexed { indexInGroup, item ->
                key(item.key) {
                    val focusRequester = remember { FocusRequester() }
                    val bringIntoView = remember { BringIntoViewRequester() }
                    if (enabled && active && returnFocusKey == item.key) {
                        LaunchedWhenInteractive(item.key) {
                            bringIntoView.bringIntoView()
                            focusRequester.requestFocus()
                            latestOnReturnFocusConsumed()
                        }
                    }
                    val subtitle = sqliteObjectSubtitle(item)
                    OkouSegmentedItem(
                        position = SegmentedRowPosition(indexInGroup, objects.size),
                        onClick = { if (enabled && interactiveActive) onOpenObject(item) },
                        enabled = enabled,
                        modifier =
                            Modifier.bringIntoViewRequester(bringIntoView)
                                .focusRequester(focusRequester)
                                .testTag("artifact_sqlite_object_${item.name}"),
                        applyRowPadding = false,
                        leadingContent = {
                            WorkspaceToolDirectoryMedia {
                                Icon(
                                    painterResource(iconRes),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint =
                                        if (enabled) colors.onSurfaceVariant
                                        else colors.onSurface.copy(alpha = 0.38f),
                                )
                            }
                        },
                        supportingContent =
                            subtitle
                                .takeIf { it.isNotEmpty() }
                                ?.let { text ->
                                    {
                                        Text(
                                            text,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                },
                        trailingContent =
                            if (enabled) {
                                {
                                    Icon(
                                        painterResource(UiR.drawable.okou_ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp),
                                        tint = colors.onSurfaceVariant,
                                    )
                                }
                            } else null,
                    ) {
                        Text(
                            item.name,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

private sealed interface SqliteTableLoadState {
    data object Loading : SqliteTableLoadState

    data class Ready(val page: SqliteTablePage) : SqliteTableLoadState

    data object Failed : SqliteTableLoadState
}

@Composable
fun SqliteTableDetailScreen(
    overlay: SqliteTableOverlay,
    wide: Boolean,
    onBack: () -> Unit,
    canExport: Boolean = overlay.canExport,
    readPage: suspend (File, SqliteSchemaObject) -> SqliteTableReadResult = { file, schemaObject ->
        SqliteDatabaseReader.readTablePage(file, schemaObject)
    },
) {
    var expanded by rememberImageViewerExpanded(overlay.initiallyExpanded)
    ImageViewerSurface(
        wide = wide,
        expanded = expanded,
        setExpanded = { expanded = it },
        toolbar = { _, _ -> },
    ) { surfaceModifier ->
        Box(surfaceModifier.fillMaxSize()) {
            SqliteTableDetailContent(
                overlay = overlay,
                wide = wide,
                expanded = expanded,
                canExport = canExport,
                onBack = onBack,
                onExpand = { expanded = !expanded },
                readPage = readPage,
            )
        }
    }
}

@Composable
private fun SqliteTableDetailContent(
    overlay: SqliteTableOverlay,
    wide: Boolean,
    expanded: Boolean,
    canExport: Boolean,
    onBack: () -> Unit,
    onExpand: () -> Unit,
    readPage: suspend (File, SqliteSchemaObject) -> SqliteTableReadResult,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val feedback = remember { SnackbarHostState() }
    val currentReadPage by rememberUpdatedState(readPage)

    var loadState by
        remember(overlay.overlayId) {
            mutableStateOf<SqliteTableLoadState>(SqliteTableLoadState.Loading)
        }
    LaunchedEffect(overlay.overlayId, overlay.databaseFile, overlay.schemaObject) {
        loadState = SqliteTableLoadState.Loading
        loadState =
            when (val result = currentReadPage(overlay.databaseFile, overlay.schemaObject)) {
                is SqliteTableReadResult.Ready -> SqliteTableLoadState.Ready(result.page)
                SqliteTableReadResult.UnsupportedVirtual,
                SqliteTableReadResult.Failed -> SqliteTableLoadState.Failed
            }
    }

    val readyPage = (loadState as? SqliteTableLoadState.Ready)?.page
    val effectiveColumns = readyPage?.columns ?: overlay.schemaObject.columns
    val hasTruncatedColumns = readyPage?.truncatedColumns ?: overlay.schemaObject.hasMoreColumns
    val nullLabel = stringResource(R.string.artifact_sqlite_null_cell)
    val locale = LocalLocale.current
    val textRows =
        remember(readyPage, nullLabel, context, locale) {
            readyPage?.let { page ->
                buildList(page.rows.size + 1) {
                    add(page.columns.map { it.name })
                    for (row in page.rows) {
                        add(row.map { formatSqliteCellText(it, nullLabel, context) })
                    }
                }
            }
        }
    val copy =
        rememberStructuredCopyAction(
            text = {
                val rows = textRows.orEmpty()
                if (rows.isEmpty()) ""
                else
                    ArtifactStructuredText.Table(
                            formatLabel = overlay.schemaObject.name,
                            rows = rows,
                            truncated =
                                readyPage?.let { it.truncatedRows || it.truncatedColumns } == true,
                        )
                        .toClipboardTsv()
            },
            copiedMessage = UiR.string.conversation_table_copied,
            failedMessage = UiR.string.conversation_table_copy_failed,
            onFeedback = { notice ->
                scope.launch {
                    val message = resources.getString(notice.message)
                    if (notice.isError) feedback.showFeedbackFailure(message)
                    else feedback.showFeedbackResult(message)
                }
            },
        )

    val find = rememberPreviewFindController(pageKey = overlay.overlayId)
    val totalDataRows = readyPage?.rows?.size ?: 0
    BindPreviewFindMode(
        find = find,
        enabled = totalDataRows > 0,
        mode = PreviewFindMode.FilterRows,
    )

    var showSchema by remember(overlay.overlayId) { mutableStateOf(false) }
    var restoreSchemaFocus by remember(overlay.overlayId) { mutableStateOf(false) }
    val backFocus = remember { FocusRequester() }
    val findFocus = remember { FocusRequester() }
    val schemaFocus = remember { FocusRequester() }
    val input = LocalInputModeManager.current
    var expansionFocused by remember { mutableStateOf(false) }
    LaunchedWhenInteractive(backFocus) {
        if (input.inputMode == InputMode.Keyboard) backFocus.requestFocus()
    }
    LaunchedWhenInteractive(wide, expansionFocused) {
        if (!wide && expansionFocused) {
            expansionFocused = false
            backFocus.requestFocus()
        }
    }
    LaunchedWhenInteractive(restoreSchemaFocus, showSchema) {
        if (restoreSchemaFocus && !showSchema) {
            restoreSchemaFocus = false
            schemaFocus.requestFocus()
        }
    }
    val restoreFindFocus = find.pendingRestoreTriggerFocus && !find.isOpen
    LaunchedWhenInteractive(restoreFindFocus, find.canFind) {
        if (restoreFindFocus) {
            val restored =
                if (find.canFind) findFocus.requestFocus() else backFocus.requestFocus()
            if (restored) find.consumeRestoreTriggerFocus()
        }
    }

    val subtitle = sqliteTableDetailSubtitle(overlay.schemaObject, readyPage)
    Surface(
        Modifier.fillMaxSize().testTag("artifact_sqlite_table_detail"),
        color = colors.surface,
    ) {
        Column {
            PreviewFindToolbarHost(
                find = find,
                wide = wide,
                expanded = expanded,
                wideDetailInset = false,
                resetKey = overlay.overlayId,
            ) { onFind ->
                WorkspaceDetailTopBar(
                    title = overlay.schemaObject.name,
                    modifier = Modifier.testTag("artifact_sqlite_table_toolbar"),
                    subtitle =
                        subtitle
                            .takeIf { it.isNotEmpty() }
                            ?.let { text ->
                                {
                                    Text(
                                        text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            },
                    onBack = onBack,
                    backLabel = stringResource(R.string.artifact_sqlite_back),
                    backModifier =
                        Modifier.focusRequester(backFocus).onFocusChanged {
                            if (it.isFocused) expansionFocused = false
                        },
                    containerColor = colors.surface,
                    actions = {
                        if (wide) {
                            CodeIconButton(
                                if (expanded) UiR.drawable.okou_ic_fullscreen_exit
                                else UiR.drawable.okou_ic_fullscreen,
                                if (expanded) MediaR.string.artifact_preview_collapse
                                else MediaR.string.artifact_preview_expand,
                                onExpand,
                                Modifier.onFocusChanged {
                                    if (it.isFocused) expansionFocused = true
                                },
                            )
                        }
                        if (onFind != null) {
                            CodeIconButton(
                                UiR.drawable.okou_ic_search,
                                MediaR.string.artifact_find,
                                onFind,
                                Modifier.focusRequester(findFocus)
                                    .onFocusChanged { if (it.isFocused) expansionFocused = false }
                                    .testTag("artifact_sqlite_find_button"),
                            )
                        }
                        CodeIconButton(
                            R.drawable.ic_info,
                            R.string.artifact_sqlite_schema_action,
                            { showSchema = true },
                            Modifier.focusRequester(schemaFocus)
                                .onFocusChanged { if (it.isFocused) expansionFocused = false }
                                .testTag("artifact_sqlite_schema_button"),
                        )
                        CodeIconButton(
                            UiR.drawable.okou_ic_content_copy,
                            UiR.string.conversation_table_copy,
                            copy,
                            Modifier.onFocusChanged { if (it.isFocused) expansionFocused = false }
                                .testTag("artifact_sqlite_copy_button"),
                            enabled = readyPage != null && readyPage.rows.isNotEmpty(),
                        )
                    },
                )
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when (val state = loadState) {
                    SqliteTableLoadState.Loading -> SqliteTableLoadingSkeleton()
                    SqliteTableLoadState.Failed ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            PreviewStatus(R.string.artifact_sqlite_table_load_failed, ratio = false)
                        }
                    is SqliteTableLoadState.Ready ->
                        if (state.page.rows.isEmpty()) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                PreviewStatus(R.string.artifact_sqlite_table_empty, ratio = false)
                            }
                        } else {
                            SqliteFullScreenTableBody(
                                page = state.page,
                                textRows = checkNotNull(textRows),
                                canExport = canExport,
                                find = find,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                }
                WorkspaceFeedbackHost(
                    feedback,
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                    surfaceModifier = Modifier.testTag("artifact_sqlite_copy_feedback"),
                )
            }
        }
    }

    if (showSchema) {
        SqliteSchemaSheet(
            columns = effectiveColumns,
            truncatedColumns = hasTruncatedColumns,
            onDismiss = {
                showSchema = false
                restoreSchemaFocus = true
            },
        )
    }
}

private data class SqliteTableDisplayState(
    val query: String,
    val sort: TableSortState?,
    val rows: List<SqliteDisplayedRow>,
)

@Composable
private fun SqliteFullScreenTableBody(
    page: SqliteTablePage,
    textRows: List<List<String>>,
    canExport: Boolean,
    find: PreviewFindController,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val interactive = LocalDestinationInteractive.current
    val horizontalScroll = rememberScrollState()
    val verticalScroll = rememberLazyListState()
    val bodyStyle = MaterialTheme.typography.bodyMedium
    val headerStyle = bodyStyle.copy(fontWeight = FontWeight.SemiBold)
    val nullStyle = bodyStyle.copy(fontStyle = FontStyle.Italic)
    val numberStyle = bodyStyle.copy(fontFeatureSettings = "tnum")

    val totalDataRows = page.rows.size
    val hasSortableRows = totalDataRows > 1
    val formattedDataRows = remember(textRows) { textRows.drop(1) }
    val allDisplayedRows =
        remember(page, formattedDataRows) {
            filterAndSortSqliteRows(page.rows, formattedDataRows, "", null)
        }
    val activeFind = find.takeIf { it.isOpen }
    val filterQuery = activeFind?.debouncedQuery.orEmpty()
    var sortState by remember(page) { mutableStateOf<TableSortState?>(null) }
    var displayState by
        remember(page, allDisplayedRows) {
            mutableStateOf(SqliteTableDisplayState("", null, allDisplayedRows))
        }
    LaunchedEffect(
        page,
        formattedDataRows,
        allDisplayedRows,
        activeFind,
        filterQuery,
        sortState,
        totalDataRows,
    ) {
        val hasQuery = activeFind != null && filterQuery.isNotBlank()
        if (!hasQuery && sortState == null) {
            displayState = SqliteTableDisplayState("", null, allDisplayedRows)
            activeFind?.updateStatus(PreviewFindStatus.Idle)
            return@LaunchedEffect
        }
        val effectiveQuery = if (hasQuery) filterQuery else ""
        val processed =
            withContext(Dispatchers.Default) {
                filterAndSortSqliteRows(page.rows, formattedDataRows, effectiveQuery, sortState)
            }
        displayState = SqliteTableDisplayState(effectiveQuery, sortState, processed)
        if (hasQuery) {
            activeFind.updateStatus(
                PreviewFindStatus.Filtered(matched = processed.size, total = totalDataRows),
            )
        } else {
            activeFind?.updateStatus(PreviewFindStatus.Idle)
        }
    }
    var lastTransformKey by
        remember(page) { mutableStateOf<Pair<String, TableSortState?>>("" to null) }
    val currentTransformKey = displayState.query to displayState.sort
    LaunchedEffect(currentTransformKey) {
        if (lastTransformKey != currentTransformKey) {
            lastTransformKey = currentTransformKey
            if (
                verticalScroll.firstVisibleItemIndex > 0 ||
                    verticalScroll.firstVisibleItemScrollOffset > 0
            ) {
                verticalScroll.scrollToItem(0)
            }
        }
    }

    val displayedRows = displayState.rows
    val activeHighlightQuery =
        if (activeFind != null && displayState.query == filterQuery) filterQuery else ""
    val emptyFilter =
        filterQuery.isNotBlank() &&
            displayState.query == filterQuery &&
            displayedRows.isEmpty()

    Column(modifier) {
        if (page.truncatedRows || page.truncatedColumns) {
            Text(
                text = sqliteTableTruncationNotice(page, canExport),
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("artifact_sqlite_truncation_notice"),
                style = bodyStyle,
                color = colors.onSurfaceVariant,
            )
            HorizontalDivider(color = colors.outlineVariant)
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val widths =
                structuredTableColumnWidths(
                    rows = textRows,
                    available = maxWidth,
                    headerExtraWidth =
                        if (hasSortableRows) TableHeaderSortIndicatorWidth else 0.dp,
                )
            val contentWidth = widths.fold(0.dp, Dp::plus)
            val tableWidth = maxOf(contentWidth, maxWidth)
            val gridModifier = if (emptyFilter) Modifier.fillMaxWidth() else Modifier.fillMaxSize()
            Column(Modifier.fillMaxSize()) {
                SelectionContainer(gridModifier) {
                    Column(
                        gridModifier
                            .horizontalScroll(horizontalScroll)
                            .testTag("artifact_sqlite_table_grid"),
                    ) {
                        DisableSelection {
                            Row(
                                Modifier.width(tableWidth)
                                    .background(colors.surfaceContainerHigh)
                                    .testTag("artifact_sqlite_table_header"),
                            ) {
                                for ((columnIndex, column) in page.columns.withIndex()) {
                                    TableColumnHeaderCell(
                                        title = column.name,
                                        width = widths[columnIndex],
                                        sortDirection = sortState.directionFor(columnIndex),
                                        hasSortableRows = hasSortableRows,
                                        interactive = interactive,
                                        style = headerStyle,
                                        onToggleSort = {
                                            sortState = sortState.toggleColumn(columnIndex)
                                        },
                                        testTag = "artifact_sqlite_header_$columnIndex",
                                    )
                                }
                            }
                        }
                        HorizontalDivider(
                            Modifier.width(tableWidth),
                            color = colors.outlineVariant,
                        )
                        if (!emptyFilter) {
                            LazyColumn(
                                modifier = Modifier.width(tableWidth).weight(1f),
                                state = verticalScroll,
                            ) {
                                itemsIndexed(
                                    items = displayedRows,
                                    key = { _, row -> row.originalIndex },
                                ) { rowIndex, row ->
                                    if (rowIndex != 0) {
                                        HorizontalDivider(
                                            Modifier.width(tableWidth),
                                            color = colors.outlineVariant,
                                        )
                                    }
                                    Row(
                                        Modifier.width(tableWidth)
                                            .background(
                                                if (rowIndex % 2 == 1) colors.surfaceContainerLow
                                                else colors.background,
                                            ),
                                    ) {
                                        for ((columnIndex, cell) in row.cells.withIndex()) {
                                            val cellModifier =
                                                Modifier.width(widths[columnIndex])
                                                    .padding(StructuredTableCellPadding)
                                            val cellText =
                                                row.formattedCells.getOrElse(columnIndex) { "" }
                                            val cellColor =
                                                when (cell) {
                                                    SqliteCellValue.Null,
                                                    is SqliteCellValue.Blob ->
                                                        colors.onSurfaceVariant
                                                    is SqliteCellValue.Number,
                                                    is SqliteCellValue.Text -> colors.onSurface
                                                }
                                            val cellStyle =
                                                when (cell) {
                                                    SqliteCellValue.Null -> nullStyle
                                                    is SqliteCellValue.Number -> numberStyle
                                                    is SqliteCellValue.Blob,
                                                    is SqliteCellValue.Text -> bodyStyle
                                                }
                                            if (activeHighlightQuery.isBlank()) {
                                                Text(
                                                    text = cellText,
                                                    modifier = cellModifier,
                                                    style = cellStyle,
                                                    color = cellColor,
                                                )
                                            } else {
                                                val highlightedCell =
                                                    remember(
                                                        cellText,
                                                        activeHighlightQuery,
                                                        colors.secondaryContainer,
                                                        colors.onSecondaryContainer,
                                                    ) {
                                                        highlightInlineMatches(
                                                            cellText,
                                                            activeHighlightQuery,
                                                            colors.secondaryContainer,
                                                            colors.onSecondaryContainer,
                                                        )
                                                    }
                                                Text(
                                                    text = highlightedCell,
                                                    modifier = cellModifier,
                                                    style = cellStyle,
                                                    color = cellColor,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (emptyFilter) {
                    DisableSelection {
                        Text(
                            text = stringResource(R.string.artifact_find_no_matching_rows),
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 20.dp)
                                    .then(
                                        if (interactive) {
                                            Modifier.semantics {
                                                liveRegion = LiveRegionMode.Polite
                                            }
                                        } else Modifier,
                                    )
                                    .testTag("artifact_sqlite_empty_filter"),
                            style = bodyStyle,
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
private fun SqliteSchemaSheet(
    columns: List<SqliteColumn>,
    truncatedColumns: Boolean,
    onDismiss: () -> Unit,
) {
    SettingsSheet(
        title = stringResource(R.string.artifact_sqlite_schema_title),
        onDismiss = onDismiss,
        modifier = Modifier.testTag("artifact_sqlite_schema_sheet"),
        contentHandlesHorizontalPadding = columns.isNotEmpty(),
    ) {
        if (columns.isEmpty()) {
            SettingsSheetDescription(stringResource(R.string.artifact_sqlite_schema_empty))
        } else {
            val transparent =
                ListItemDefaults.colors(
                    containerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                )
            val pkLabel = stringResource(R.string.artifact_sqlite_primary_key)
            for (column in columns) {
                val supporting =
                    when {
                        column.declaredType.isNotEmpty() && column.isPrimaryKey ->
                            stringResource(
                                UiR.string.artifact_metadata,
                                column.declaredType,
                                pkLabel,
                            )
                        column.declaredType.isNotEmpty() -> column.declaredType
                        column.isPrimaryKey -> pkLabel
                        else -> null
                    }
                ListItem(
                    modifier = Modifier.fillMaxWidth(),
                    supportingContent = supporting?.let { { Text(it) } },
                    colors = transparent,
                ) {
                    Text(column.name)
                }
            }
            if (truncatedColumns) {
                val locale = LocalLocale.current.platformLocale
                val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
                Text(
                    stringResource(
                        R.string.artifact_sqlite_truncated_columns,
                        numberFormat.format(columns.size),
                    ),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun SqliteTableLoadingSkeleton() {
    val visible = rememberPreparationSkeleton(preparing = true)
    if (!visible) return
    val interactive = LocalDestinationInteractive.current
    val loadingLabel = stringResource(MediaR.string.artifact_preview_loading)
    Column(
        Modifier.fillMaxSize()
            .padding(16.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = loadingLabel
                if (interactive) liveRegion = LiveRegionMode.Polite
            }
            .testTag("artifact_sqlite_table_loading"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        for (width in SqliteSkeletonLineWidths) {
            OkouSkeletonBlock(Modifier.fillMaxWidth(width).height(14.dp))
        }
    }
}

private val SqliteSkeletonLineWidths = listOf(0.55f, 0.92f, 0.84f, 0.90f, 0.72f, 0.86f)

private fun formatSqliteCellText(
    cell: SqliteCellValue,
    nullLabel: String,
    context: Context,
): String =
    when (cell) {
        SqliteCellValue.Null -> nullLabel
        is SqliteCellValue.Blob ->
            context.getString(
                R.string.artifact_sqlite_blob_cell,
                Formatter.formatShortFileSize(context, cell.byteLength),
            )
        is SqliteCellValue.Number -> cell.value
        is SqliteCellValue.Text -> cell.value
    }

@Composable
private fun sqliteTableDetailSubtitle(
    schemaObject: SqliteSchemaObject,
    page: SqliteTablePage?,
): String {
    if (page == null) return sqliteObjectSubtitle(schemaObject)
    val locale = LocalLocale.current.platformLocale
    val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val columnsPart =
        if (page.truncatedColumns) {
            stringResource(
                R.string.artifact_sqlite_column_count_capped,
                numberFormat.format(page.columns.size),
            )
        } else {
            pluralStringResource(
                R.plurals.artifact_sqlite_column_count,
                page.columns.size,
                page.columns.size,
            )
        }
    val rowsPart =
        if (page.truncatedRows) {
            stringResource(
                R.string.artifact_sqlite_row_count_capped,
                numberFormat.format(page.rows.size),
            )
        } else {
            pluralStringResource(
                R.plurals.artifact_sqlite_row_count,
                page.rows.size,
                numberFormat.format(page.rows.size),
            )
        }
    return stringResource(UiR.string.artifact_metadata, columnsPart, rowsPart)
}

@Composable
private fun sqliteTableTruncationNotice(page: SqliteTablePage, canExport: Boolean): String {
    val locale = LocalLocale.current.platformLocale
    val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val rowsLabel = numberFormat.format(page.rows.size)
    val columnsLabel = numberFormat.format(page.columns.size)
    return when {
        page.truncatedRows && page.truncatedColumns && canExport ->
            stringResource(
                R.string.artifact_sqlite_truncated_rows_and_columns_exportable,
                rowsLabel,
                columnsLabel,
            )
        page.truncatedRows && page.truncatedColumns ->
            stringResource(
                R.string.artifact_sqlite_truncated_rows_and_columns,
                rowsLabel,
                columnsLabel,
            )
        page.truncatedRows && canExport ->
            stringResource(R.string.artifact_table_truncated_exportable, rowsLabel)
        page.truncatedRows -> stringResource(R.string.artifact_table_truncated, rowsLabel)
        canExport ->
            stringResource(
                R.string.artifact_sqlite_truncated_columns_exportable,
                columnsLabel,
            )
        else -> stringResource(R.string.artifact_sqlite_truncated_columns, columnsLabel)
    }
}
