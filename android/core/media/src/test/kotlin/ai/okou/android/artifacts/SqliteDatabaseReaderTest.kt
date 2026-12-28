package ai.okou.android.artifacts

import ai.okou.android.artifacts.SqliteDatabaseReader as DatabaseReader
import ai.okou.android.artifacts.SqliteInspectResult as InspectResult
import ai.okou.android.artifacts.SqliteTableReadResult as TableResult
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class SqliteDatabaseReaderTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun createDatabase(name: String, vararg statements: String): File {
        val file = File(temporary.newFolder(), name)
        BundledSQLiteDriver().open(file.path).use { for (sql in statements) it.execSQL(sql) }
        return file
    }

    private suspend fun inspectReady(db: File): SqliteDatabaseIndex {
        val result = DatabaseReader.inspectSchema(db)
        assertTrue("Expected Ready, got $result", result is InspectResult.Ready)
        return (result as InspectResult.Ready).index
    }

    @Test
    fun detectsSqliteCandidatesAndMimeTypes() {
        assertEquals("application/vnd.sqlite3", sqliteMimeTypeForFilename("app.sqlite"))
        assertEquals("application/vnd.sqlite3", sqliteMimeTypeForFilename("dir/data.SQLITE3"))
        assertEquals("application/vnd.sqlite3", sqliteMimeTypeForFilename("backup.db"))
        assertNull(sqliteMimeTypeForFilename("notes.txt"))
        assertNull(sqliteMimeTypeForFilename(".db"))

        assertTrue(isSqliteCandidate("application/vnd.sqlite3", "blob"))
        assertTrue(isSqliteCandidate("application/x-sqlite3; charset=binary", "blob"))
        assertTrue(isSqliteCandidate("application/sqlite3", "blob"))
        assertTrue(isSqliteCandidate("application/octet-stream", "analytics.sqlite"))
        assertTrue(isSqliteCandidate("", "legacy.db"))
        assertFalse(isSqliteCandidate("text/plain", "notes.db"))
        assertFalse(isSqliteCandidate("application/zip", "archive.db"))
        assertFalse(isSqliteCandidate("application/octet-stream", "archive.zip"))
    }

    @Test
    fun inspectsTablesViewsAndVirtualTablesWithoutExecutingViews() = runTest {
        val db =
            createDatabase(
                "mixed.sqlite",
                "CREATE TABLE users (id INTEGER PRIMARY KEY, name TEXT NOT NULL)",
                "INSERT INTO users VALUES (1, 'Ada'), (2, 'Grace')",
                "CREATE TABLE pragma_table_list (entry TEXT)",
                "CREATE VIEW active_users AS SELECT id, name FROM users",
                "CREATE VIEW broken_view AS SELECT * FROM missing_table",
                "CREATE VIRTUAL TABLE docs_fts USING fts5(title, body)",
            )

        val index = inspectReady(db)
        assertEquals(db.length(), index.fileSizeBytes)
        assertFalse(index.truncatedObjects)

        val tableNames = index.tables.map { it.name }
        assertTrue("users" in tableNames)
        assertTrue("pragma_table_list" in tableNames)
        assertFalse("docs_fts" in tableNames)
        val users = index.tables.first { it.name == "users" }
        assertEquals(2, users.rowCount)
        assertFalse(users.rowCountCapped)
        val expected =
            listOf(
                SqliteColumn("id", "INTEGER", isPrimaryKey = true),
                SqliteColumn("name", "TEXT", isPrimaryKey = false),
            )
        assertEquals(expected, users.columns)

        assertEquals(listOf("active_users", "broken_view"), index.views.map { it.name })
        val activeView = index.views[0]
        assertNull(activeView.rowCount)
        assertEquals(listOf("id", "name"), activeView.columns.map { it.name })
        val brokenView = index.views[1]
        assertNull(brokenView.rowCount)
        assertTrue(brokenView.columns.isEmpty())

        assertEquals(listOf("docs_fts"), index.unsupportedObjects.map { it.name })
        val virtual = index.unsupportedObjects.single()
        assertEquals(SqliteObjectKind.VirtualTable, virtual.kind)
        assertTrue(virtual.columns.isEmpty())
        assertNull(virtual.rowCount)
        assertEquals(TableResult.Unsupported, DatabaseReader.readTablePage(db, virtual))
        assertEquals(TableResult.Unsupported, DatabaseReader.readTablePage(db, activeView))

        val refreshed = inspectReady(db).tables.first { it.name == "users" }
        val page = (DatabaseReader.readTablePage(db, refreshed) as TableResult.Ready).page
        assertEquals(SqliteCellValue.Text("Ada"), page.rows.first()[1])
    }

    @Test
    fun refusesAViewThatReplacedAnInspectedTable() = runTest {
        val db = createDatabase("changed.db", "CREATE TABLE items (label TEXT)")
        val items = inspectReady(db).tables.single()
        BundledSQLiteDriver().open(db.path).use { conn ->
            conn.execSQL("DROP TABLE items")
            conn.execSQL("CREATE VIEW items AS SELECT 'view' AS label")
        }

        assertEquals(TableResult.Unsupported, DatabaseReader.readTablePage(db, items))
    }

    @Test
    fun recognizesVirtualTablesWithCommentsInStoredSql() = runTest {
        val ddl = "CREATE /* search */ VIRTUAL -- index\n TABLE docs USING fts5(title)"
        // SQLite normalizes CREATE prefixes. Preserve the comments in this fixture on disk.
        val db =
            createDatabase(
                "commented.db",
                "CREATE VIRTUAL TABLE docs USING fts5(title)",
                "PRAGMA writable_schema = ON",
                "UPDATE sqlite_schema SET sql = '$ddl' WHERE name = 'docs'",
                "PRAGMA writable_schema = OFF",
            )
        BundledSQLiteDriver().open(db.path).use { conn ->
            conn.prepare("SELECT sql FROM sqlite_schema WHERE name = 'docs'").use { stmt ->
                assertTrue(stmt.step())
                assertEquals(ddl, stmt.getText(0))
            }
        }

        val virtual = inspectReady(db).unsupportedObjects.single()
        assertEquals("docs", virtual.name)
        assertNull(virtual.rowCount)
        assertEquals(TableResult.Unsupported, DatabaseReader.readTablePage(db, virtual))
    }

    @Test
    fun capsTableRowCountAtOneThousandPlus() = runTest {
        val db =
            createDatabase(
                "counts.sqlite",
                "CREATE TABLE many (id INTEGER PRIMARY KEY)",
                "WITH RECURSIVE cnt(x) AS (VALUES(1) UNION ALL SELECT x + 1 FROM cnt WHERE x < 1001) " +
                    "INSERT INTO many SELECT x FROM cnt",
                "CREATE TABLE at_limit AS SELECT id FROM many LIMIT 1000",
                "CREATE TABLE few AS SELECT id FROM many LIMIT 3",
                "CREATE TABLE empty_table (id INTEGER PRIMARY KEY)",
                "CREATE VIEW many_view AS SELECT id FROM many",
            )

        val index = inspectReady(db)
        val tables = index.tables.associateBy { it.name }
        fun assertCount(name: String, expected: Int, capped: Boolean) {
            val table = tables.getValue(name)
            assertEquals(name, expected, table.rowCount)
            assertEquals(name, capped, table.rowCountCapped)
        }

        assertCount("empty_table", 0, capped = false)
        assertCount("few", 3, capped = false)
        assertCount("at_limit", 1_000, capped = false)
        assertCount("many", 1_000, capped = true)
        assertNull(index.views.single().rowCount)
    }

    @Test
    fun opensWalDatabaseReadOnlyWithoutCreatingSidecarFiles() = runTest {
        val dir = temporary.newFolder()
        val db = File(dir, "wal.sqlite")
        BundledSQLiteDriver().open(db.path).use { connection ->
            connection.execSQL("PRAGMA journal_mode = WAL")
            connection.execSQL("CREATE TABLE items (id INTEGER PRIMARY KEY, label TEXT)")
            connection.execSQL("INSERT INTO items VALUES (1, 'one')")
            connection.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
        }
        File(dir, "wal.sqlite-wal").delete()
        File(dir, "wal.sqlite-shm").delete()
        File(dir, "wal.sqlite-journal").delete()

        val page = DatabaseReader.readTablePage(db, inspectReady(db).tables.single())
        assertEquals(1, (page as TableResult.Ready).page.rows.size)

        assertFalse(File(dir, "wal.sqlite-wal").exists())
        assertFalse(File(dir, "wal.sqlite-shm").exists())
        assertFalse(File(dir, "wal.sqlite-journal").exists())
    }

    @Test
    fun opensThroughALinkedFolderButRefusesALinkedFile() = runTest {
        val db = createDatabase("real.sqlite", "CREATE TABLE items (id INTEGER PRIMARY KEY)")
        val links = temporary.newFolder().toPath()
        val folder = Files.createSymbolicLink(links.resolve("folder"), db.parentFile!!.toPath())
        val file = Files.createSymbolicLink(links.resolve("linked.sqlite"), db.toPath())

        val throughFolder = File(folder.toFile(), db.name)
        val inspect = DatabaseReader.inspectSchema(throughFolder)
        val table = (inspect as InspectResult.Ready).index.tables.single()
        assertTrue(DatabaseReader.readTablePage(throughFolder, table) is TableResult.Ready)
        assertEquals(InspectResult.Corrupt, DatabaseReader.inspectSchema(file.toFile()))
    }

    @Test
    fun readsAllSqliteValueTypesAndTruncatesLongTextAndBlobs() = runTest {
        val longText = "a".repeat(MAX_SQLITE_TEXT_CELL_CHARS + 50)
        val db =
            createDatabase(
                "types.sqlite",
                "CREATE TABLE samples (" +
                    "id INTEGER PRIMARY KEY, " +
                    "score REAL, " +
                    "note TEXT, " +
                    "raw BLOB, " +
                    "missing TEXT" +
                    ")",
                "INSERT INTO samples VALUES (42, 3.5, '$longText', X'0102030405', NULL)",
            )

        val table = inspectReady(db).tables.single()
        val ready = DatabaseReader.readTablePage(db, table) as TableResult.Ready
        val row = ready.page.rows.single()

        assertEquals(SqliteCellValue.Number("42"), row[0])
        assertEquals(SqliteCellValue.Number("3.5"), row[1])
        val textCell = row[2] as SqliteCellValue.Text
        assertEquals(MAX_SQLITE_TEXT_CELL_CHARS + 1, textCell.value.length)
        assertTrue(textCell.value.endsWith("…"))
        assertEquals(SqliteCellValue.Blob(5L), row[3])
        assertEquals(SqliteCellValue.Null, row[4])
    }

    @Test
    fun handlesQuotedSpecialCharacterAndUnicodeIdentifiersAndUriPaths() = runTest {
        assertEquals("/tmp/a%2520%231%3fx.db", encodeSqliteUriPath("/tmp/a%20#1?x.db"))
        assertEquals("\"order \"\"items\"\"\"", quoteSqliteIdentifier("order \"items\""))

        val db =
            createDatabase(
                "my db %20 #1?.sqlite",
                "CREATE TABLE \"order \"\"items\"\" 2026\" (" +
                    "\"select\" INTEGER PRIMARY KEY, " +
                    "\"用户 名称\" TEXT" +
                    ")",
                "INSERT INTO \"order \"\"items\"\" 2026\" VALUES (7, '小欧')",
            )

        val table = inspectReady(db).tables.single()
        assertEquals("order \"items\" 2026", table.name)
        assertEquals(1, table.rowCount)
        assertEquals(listOf("select", "用户 名称"), table.columns.map { it.name })

        val ready = DatabaseReader.readTablePage(db, table) as TableResult.Ready
        val expected = listOf(SqliteCellValue.Number("7"), SqliteCellValue.Text("小欧"))
        assertEquals(expected, ready.page.rows.single())
    }

    @Test
    fun boundsRowsByCellBudgetAndMarksTruncation() = runTest {
        val db =
            createDatabase(
                "rows.sqlite",
                "CREATE TABLE metrics (a INTEGER, b INTEGER, c INTEGER, d INTEGER)",
                "WITH RECURSIVE cnt(x) AS (VALUES(1) UNION ALL SELECT x + 1 FROM cnt WHERE x < 20) " +
                    "INSERT INTO metrics SELECT x, x, x, x FROM cnt",
            )
        val table = inspectReady(db).tables.single()

        val rowLimited =
            DatabaseReader.readTablePage(db, table, maxRows = 5, maxCells = 100)
                as TableResult.Ready
        assertEquals(5, rowLimited.page.rows.size)
        assertTrue(rowLimited.page.truncatedRows)
        assertFalse(rowLimited.page.truncatedColumns)

        val cellLimited =
            DatabaseReader.readTablePage(db, table, maxRows = 500, maxCells = 12)
                as TableResult.Ready
        assertEquals(3, cellLimited.page.rows.size)
        assertTrue(cellLimited.page.truncatedRows)
    }

    @Test
    fun boundsColumnsAndPreservesHasMoreColumns() = runTest {
        val columnDefs = (1..70).joinToString(", ") { "c$it INTEGER" }
        val db =
            createDatabase(
                "wide.sqlite",
                "CREATE TABLE wide ($columnDefs)",
                "INSERT INTO wide (${(1..70).joinToString(", ") { "c$it" }}) " +
                    "VALUES (${(1..70).joinToString(", ") { "$it" }})",
            )

        val table = inspectReady(db).tables.single()
        assertEquals(MAX_SQLITE_COLUMNS, table.columns.size)
        assertTrue(table.hasMoreColumns)

        val page =
            (DatabaseReader.readTablePage(db, table, maxColumns = 4) as TableResult.Ready).page
        assertEquals(listOf("c1", "c2", "c3", "c4"), page.columns.map { it.name })
        assertTrue(page.truncatedColumns)
        assertFalse(page.truncatedRows)
    }

    @Test
    fun schemaOverflowOnlyTruncatesThePreviewWhenStoredColumnsExceedTheLimit() = runTest {
        val columns = (1 until MAX_SQLITE_COLUMNS).joinToString(", ") { "c$it INTEGER" }
        val schema = "$columns, computed AS (c1 + 1) VIRTUAL, last_stored INTEGER"
        val db =
            createDatabase(
                "computed.sqlite",
                "CREATE TABLE fits ($schema)",
                "CREATE TABLE over ($schema, extra INTEGER)",
            )
        val tables = inspectReady(db).tables.associateBy { it.name }
        for (name in listOf("fits", "over")) {
            val table = tables.getValue(name)
            assertTrue(table.hasMoreColumns)
            assertEquals("computed", table.columns.last().name)
            val page = (DatabaseReader.readTablePage(db, table) as TableResult.Ready).page
            assertEquals("last_stored", page.columns.last().name)
            assertEquals(name == "over", page.truncatedColumns)
            assertEquals(page.truncatedColumns, table.storedColumnCount > MAX_SQLITE_COLUMNS)
        }
    }

    @Test
    fun capsInspectedObjectsAtTwoHundred() = runTest {
        val statements =
            (1..202).map { "CREATE TABLE t_${it.toString().padStart(3, '0')} (id INT)" }

        val index = inspectReady(createDatabase("many_tables.sqlite", *statements.toTypedArray()))
        assertEquals(MAX_SQLITE_OBJECTS, index.objects.size)
        assertTrue(index.truncatedObjects)
    }

    @Test
    fun returnsEmptyForValidDatabaseWithNoTablesOrViews() = runTest {
        val db =
            createDatabase(
                "empty.sqlite",
                "CREATE TABLE scratch (id INTEGER)",
                "DROP TABLE scratch",
            )
        assertEquals(InspectResult.Empty, DatabaseReader.inspectSchema(db))
    }

    @Test
    fun returnsNotSqliteForNonSqliteDbFiles() = runTest {
        val textDb = temporary.newFile("plain.db").apply { writeText("not a database") }
        val emptyFile = temporary.newFile("zero.db")
        val randomBinary =
            temporary.newFile("binary.db").apply { writeBytes(ByteArray(256) { it.toByte() }) }

        assertEquals(InspectResult.NotSqlite, DatabaseReader.inspectSchema(textDb))
        assertEquals(InspectResult.NotSqlite, DatabaseReader.inspectSchema(emptyFile))
        assertEquals(InspectResult.NotSqlite, DatabaseReader.inspectSchema(randomBinary))
    }

    @Test
    fun returnsCorruptForTruncatedOrCorruptedSqliteFiles() = runTest {
        val magic = "SQLite format 3\u0000".encodeToByteArray()
        val truncated =
            temporary.newFile("short.sqlite").apply { writeBytes(magic + ByteArray(20)) }
        val corrupted =
            temporary.newFile("corrupt.sqlite").apply {
                writeBytes(magic + ByteArray(4080) { 0xFF.toByte() })
            }

        assertEquals(InspectResult.Corrupt, DatabaseReader.inspectSchema(truncated))
        assertEquals(InspectResult.Corrupt, DatabaseReader.inspectSchema(corrupted))
    }

    @Test
    fun returnsOversizedWhenFileExceedsMaxBytes() = runTest {
        val db = createDatabase("small.sqlite", "CREATE TABLE items (id INTEGER)")
        assertEquals(InspectResult.Oversized, DatabaseReader.inspectSchema(db, maxBytes = 100L))
        val table = inspectReady(db).tables.single()
        assertEquals(TableResult.Failed, DatabaseReader.readTablePage(db, table, maxBytes = 100L))

        val largeNonSqlite =
            temporary.newFile("large_legacy.db").apply { writeBytes(ByteArray(256) { 0x41 }) }
        val actual = DatabaseReader.inspectSchema(largeNonSqlite, maxBytes = 100L)
        assertEquals(InspectResult.NotSqlite, actual)
    }

    @Test
    fun excludesInternalTablesAndOnlyProjectsStoredValuesWithinThePageBudget() = runTest {
        val db =
            createDatabase(
                "internal.sqlite",
                "CREATE TABLE orders (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "qty INTEGER, " +
                    "doubled INTEGER GENERATED ALWAYS AS (qty * 2) VIRTUAL, " +
                    "price INTEGER, " +
                    "total INTEGER GENERATED ALWAYS AS (qty * price) STORED" +
                    ")",
                "INSERT INTO orders (qty, price) VALUES (3, 15), (4, 20)",
            )

        val index = inspectReady(db)
        assertEquals(listOf("orders"), index.tables.map { it.name })
        val orders = index.tables.single()
        assertEquals(
            listOf("id", "qty", "doubled", "price", "total"),
            orders.columns.map { it.name },
        )
        assertTrue(orders.columns.first { it.name == "id" }.isPrimaryKey)

        val page =
            (DatabaseReader.readTablePage(db, orders, maxColumns = 4, maxCells = 8)
                    as TableResult.Ready)
                .page
        assertEquals(listOf("id", "qty", "price", "total"), page.columns.map { it.name })
        assertEquals(page.columns.size, orders.storedColumnCount)
        assertEquals(
            listOf(listOf("1", "3", "15", "45"), listOf("2", "4", "20", "80")),
            page.rows.map { row -> row.map { (it as SqliteCellValue.Number).value } },
        )
        assertFalse(page.truncatedRows)
        assertFalse(page.truncatedColumns)
    }

    @Test
    fun classifiesSqliteEntriesAndMimeTypesInsideZip() {
        assertEquals(ZipEntryKind.Database, ZipArchiveReader.classifyEntry("data/app.sqlite"))
        assertEquals(ZipEntryKind.Database, ZipArchiveReader.classifyEntry("backup.SQLITE3"))
        assertEquals(ZipEntryKind.Database, ZipArchiveReader.classifyEntry("cache.db"))
        val actual = ZipArchiveReader.mimeTypeForEntry("data/app.sqlite")
        assertEquals("application/vnd.sqlite3", actual)
        assertEquals(MAX_SQLITE_BYTES, ZipArchiveReader.previewByteLimit(ZipEntryKind.Database))
    }
}
