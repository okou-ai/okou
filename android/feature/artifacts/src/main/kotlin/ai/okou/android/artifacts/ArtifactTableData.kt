package ai.okou.android.artifacts

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R
import ai.okou.android.updateFocusOutline
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

private const val MAX_TABLE_NUMBER_CHARS = 64

internal val TableSortIconWidth = 16.dp
internal val TableSortIconGap = 4.dp
internal val TableHeaderSortIndicatorWidth = TableSortIconWidth + TableSortIconGap
private val TableHeaderMinHeight = 48.dp

enum class TableSortDirection {
    Ascending,
    Descending,
}

data class TableSortState(val columnIndex: Int, val direction: TableSortDirection) {
    fun toggle(column: Int): TableSortState? =
        when {
            columnIndex != column -> TableSortState(column, TableSortDirection.Ascending)
            direction == TableSortDirection.Ascending ->
                TableSortState(column, TableSortDirection.Descending)
            else -> null
        }
}

fun TableSortState?.toggleColumn(columnIndex: Int): TableSortState? =
    if (this == null) {
        TableSortState(columnIndex, TableSortDirection.Ascending)
    } else {
        toggle(columnIndex)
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
    var index = 0
    if (trimmed[index] == '+' || trimmed[index] == '-') {
        index++
        if (index >= trimmed.length) return null
    }
    var integerDigits = 0
    while (index < trimmed.length && trimmed[index] in '0'..'9') {
        integerDigits++
        index++
    }
    var hasDecimalOrExponent = false
    var fractionDigits = 0
    if (index < trimmed.length && trimmed[index] == '.') {
        hasDecimalOrExponent = true
        index++
        while (index < trimmed.length && trimmed[index] in '0'..'9') {
            fractionDigits++
            index++
        }
    }
    if (integerDigits == 0 && fractionDigits == 0) return null
    if (index < trimmed.length && (trimmed[index] == 'e' || trimmed[index] == 'E')) {
        hasDecimalOrExponent = true
        index++
        if (index < trimmed.length && (trimmed[index] == '+' || trimmed[index] == '-')) {
            index++
        }
        var exponentDigits = 0
        while (index < trimmed.length && trimmed[index] in '0'..'9') {
            exponentDigits++
            index++
        }
        if (exponentDigits == 0) return null
    }
    if (index != trimmed.length) return null
    if (!hasDecimalOrExponent) {
        val integer = trimmed.toLongOrNull()
        if (integer != null) return TableNumber.IntValue(integer)
    }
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

@Composable
internal fun TableColumnHeaderCell(
    title: String,
    width: Dp,
    sortDirection: TableSortDirection?,
    hasSortableRows: Boolean,
    interactive: Boolean,
    style: TextStyle,
    onToggleSort: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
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
            Modifier.updateFocusOutline(RectangleShape, colors.onSurface, keyboardOnly = true)
                .clickable(onClickLabel = clickLabel, role = Role.Button, onClick = onToggleSort)
                .semantics(mergeDescendants = true) { stateDescription = stateLabel }
        } else {
            Modifier
        }
    val heightModifier =
        if (hasSortableRows) Modifier.heightIn(min = TableHeaderMinHeight) else Modifier
    Row(
        modifier =
            modifier
                .width(width)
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
                tint = colors.primary,
            )
        } else if (hasSortableRows) {
            Spacer(Modifier.size(TableSortIconWidth))
        }
    }
}
