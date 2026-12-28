package ai.okou.android.artifacts

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.feature.artifacts.R
import ai.okou.android.updateFocusOutline
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_TABLE_NUMBER_CHARS = 64
private val StrictTableNumberPattern =
    Regex("""[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?""")

private val TableSortIconWidth = 16.dp
private val TableSortIconGap = 4.dp
internal val TableHeaderSortIndicatorWidth = TableSortIconWidth + TableSortIconGap
internal val TableHeaderMinHeight = 48.dp

enum class TableSortDirection {
    Ascending,
    Descending,
}

data class TableSortState(val columnIndex: Int, val direction: TableSortDirection)

fun TableSortState?.toggleColumn(columnIndex: Int): TableSortState? =
    when {
        this == null || this.columnIndex != columnIndex ->
            TableSortState(columnIndex, TableSortDirection.Ascending)
        direction == TableSortDirection.Ascending ->
            TableSortState(columnIndex, TableSortDirection.Descending)
        else -> null
    }

fun TableSortState?.directionFor(columnIndex: Int): TableSortDirection? =
    this?.takeIf { it.columnIndex == columnIndex }?.direction

sealed interface TableNumber : Comparable<TableNumber> {
    data class IntValue(val value: Long) : TableNumber {
        override fun compareTo(other: TableNumber): Int =
            when (other) {
                is IntValue -> value.compareTo(other.value)
                is DoubleValue ->
                    BigDecimal.valueOf(value).compareTo(BigDecimal.valueOf(other.value))
            }
    }

    data class DoubleValue(val value: Double) : TableNumber {
        override fun compareTo(other: TableNumber): Int =
            when (other) {
                is IntValue -> BigDecimal.valueOf(value).compareTo(BigDecimal.valueOf(other.value))
                is DoubleValue -> value.compareTo(other.value)
            }
    }
}

/**
 * Parses strict ASCII decimal numbers for numeric sorting and tabular numeral detection. Rejects
 * blank text, oversized tokens, Java float/double suffixes (`f`/`d`), hex literals, `NaN`, and
 * `Infinity`. Preserves exact 64-bit integer precision via [TableNumber.IntValue].
 */
fun parseTableNumber(raw: String): TableNumber? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > MAX_TABLE_NUMBER_CHARS) return null
    if (!StrictTableNumberPattern.matches(trimmed)) return null
    val integer = trimmed.toLongOrNull()
    if (integer != null) return TableNumber.IntValue(integer)
    val parsed = trimmed.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
    return TableNumber.DoubleValue(if (parsed == 0.0) 0.0 else parsed)
}

fun isNumericTableCell(raw: String): Boolean = parseTableNumber(raw) != null

private sealed interface TableSortKey {
    data object Missing : TableSortKey

    data class Numeric(val number: TableNumber) : TableSortKey

    data class Text(val value: String) : TableSortKey

    data class Blob(val byteLength: Long) : TableSortKey
}

private fun TableSortKey.typeRank(): Int =
    when (this) {
        is TableSortKey.Numeric -> 0
        is TableSortKey.Text -> 1
        is TableSortKey.Blob -> 2
        TableSortKey.Missing -> 3
    }

private fun compareTableSortKeys(
    left: TableSortKey,
    right: TableSortKey,
    direction: TableSortDirection,
): Int {
    if (left === TableSortKey.Missing && right === TableSortKey.Missing) return 0
    if (left === TableSortKey.Missing) return 1
    if (right === TableSortKey.Missing) return -1
    val ascending =
        when {
            left is TableSortKey.Numeric && right is TableSortKey.Numeric ->
                left.number.compareTo(right.number)
            left is TableSortKey.Text && right is TableSortKey.Text ->
                left.value.compareTo(right.value, ignoreCase = true)
            left is TableSortKey.Blob && right is TableSortKey.Blob ->
                left.byteLength.compareTo(right.byteLength)
            else -> left.typeRank().compareTo(right.typeRank())
        }
    return if (direction == TableSortDirection.Ascending) ascending else -ascending
}

private fun csvCellSortKey(cell: String?): TableSortKey {
    if (cell == null || cell.isBlank()) return TableSortKey.Missing
    return parseTableNumber(cell)?.let(TableSortKey::Numeric) ?: TableSortKey.Text(cell)
}

