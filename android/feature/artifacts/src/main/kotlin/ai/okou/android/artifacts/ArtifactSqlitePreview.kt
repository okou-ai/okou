package ai.okou.android.artifacts

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.chat.CodeIconButton
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.selectableTextColor
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberSavedBoolean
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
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
import kotlinx.coroutines.launch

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
        summary = stringResource(UiR.string.okou_metadata, summary, parts[i])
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
            stringResource(UiR.string.okou_metadata, columnsPart, viewLabel)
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
            stringResource(UiR.string.okou_metadata, columnsPart, rowsPart)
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
            PreviewStatusBanner(
                stringResource(
                    R.string.artifact_sqlite_truncated_objects,
                    numberFormat.format(index.objects.size),
                ),
                textModifier = Modifier.testTag("artifact_sqlite_truncated_objects"),
            )
        }
        if (index.tables.isNotEmpty()) {
            SqliteObjectSection(
                heading = stringResource(R.string.artifact_sqlite_tables_section),
                sectionTag = "artifact_sqlite_section_tables",
                objects = index.tables,
                iconRes = UiR.drawable.okou_ic_table_chart,
                enabled = true,
                active = active,
                interactiveActive = interactiveActive,
                returnFocusKey = returnFocusKey,
                onReturnFocusConsumed = onReturnFocusConsumed,
                onOpenObject = onOpenObject,
            )
        }
        if (index.views.isNotEmpty()) {
            var selectedView by
                remember(index, active) { mutableStateOf<SqliteSchemaObject?>(null) }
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
                onOpenObject = { selectedView = it },
            )
            selectedView?.let { view ->
                SqliteSchemaSheet(view, onDismiss = { selectedView = null })
            }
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
    val input = LocalInputModeManager.current
    val latestOnReturnFocusConsumed by rememberUpdatedState(onReturnFocusConsumed)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            heading,
            modifier =
                Modifier.fillMaxWidth()
                    .padding(top = 4.dp)
                    .semantics { heading() }
                    .testTag(sectionTag),
            // iOS `okouSectionHeader()`: 15sp medium in the text colour.
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = colors.onSurface,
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
                            focusRequester.restoreFocusIfKeyboard(input)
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
                        // The iOS archive row: a muted 20dp glyph in the 28dp leading slot, a
                        // 17sp name over a muted 13sp line, and a muted 16dp chevron.
                        leadingContent = {
                            Box(
                                Modifier.width(OkouListDefaults.LeadingSlot),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painterResource(iconRes),
                                    contentDescription = null,
                                    modifier = Modifier.size(OkouIconSize.standard),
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
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                },
                        trailingContent =
                            if (enabled) {
                                {
                                    OkouRowChevron()
                                }
                            } else null,
                    ) {
                        Text(
                            item.name,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyLarge,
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
internal fun SqliteTableDetailScreen(
    overlay: SqliteTableOverlay,
    wide: Boolean,
    onBack: () -> Unit,
    canExport: Boolean = overlay.canExport,
    readPage: suspend (File, SqliteSchemaObject) -> SqliteTableReadResult = { file, schemaObject ->
        SqliteDatabaseReader.readTablePage(file, schemaObject)
    },
) {
    var expanded by rememberSavedBoolean(overlay.initiallyExpanded)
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
                SqliteTableReadResult.Unsupported,
                SqliteTableReadResult.Failed -> SqliteTableLoadState.Failed
            }
    }

    val readyPage = (loadState as? SqliteTableLoadState.Ready)?.page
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
        backFocus.restoreFocusIfKeyboard(input)
    }
    LaunchedWhenInteractive(wide, expansionFocused) {
        if (!wide && expansionFocused) {
            expansionFocused = false
            backFocus.restoreFocusIfKeyboard(input)
        }
    }
    LaunchedWhenInteractive(restoreSchemaFocus, showSchema) {
        if (restoreSchemaFocus && !showSchema) {
            restoreSchemaFocus = false
            schemaFocus.restoreFocusIfKeyboard(input)
        }
    }
    val restoreFindFocus = find.pendingRestoreTriggerFocus && !find.isOpen
    LaunchedWhenInteractive(restoreFindFocus, find.canFind) {
        if (restoreFindFocus) {
            val target = if (find.canFind) findFocus else backFocus
            if (target.restoreFocusIfKeyboard(input)) find.consumeRestoreTriggerFocus()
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
                            MediaR.drawable.okou_ic_info,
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
                    SqliteTableLoadState.Loading ->
                        SqliteTableLoadingSkeleton(overlay.schemaObject, canExport)
                    SqliteTableLoadState.Failed ->
                        Box(
                            Modifier.fillMaxSize().pageBottomInset(),
                            contentAlignment = Alignment.Center,
                        ) {
                            PreviewStatus(
                                R.string.artifact_sqlite_table_load_failed,
                                ratio = false,
                                icon = UiR.drawable.okou_ic_table_chart,
                            )
                        }
                    is SqliteTableLoadState.Ready ->
                        if (state.page.rows.isEmpty()) {
                            Box(
                                Modifier.fillMaxSize().pageBottomInset(),
                                contentAlignment = Alignment.Center,
                            ) {
                                PreviewStatus(
                                    R.string.artifact_sqlite_table_empty,
                                    ratio = false,
                                    icon = UiR.drawable.okou_ic_table_chart,
                                )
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
                    Modifier.align(Alignment.BottomCenter).pageBottomInset().padding(bottom = 8.dp),
                    surfaceModifier = Modifier.testTag("artifact_sqlite_copy_feedback"),
                )
            }
        }
    }

    if (showSchema) {
        SqliteSchemaSheet(
            schemaObject = overlay.schemaObject,
            onDismiss = {
                showSchema = false
                restoreSchemaFocus = true
            },
        )
    }
}

