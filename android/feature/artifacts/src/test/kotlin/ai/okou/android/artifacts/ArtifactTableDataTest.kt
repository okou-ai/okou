package ai.okou.android.artifacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactTableDataTest {
    @Test
    fun toggleColumnCyclesAscDescUnsortedAndResetsOnColumnChange() {
        val initial: TableSortState? = null
        val asc = initial.toggleColumn(1)
        assertEquals(TableSortState(1, TableSortDirection.Ascending), asc)
        assertEquals(TableSortDirection.Ascending, asc.directionFor(1))
        assertNull(asc.directionFor(0))

        val desc = asc.toggleColumn(1)
        assertEquals(TableSortState(1, TableSortDirection.Descending), desc)
        assertEquals(TableSortDirection.Descending, desc.directionFor(1))

        val cleared = desc.toggleColumn(1)
        assertNull(cleared)

        val switched = desc.toggleColumn(2)
        assertEquals(TableSortState(2, TableSortDirection.Ascending), switched)
    }

    @Test
    fun parseTableNumberHandlesExact64BitIntegersFloatsZeroNormalizationAndRejectsInvalidTokens() {
        assertEquals(TableNumber.IntValue(0L), parseTableNumber("0"))
        assertEquals(TableNumber.IntValue(-42L), parseTableNumber(" -42 "))
        assertEquals(TableNumber.IntValue(100L), parseTableNumber("+100"))
        val bigA = checkNotNull(parseTableNumber("9007199254740992"))
        val bigB = checkNotNull(parseTableNumber("9007199254740993"))
        assertTrue(bigA is TableNumber.IntValue)
        assertTrue(bigB is TableNumber.IntValue)
        assertTrue(bigB > bigA)

        val floatMatch = checkNotNull(parseTableNumber("9007199254740992.0"))
        assertTrue(floatMatch is TableNumber.DoubleValue)
        assertEquals(0, bigA.compareTo(floatMatch))
        assertTrue(bigB > floatMatch)

        assertEquals(TableNumber.DoubleValue(0.0), parseTableNumber("-0.0"))
        assertEquals(TableNumber.DoubleValue(0.5), parseTableNumber(".5"))
        assertEquals(TableNumber.DoubleValue(1.0), parseTableNumber("1."))
        assertEquals(TableNumber.DoubleValue(0.0015), parseTableNumber("1.5e-3"))
        assertEquals(TableNumber.DoubleValue(-20000.0), parseTableNumber(" -2E+4 "))
        assertTrue(isNumericTableCell("3.14"))

        val invalid =
            listOf(
                "",
                "   ",
                "+",
                "-",
                ".",
                "+.",
                "-.",
                "1.2.3",
                "1\n2",
                "\u0661\u0662\u0663",
                "1e",
                "1e+",
                "10d",
                "3f",
                "3F",
                "0x10",
                "NaN",
                "Infinity",
                "-Infinity",
                "1e999999",
                "1".repeat(65),
                "$100",
                "1,200",
            )
        for (token in invalid) {
            assertNull("Expected null for '$token'", parseTableNumber(token))
            assertFalse("Expected non-numeric for '$token'", isNumericTableCell(token))
        }
    }

    @Test
    fun sortCsvTableRowsSortsNumericTextKeepsBlanksLastAndPreservesTieOrder() {
        val dataRows =
            listOf(
                listOf("beta", "10", "first"),
                listOf("   ", "", "blank"),
                listOf("Alpha", "-5", "second"),
                listOf("alpha", "2", "third"),
                listOf("Cara", "2.0", "fourth"),
            )

        val numericAsc = sortCsvTableRows(dataRows, TableSortState(1, TableSortDirection.Ascending))
        assertEquals(
            listOf("second", "third", "fourth", "first", "blank"),
            numericAsc.map { it[2] },
        )

        val numericDesc =
            sortCsvTableRows(dataRows, TableSortState(1, TableSortDirection.Descending))
        assertEquals(
            listOf("first", "third", "fourth", "second", "blank"),
            numericDesc.map { it[2] },
        )

        val textAsc = sortCsvTableRows(dataRows, TableSortState(0, TableSortDirection.Ascending))
        assertEquals(
            listOf("second", "third", "first", "fourth", "blank"),
            textAsc.map { it[2] },
        )

        val textDesc = sortCsvTableRows(dataRows, TableSortState(0, TableSortDirection.Descending))
        assertEquals(
            listOf("fourth", "first", "second", "third", "blank"),
            textDesc.map { it[2] },
        )

        // Mixed column: numbers rank before text in ascending, and blanks stay last in both.
        val mixed =
            listOf(
                listOf("zeta"),
                listOf(""),
                listOf("100"),
                listOf("20"),
                listOf("alpha"),
            )
        assertEquals(
            listOf("20", "100", "alpha", "zeta", ""),
            sortCsvTableRows(mixed, TableSortState(0, TableSortDirection.Ascending)).map { it[0] },
        )
        assertEquals(
            listOf("zeta", "alpha", "100", "20", ""),
            sortCsvTableRows(mixed, TableSortState(0, TableSortDirection.Descending)).map { it[0] },
        )
    }

    @Test
    fun filterAndSortCsvTableRowsComposesFilteringWithSorting() {
        val rows =
            listOf(
                listOf("Name", "Score", "Team"),
                listOf("Ada", "30", "Core"),
                listOf("Bob", "5", "Core"),
                listOf("Cara", "12", "Mobile"),
                listOf("Dan", "", "Core"),
            )

        val asc =
            filterAndSortCsvTableRows(
                rows = rows,
                query = "core",
                sort = TableSortState(1, TableSortDirection.Ascending),
            )
        assertEquals(listOf("Bob", "Ada", "Dan"), asc.map { it[0] })

        val desc =
            filterAndSortCsvTableRows(
                rows = rows,
                query = "core",
                sort = TableSortState(1, TableSortDirection.Descending),
            )
        assertEquals(listOf("Ada", "Bob", "Dan"), desc.map { it[0] })
    }

    @Test
    fun filterAndSortSqliteRowsSortsTypedCellsKeepsNullLastAndComposesWithFilter() {
        val rawRows =
            listOf(
                listOf(
                    SqliteCellValue.Number("9007199254740993"),
                    SqliteCellValue.Text("beta"),
                    SqliteCellValue.Blob(16L),
                ),
                listOf(
                    SqliteCellValue.Null,
                    SqliteCellValue.Null,
                    SqliteCellValue.Null,
                ),
                listOf(
                    SqliteCellValue.Number("9007199254740992"),
                    SqliteCellValue.Text(""),
                    SqliteCellValue.Blob(4L),
                ),
                listOf(
                    SqliteCellValue.Text("note"),
                    SqliteCellValue.Text("Alpha"),
                    SqliteCellValue.Blob(8L),
                ),
            )
        val formattedRows =
            listOf(
                listOf("9007199254740993", "beta", "[BLOB, 16 B]"),
                listOf("NULL", "NULL", "NULL"),
                listOf("9007199254740992", "", "[BLOB, 4 B]"),
                listOf("note", "Alpha", "[BLOB, 8 B]"),
            )

        // Column 0: exact 64-bit integer ordering, Number < Text, Null always last.
        val col0Asc =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "",
                TableSortState(0, TableSortDirection.Ascending),
            )
        assertEquals(listOf(2, 0, 3, 1), col0Asc.map { it.originalIndex })

        val col0Desc =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "",
                TableSortState(0, TableSortDirection.Descending),
            )
        assertEquals(listOf(3, 0, 2, 1), col0Desc.map { it.originalIndex })

        // Column 1: empty string "" sorts as Text (before "Alpha"), while NULL stays last.
        val col1Asc =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "",
                TableSortState(1, TableSortDirection.Ascending),
            )
        assertEquals(listOf(2, 3, 0, 1), col1Asc.map { it.originalIndex })

        // Column 2: BLOB sorts by byteLength, NULL stays last in both directions.
        val col2Desc =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "",
                TableSortState(2, TableSortDirection.Descending),
            )
        assertEquals(listOf(0, 3, 2, 1), col2Desc.map { it.originalIndex })

        // Filter on formatted "[BLOB," combined with ascending byteLength sort.
        val filteredBlobs =
            filterAndSortSqliteRows(
                rawRows,
                formattedRows,
                "blob",
                TableSortState(2, TableSortDirection.Ascending),
            )
        assertEquals(listOf(2, 3, 0), filteredBlobs.map { it.originalIndex })

        // Filter matching formatted "NULL".
        val filteredNull = filterAndSortSqliteRows(rawRows, formattedRows, "null", null)
        assertEquals(listOf(1), filteredNull.map { it.originalIndex })
    }
}