private fun sqliteCellSortKey(cell: SqliteCellValue?): TableSortKey =
    when (cell) {
        null,
        SqliteCellValue.Null -> TableSortKey.Missing
        is SqliteCellValue.Number ->
            parseTableNumber(cell.value)?.let(TableSortKey::Numeric)
                ?: TableSortKey.Text(cell.value)
        is SqliteCellValue.Text -> TableSortKey.Text(cell.value)
        is SqliteCellValue.Blob -> TableSortKey.Blob(cell.byteLength)
    }

fun sortCsvTableRows(
    dataRows: List<List<String>>,
    sort: TableSortState?,
): List<List<String>> {
    if (sort == null || dataRows.size <= 1 || sort.columnIndex < 0) return dataRows
    val col = sort.columnIndex
    return dataRows
        .map { row -> row to csvCellSortKey(row.getOrNull(col)) }
        .sortedWith { a, b -> compareTableSortKeys(a.second, b.second, sort.direction) }
        .map { it.first }
}

fun filterAndSortCsvTableRows(
    rows: List<List<String>>,
    query: String,
    sort: TableSortState?,
): List<List<String>> = sortCsvTableRows(filterTableDataRows(rows, query), sort)

data class SqliteDisplayedRow(
    val originalIndex: Int,
    val cells: List<SqliteCellValue>,
    val formattedCells: List<String>,
)

fun filterAndSortSqliteRows(
    rows: List<List<SqliteCellValue>>,
    formattedDataRows: List<List<String>>,
    query: String,
    sort: TableSortState?,
): List<SqliteDisplayedRow> {
    val count = minOf(rows.size, formattedDataRows.size)
    if (count == 0) return emptyList()
    val hasQuery = query.isNotBlank()
    val matched =
        buildList(count) {
            for (index in 0 until count) {
                val formatted = formattedDataRows[index]
                if (!hasQuery || formatted.any { it.contains(query, ignoreCase = true) }) {
                    add(SqliteDisplayedRow(index, rows[index], formatted))
                }
            }
        }
    if (sort == null || matched.size <= 1 || sort.columnIndex < 0) return matched
    val col = sort.columnIndex
    return matched
        .map { item -> item to sqliteCellSortKey(item.cells.getOrNull(col)) }
        .sortedWith { a, b -> compareTableSortKeys(a.second, b.second, sort.direction) }
        .map { it.first }
}

private data class AppliedTableRows<T>(
    val query: String,
    val sort: TableSortState?,
    val rows: List<T>,
)

internal data class TableDisplayState<T>(
    val sortState: TableSortState?,
    val appliedQuery: String,
    val appliedSort: TableSortState?,
    val rows: List<T>,
    val activeHighlightQuery: String,
    val emptyFilter: Boolean,
    val onToggleColumn: (Int) -> Unit,
)

private data class FilteredRows(override val matched: Int, override val total: Int) :
    PreviewFindStatus.Filtered

@Composable
internal fun <T> rememberTableDisplayState(
    tableKey: Any,
    allRows: List<T>,
    find: PreviewFindController?,
    active: Boolean = true,
    transform: (query: String, sort: TableSortState?) -> List<T>,
): TableDisplayState<T> {
    val activeFind = find?.takeIf { active && it.isOpen }
    val filterQuery = activeFind?.debouncedQuery.orEmpty()
    val totalRows = allRows.size
    var sortState by remember(tableKey) { mutableStateOf<TableSortState?>(null) }
    var applied by
        remember(tableKey, allRows) { mutableStateOf(AppliedTableRows("", null, allRows)) }
    val latestTransform by rememberUpdatedState(transform)

    LaunchedEffect(tableKey, allRows, activeFind, filterQuery, sortState) {
        val hasQuery = activeFind != null && filterQuery.isNotBlank()
        if (!hasQuery && sortState == null) {
            applied = AppliedTableRows("", null, allRows)
            activeFind?.updateStatus(PreviewFindStatus.Idle)
            return@LaunchedEffect
        }
        val effectiveQuery = if (hasQuery) filterQuery else ""
        val processed =
            withContext(Dispatchers.Default) { latestTransform(effectiveQuery, sortState) }
        applied = AppliedTableRows(effectiveQuery, sortState, processed)
        if (hasQuery) {
            activeFind.updateStatus(FilteredRows(matched = processed.size, total = totalRows))
        } else {
            activeFind?.updateStatus(PreviewFindStatus.Idle)
        }
    }

    val activeHighlightQuery =
        if (activeFind != null && applied.query == filterQuery) filterQuery else ""
    val emptyFilter =
        filterQuery.isNotBlank() && applied.query == filterQuery && applied.rows.isEmpty()
    val onToggleColumn =
        remember(tableKey) { { column: Int -> sortState = sortState.toggleColumn(column) } }

    return TableDisplayState(
        sortState = sortState,
        appliedQuery = applied.query,
        appliedSort = applied.sort,
        rows = applied.rows,
        activeHighlightQuery = activeHighlightQuery,
        emptyFilter = emptyFilter,
        onToggleColumn = onToggleColumn,
    )
}