@Composable
private fun SqliteFullScreenTableBody(
    page: SqliteTablePage,
    textRows: List<List<String>>,
    canExport: Boolean,
    find: PreviewFindController,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val okouColors = LocalOkouColors.current
    val interactive = LocalDestinationInteractive.current
    val horizontalScroll = rememberScrollState()
    val verticalScroll = rememberLazyListState()
    val bodyStyle = MaterialTheme.typography.bodyMedium
    val headerStyle = bodyStyle.copy(fontWeight = FontWeight.SemiBold)
    val nullStyle = bodyStyle.copy(fontStyle = FontStyle.Italic)
    val numberStyle = bodyStyle.copy(fontFeatureSettings = "tnum")

    val hasSortableRows = page.rows.size > 1
    val formattedDataRows = remember(textRows) { textRows.drop(1) }
    val allDisplayedRows =
        remember(page, formattedDataRows) {
            filterAndSortSqliteRows(page.rows, formattedDataRows, "", null)
        }
    val display =
        rememberTableDisplayState(
            tableKey = page,
            allRows = allDisplayedRows,
            find = find,
        ) { query, sort ->
            filterAndSortSqliteRows(page.rows, formattedDataRows, query, sort)
        }
    var lastTransformKey by
        remember(page) { mutableStateOf<Pair<String, TableSortState?>>("" to null) }
    val currentTransformKey = display.appliedQuery to display.appliedSort
    LaunchedEffect(currentTransformKey) {
        if (lastTransformKey != currentTransformKey) {
            lastTransformKey = currentTransformKey
            verticalScroll.scrollToItem(0)
        }
    }

    val bottomInset = rememberPageBottomInset()
    Column(modifier.then(bottomInset.modifier)) {
        SqliteTableTruncationNotice(
            rowLimit = page.rows.size.takeIf { page.truncatedRows },
            columnLimit = page.columns.size.takeIf { page.truncatedColumns },
            canExport = canExport,
        )
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val widths =
                structuredTableColumnWidths(
                    rows = textRows,
                    available = maxWidth,
                    headerExtraWidth = if (hasSortableRows) TableHeaderSortIndicatorWidth else 0.dp,
                )
            val contentWidth = widths.fold(0.dp, Dp::plus)
            val tableWidth = maxOf(contentWidth, maxWidth)
            val gridModifier =
                if (display.emptyFilter) Modifier.fillMaxWidth() else Modifier.fillMaxSize()
            Column(Modifier.fillMaxSize()) {
                val selection = rememberSelectionState()
                SelectionContainer(state = selection, modifier = gridModifier) {
                    val mutedCellColor = selection.selectableTextColor(colors.onSurfaceVariant)
                    Column(
                        gridModifier
                            .horizontalScroll(horizontalScroll)
                            .testTag("artifact_sqlite_table_grid"),
                    ) {
                        TableHeaderRow(
                            titles = textRows.first(),
                            widths = widths,
                            sortState = display.sortState,
                            hasSortableRows = hasSortableRows,
                            interactive = interactive,
                            style = headerStyle,
                            onToggleColumn = display.onToggleColumn,
                            rowTag = "artifact_sqlite_table_header",
                            cellTagPrefix = "artifact_sqlite_header_",
                            modifier = Modifier.width(tableWidth),
                        )
                        HorizontalDivider(
                            Modifier.width(tableWidth),
                            thickness = OkouSpace.hairline,
                            color = colors.outlineVariant,
                        )
                        if (!display.emptyFilter) {
                            LazyColumn(
                                modifier = Modifier.width(tableWidth).weight(1f),
                                state = verticalScroll,
                                contentPadding =
                                    remember(bottomInset) { bottomInset.contentPadding() },
                            ) {
                                itemsIndexed(display.rows) { rowIndex, row ->
                                    if (rowIndex != 0) {
                                        HorizontalDivider(
                                            Modifier.width(tableWidth),
                                            thickness = OkouSpace.hairline,
                                            color = colors.outlineVariant,
                                        )
                                    }
                                    Row(
                                        Modifier.width(tableWidth)
                                            .background(
                                                if (rowIndex % 2 == 1) okouColors.fillHover
                                                else colors.background,
                                            ),
                                    ) {
                                        for ((columnIndex, cell) in row.cells.withIndex()) {
                                            val cellColor =
                                                when (cell) {
                                                    SqliteCellValue.Null,
                                                    is SqliteCellValue.Blob -> mutedCellColor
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
                                            TableCellText(
                                                text = row.formattedCells[columnIndex],
                                                highlightQuery = display.activeHighlightQuery,
                                                style = cellStyle,
                                                color = cellColor,
                                                modifier =
                                                    Modifier.width(widths[columnIndex])
                                                        .padding(StructuredTableCellPadding),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (display.emptyFilter) {
                    Text(
                        text = stringResource(R.string.artifact_find_no_matching_rows),
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 20.dp)
                                .then(
                                    if (interactive) {
                                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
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

@Composable
private fun SqliteSchemaSheet(
    schemaObject: SqliteSchemaObject,
    onDismiss: () -> Unit,
) {
    val columns = schemaObject.columns
    SettingsSheet(
        title = stringResource(R.string.artifact_sqlite_schema_title),
        onDismiss = onDismiss,
        modifier = Modifier.testTag("artifact_sqlite_schema_sheet"),
    ) {
        if (columns.isEmpty()) {
            SettingsSheetDescription(stringResource(R.string.artifact_sqlite_schema_empty))
        } else {
            val pkLabel = stringResource(R.string.artifact_sqlite_primary_key)
            SettingsGroup {
                columns.forEachIndexed { index, column ->
                    val supporting =
                        when {
                            column.declaredType.isNotEmpty() && column.isPrimaryKey ->
                                stringResource(
                                    UiR.string.okou_metadata,
                                    column.declaredType,
                                    pkLabel,
                                )
                            column.declaredType.isNotEmpty() -> column.declaredType
                            column.isPrimaryKey -> pkLabel
                            else -> null
                        }
                    OkouListItem(
                        modifier = Modifier.fillMaxWidth(),
                        supportingContent = supporting?.let { { Text(it) } },
                    ) {
                        Text(column.name)
                    }
                    if (index < columns.lastIndex)
                        SettingsDivider(startInset = OkouListDefaults.DividerInset)
                }
            }
            if (schemaObject.hasMoreColumns) {
                val locale = LocalLocale.current.platformLocale
                val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
                SettingsSheetDescription(
                    stringResource(
                        R.string.artifact_sqlite_truncated_columns,
                        numberFormat.format(columns.size),
                    ),
                )
            }
        }
    }
}

@Composable
private fun SqliteTableLoadingSkeleton(table: SqliteSchemaObject, canExport: Boolean) {
    val visible = rememberPreparationSkeleton(preparing = true)
    if (!visible) return
    val interactive = LocalDestinationInteractive.current
    val loadingLabel = stringResource(MediaR.string.artifact_preview_loading)
    val colors = MaterialTheme.colorScheme
    val okou = LocalOkouColors.current
    // Estimate the notice from the overview. Only the page can confirm the final projection.
    val storedColumns = table.storedColumnCount.coerceIn(1, MAX_SQLITE_COLUMNS)
    val rowLimit = sqlitePreviewRowLimit(storedColumns)
    Column(
        Modifier.fillMaxSize()
            .semantics(mergeDescendants = true) {
                contentDescription = loadingLabel
                if (interactive) liveRegion = LiveRegionMode.Polite
            }
            .testTag("artifact_sqlite_table_loading"),
    ) {
        SqliteTableTruncationNotice(
            rowLimit = rowLimit.takeIf { (table.rowCount ?: 0) > it },
            columnLimit =
                storedColumns.takeIf { table.storedColumnCount > it && table.rowCount != 0 },
            canExport = canExport,
            loading = true,
        )
        // Bound work on wide tables until actual cell values determine the column widths.
        val columns = storedColumns.coerceAtMost(4)
        repeat(6) { index ->
            val header = index == 0
            if (!header)
                HorizontalDivider(thickness = OkouSpace.hairline, color = colors.outlineVariant)
            val fill =
                when {
                    header -> okou.fillSelected
                    index % 2 == 0 -> okou.fillHover
                    else -> colors.background
                }
            val row = if (header) Modifier.testTag("artifact_sqlite_loading_header") else Modifier
            Row(
                row.fillMaxWidth()
                    .background(fill)
                    .heightIn(
                        min = if (header && table.rowCount != 1) TableHeaderMinHeight else 0.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(columns) {
                    OkouSkeletonLine(
                        MaterialTheme.typography.bodyMedium.lineHeight,
                        Modifier.weight(1f).padding(StructuredTableCellPadding),
                        Modifier.fillMaxWidth(if (header) .55f else .8f),
                    )
                }
            }
        }
    }
}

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
    return stringResource(UiR.string.okou_metadata, columnsPart, rowsPart)
}

@Composable
private fun SqliteTableTruncationNotice(
    rowLimit: Int?,
    columnLimit: Int?,
    canExport: Boolean,
    loading: Boolean = false,
) {
    val firstLimit = rowLimit ?: columnLimit ?: return
    val locale = LocalLocale.current.platformLocale
    val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val firstLabel = numberFormat.format(firstLimit)
    val notice =
        when {
            rowLimit != null && columnLimit != null ->
                stringResource(
                    if (canExport) R.string.artifact_sqlite_truncated_rows_and_columns_exportable
                    else R.string.artifact_sqlite_truncated_rows_and_columns,
                    firstLabel,
                    numberFormat.format(columnLimit),
                )
            rowLimit != null ->
                stringResource(
                    if (canExport) R.string.artifact_table_truncated_exportable
                    else R.string.artifact_table_truncated,
                    firstLabel,
                )
            else ->
                stringResource(
                    if (canExport) R.string.artifact_sqlite_truncated_columns_exportable
                    else R.string.artifact_sqlite_truncated_columns,
                    firstLabel,
                )
        }
    val style = MaterialTheme.typography.bodyMedium
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = notice,
            modifier =
                if (loading) Modifier.clearAndSetSemantics {}.alpha(0f)
                else Modifier.testTag("artifact_sqlite_truncation_notice"),
            style = style,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (loading) OkouSkeletonLine(style.lineHeight, Modifier.fillMaxWidth(.8f))
    }
    HorizontalDivider(
        thickness = OkouSpace.hairline,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}