@Composable
internal fun TableCellText(
    text: String,
    highlightQuery: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
) {
    if (highlightQuery.isBlank()) {
        Text(text = text, modifier = modifier, style = style, color = color)
    } else {
        val colors = MaterialTheme.colorScheme
        val highlighted =
            remember(text, highlightQuery, colors.secondaryContainer, colors.onSecondaryContainer) {
                highlightInlineMatches(
                    text,
                    highlightQuery,
                    colors.secondaryContainer,
                    colors.onSecondaryContainer,
                )
            }
        Text(text = highlighted, modifier = modifier, style = style, color = color)
    }
}

@Composable
internal fun TableHeaderRow(
    titles: List<String>,
    widths: List<Dp>,
    sortState: TableSortState?,
    hasSortableRows: Boolean,
    interactive: Boolean,
    style: TextStyle,
    onToggleColumn: (Int) -> Unit,
    rowTag: String,
    cellTagPrefix: String,
    modifier: Modifier = Modifier,
) {
    DisableSelection {
        Row(
            modifier
                .height(IntrinsicSize.Min)
                // The web table's header row sits on the neutral selected layer.
                .background(LocalOkouColors.current.fillSelected)
                .testTag(rowTag),
        ) {
            for ((columnIndex, title) in titles.withIndex()) {
                TableColumnHeaderCell(
                    title = title,
                    width = widths[columnIndex],
                    sortDirection = sortState.directionFor(columnIndex),
                    hasSortableRows = hasSortableRows,
                    interactive = interactive,
                    style = style,
                    onToggleSort = { onToggleColumn(columnIndex) },
                    testTag = "$cellTagPrefix$columnIndex",
                )
            }
        }
    }
}

@Composable
private fun TableColumnHeaderCell(
    title: String,
    width: Dp,
    sortDirection: TableSortDirection?,
    hasSortableRows: Boolean,
    interactive: Boolean,
    style: TextStyle,
    onToggleSort: () -> Unit,
    testTag: String,
) {
    val colors = MaterialTheme.colorScheme
    val clickable = hasSortableRows && interactive
    val interactionModifier =
        if (clickable) {
            val stateLabel =
                when (sortDirection) {
                    TableSortDirection.Ascending ->
                        stringResource(R.string.artifact_table_sorted_ascending)
                    TableSortDirection.Descending ->
                        stringResource(R.string.artifact_table_sorted_descending)
                    null -> stringResource(R.string.artifact_table_not_sorted)
                }
            val clickLabel =
                when (sortDirection) {
                    TableSortDirection.Ascending ->
                        stringResource(R.string.artifact_table_sort_descending)
                    TableSortDirection.Descending ->
                        stringResource(R.string.artifact_table_sort_clear)
                    null -> stringResource(R.string.artifact_table_sort_ascending)
                }
            Modifier.updateFocusOutline(RectangleShape, colors.onSurface)
                .clickable(onClickLabel = clickLabel, role = Role.Button, onClick = onToggleSort)
                .semantics(mergeDescendants = true) { stateDescription = stateLabel }
        } else {
            Modifier
        }
    val heightModifier =
        if (hasSortableRows) Modifier.heightIn(min = TableHeaderMinHeight) else Modifier
    Row(
        modifier =
            Modifier.width(width)
                .fillMaxHeight()
                .then(heightModifier)
                .then(interactionModifier)
                .padding(StructuredTableCellPadding)
                .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TableSortIconGap),
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f, fill = false),
            style = style,
            color = colors.onSurface,
        )
        if (sortDirection != null) {
            Icon(
                painter =
                    painterResource(
                        if (sortDirection == TableSortDirection.Ascending) {
                            UiR.drawable.okou_ic_arrow_upward
                        } else {
                            UiR.drawable.okou_ic_arrow_downward
                        },
                    ),
                contentDescription = null,
                modifier = Modifier.size(TableSortIconWidth),
                // Sorting is a view state, not a commit: ink, never amber.
                tint = colors.onSurface,
            )
        } else if (hasSortableRows) {
            Spacer(Modifier.size(TableSortIconWidth))
        }
    }
}
