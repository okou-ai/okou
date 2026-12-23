package ai.okou.android.artifacts

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SqliteDatabaseReaderTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun createDatabase(name: String, vararg statements: String): File {
        val file = File(temporary.newFolder(), name)
        BundledSQLiteDriver().open(file.path).use { connection ->
            for (sql in statements) {
                connection.execSQL(sql)
            }
        }
        return file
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
                "CREATE VIEW active_users AS SELECT id, name FROM users",
                "CREATE VIEW broken_view AS SELECT * FROM missing_table",
                "CREATE VIRTUAL TABLE docs_fts USING fts5(title, body)",
            )

        val result = SqliteDatabaseReader.inspectSchema(db)
        assertTrue(result is SqliteInspectResult.Ready)
        val index = (result as SqliteInspectResult.Ready).index
        assertEquals(db.length(), index.fileSizeBytes)
        assertFalse(index.truncatedObjects)

        val tableNames = index.tables.map { it.name }
        assertTrue("users" in tableNames)
        assertFalse("docs_fts" in tableNames)
        val users = index.tables.first { it.name == "users" }
        assertEquals(2, users.rowCount)
        assertFalse(users.rowCountCapped)
        assertEquals(
            listOf(
                SqliteColumn("id", "INTEGER", isPrimaryKey = true),
                SqliteColumn("name", "TEXT", isPrimaryKey = false),
            ),
            users.columns,
        )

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
        assertEquals(
            SqliteTableReadResult.UnsupportedVirtual,
            SqliteDatabaseReader.readTablePage(db, virtual),
        )
    }

    @Test
    fun capsTableRowCountAtOneThousandPlus() = runTest {
        val db =
            createDatabase(
                "counts.sqlite",
                "CREATE TABLE many (id INTEGER PRIMARY KEY)",
                "WITH RECURSIVE cnt(x) AS (VALUES(1) UNION ALL SELECT x + 1 FROM cnt WHERE x < 1005) " +
                    "INSERT INTO many SELECT x FROM cnt",
                "CREATE TABLE few (id INTEGER PRIMARY KEY)",
                "INSERT INTO few VALUES (1), (2), (3)",
                "CREATE VIEW many_view AS SELECT id FROM many",
            )

        val index = (SqliteDatabaseReader.inspectSchema(db) as SqliteInspectResult.Ready).index
        val few = index.tables.first { it.name == "few" }
        val many = index.tables.first { it.name == "many" }
        val view = index.views.single()

        assertEquals(3, few.rowCount)
        assertFalse(few.rowCountCapped)
        assertEquals(MAX_SQLITE_ROW_COUNT_SCAN, many.rowCount)
        assertTrue(many.rowCountCapped)
        assertNull(view.rowCount)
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

        val inspect = SqliteDatabaseReader.inspectSchema(db)
        assertTrue(inspect is SqliteInspectResult.Ready)
        val table = (inspect as SqliteInspectResult.Ready).index.tables.single()
        val page = SqliteDatabaseReader.readTablePage(db, table)
        assertTrue(page is SqliteTableReadResult.Ready)
        assertEquals(1, (page as SqliteTableReadResult.Ready).page.rows.size)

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
        val inspect = SqliteDatabaseReader.inspectSchema(throughFolder)
        assertTrue(inspect is SqliteInspectResult.Ready)
        val table = (inspect as SqliteInspectResult.Ready).index.tables.single()
        assertTrue(
            SqliteDatabaseReader.readTablePage(throughFolder, table) is SqliteTableReadResult.Ready,
        )
        assertEquals(SqliteInspectResult.Corrupt, SqliteDatabaseReader.inspectSchema(file.toFile()))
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

        val table =
            (SqliteDatabaseReader.inspectSchema(db) as SqliteInspectResult.Ready)
                .index
                .tables
                .single()
        val ready = SqliteDatabaseReader.readTablePage(db, table) as SqliteTableReadResult.Ready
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

        val inspect = SqliteDatabaseReader.inspectSchema(db)
        assertTrue(inspect is SqliteInspectResult.Ready)
        val table = (inspect as SqliteInspectResult.Ready).index.tables.single()
        assertEquals("order \"items\" 2026", table.name)
        assertEquals(listOf("select", "用户 名称"), table.columns.map { it.name })

        val ready = SqliteDatabaseReader.readTablePage(db, table) as SqliteTableReadResult.Ready
        assertEquals(
            listOf(SqliteCellValue.Number("7"), SqliteCellValue.Text("小欧")),
            ready.page.rows.single(),
        )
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
        val table =
            (SqliteDatabaseReader.inspectSchema(db) as SqliteInspectResult.Ready)
                .index
                .tables
                .single()

        val rowLimited =
            SqliteDatabaseReader.readTablePage(db, table, maxRows = 5, maxCells = 100)
                as SqliteTableReadResult.Ready
        assertEquals(5, rowLimited.page.rows.size)
        assertTrue(rowLimited.page.truncatedRows)
        assertFalse(rowLimited.page.truncatedColumns)

        val cellLimited =
            SqliteDatabaseReader.readTablePage(db, table, maxRows = 500, maxCells = 12)
                as SqliteTableReadResult.Ready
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

        val index = (SqliteDatabaseReader.inspectSchema(db) as SqliteInspectResult.Ready).index
        val table = index.tables.single()
        assertEquals(MAX_SQLITE_COLUMNS, table.columns.size)
        assertTrue(table.hasMoreColumns)

        val page =
            (SqliteDatabaseReader.readTablePage(db, table, maxColumns = 4)
                    as SqliteTableReadResult.Ready)
                .page
        assertEquals(listOf("c1", "c2", "c3", "c4"), page.columns.map { it.name })
        assertTrue(page.truncatedColumns)
        assertFalse(page.truncatedRows)
    }

    @Test
    fun capsInspectedObjectsAtTwoHundred() = runTest {
        val statements =
            (1..202).map { "CREATE TABLE t_${it.toString().padStart(3, '0')} (id INT)" }
        val db = createDatabase("many_tables.sqlite", *statements.toTypedArray())

        val index = (SqliteDatabaseReader.inspectSchema(db) as SqliteInspectResult.Ready).index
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
        assertEquals(SqliteInspectResult.Empty, SqliteDatabaseReader.inspectSchema(db))
    }

    @Test
    fun returnsNotSqliteForNonSqliteDbFiles() = runTest {
        val textDb = temporary.newFile("plain.db").apply { writeText("not a database") }
        val emptyFile = temporary.newFile("zero.db")
        val randomBinary =
            temporary.newFile("binary.db").apply { writeBytes(ByteArray(256) { it.toByte() }) }

        assertEquals(SqliteInspectResult.NotSqlite, SqliteDatabaseReader.inspectSchema(textDb))
        assertEquals(SqliteInspectResult.NotSqlite, SqliteDatabaseReader.inspectSchema(emptyFile))
        assertEquals(
            SqliteInspectResult.NotSqlite,
            SqliteDatabaseReader.inspectSchema(randomBinary),
        )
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

        assertEquals(SqliteInspectResult.Corrupt, SqliteDatabaseReader.inspectSchema(truncated))
        assertEquals(SqliteInspectResult.Corrupt, SqliteDatabaseReader.inspectSchema(corrupted))
    }

    @Test
    fun returnsOversizedWhenFileExceedsMaxBytes() = runTest {
        val db = createDatabase("small.sqlite", "CREATE TABLE items (id INTEGER)")
        assertEquals(
            SqliteInspectResult.Oversized,
            SqliteDatabaseReader.inspectSchema(db, maxBytes = 100L),
        )
        val table =
            (SqliteDatabaseReader.inspectSchema(db) as SqliteInspectResult.Ready)
                .index
                .tables
                .single()
        assertEquals(
            SqliteTableReadResult.Failed,
            SqliteDatabaseReader.readTablePage(db, table, maxBytes = 100L),
        )

        val largeNonSqlite =
            temporary.newFile("large_legacy.db").apply { writeBytes(ByteArray(256) { 0x41 }) }
        assertEquals(
            SqliteInspectResult.NotSqlite,
            SqliteDatabaseReader.inspectSchema(largeNonSqlite, maxBytes = 100L),
        )
    }

    @Test
    fun excludesSqliteInternalTablesAndIncludesGeneratedColumns() = runTest {
        val db =
            createDatabase(
                "internal.sqlite",
                "CREATE TABLE orders (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "qty INTEGER, " +
                    "price INTEGER, " +
                    "total INTEGER GENERATED ALWAYS AS (qty * price) STORED" +
                    ")",
                "INSERT INTO orders (qty, price) VALUES (3, 15)",
            )

        val index = (SqliteDatabaseReader.inspectSchema(db) as SqliteInspectResult.Ready).index
        assertEquals(listOf("orders"), index.tables.map { it.name })
        val orders = index.tables.single()
        assertNotNull(orders.columns.firstOrNull { it.name == "total" })
        assertTrue(orders.columns.first { it.name == "id" }.isPrimaryKey)

        val page =
            (SqliteDatabaseReader.readTablePage(db, orders) as SqliteTableReadResult.Ready).page
        assertEquals(SqliteCellValue.Number("45"), page.rows.single().last())
    }

    private fun writeZip(name: String, entries: List<Pair<String, ByteArray>>): File {
        val file = File(temporary.newFolder(), name)
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((entryName, bytes) in entries) {
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }

    @Test
    fun classifiesSqliteEntriesAndMimeTypesInsideZip() {
        assertEquals(ZipEntryKind.Database, ZipArchiveReader.classifyEntry("data/app.sqlite"))
        assertEquals(ZipEntryKind.Database, ZipArchiveReader.classifyEntry("backup.SQLITE3"))
        assertEquals(ZipEntryKind.Database, ZipArchiveReader.classifyEntry("cache.db"))
        assertEquals(
            "application/vnd.sqlite3",
            ZipArchiveReader.mimeTypeForEntry("data/app.sqlite"),
        )
        assertEquals(MAX_SQLITE_BYTES, ZipArchiveReader.previewByteLimit(ZipEntryKind.Database))
    }

    @Test
    fun extractsAndInspectsValidSqliteDatabaseFromZip() = runTest {
        val dbBytes =
            createDatabase(
                    "source.sqlite",
                    "CREATE TABLE events (id INTEGER PRIMARY KEY, name TEXT)",
                    "INSERT INTO events VALUES (1, 'launch')",
                )
                .readBytes()
        val zipFile = writeZip("bundle.zip", listOf("db/events.sqlite" to dbBytes))
        val index = (ZipArchiveReader.inspect(zipFile) as ZipInspectResult.Ready).index
        val entry = index.entries.single()
        assertEquals(ZipEntryKind.Database, entry.kind)

        val extraction =
            ZipArchiveReader.extractEntryToFile(
                archiveFile = zipFile,
                entry = entry,
                targetDir = temporary.newFolder(),
                maxBytes = ZipArchiveReader.previewByteLimit(entry.kind),
            )
        assertTrue(extraction is ZipExtractResult.Ready)
        val extracted = (extraction as ZipExtractResult.Ready).file

        val inspected = SqliteDatabaseReader.inspectSchema(extracted) as SqliteInspectResult.Ready
        val table = inspected.index.tables.single()
        assertEquals("events", table.name)
        assertEquals(1, table.rowCount)

        val page =
            (SqliteDatabaseReader.readTablePage(extracted, table) as SqliteTableReadResult.Ready)
                .page
        assertEquals(
            listOf(SqliteCellValue.Number("1"), SqliteCellValue.Text("launch")),
            page.rows.single(),
        )
    }

    @Test
    fun detectsNonSqliteDbEntryInsideZipAsNotSqlite() = runTest {
        val zipFile = writeZip("legacy.zip", listOf("notes.db" to "plain text".encodeToByteArray()))
        val index = (ZipArchiveReader.inspect(zipFile) as ZipInspectResult.Ready).index
        val entry = index.entries.single()
        assertEquals(ZipEntryKind.Database, entry.kind)

        val extraction =
            ZipArchiveReader.extractEntryToFile(
                archiveFile = zipFile,
                entry = entry,
                targetDir = temporary.newFolder(),
                maxBytes = ZipArchiveReader.previewByteLimit(entry.kind),
            )
        assertTrue(extraction is ZipExtractResult.Ready)
        val extracted = (extraction as ZipExtractResult.Ready).file
        assertEquals(SqliteInspectResult.NotSqlite, SqliteDatabaseReader.inspectSchema(extracted))
    }

    @Test
    fun handlesEmptyAndCorruptSqliteEntriesInsideZip() = runTest {
        val emptyBytes =
            createDatabase("source.sqlite", "CREATE TABLE tmp (id INT)", "DROP TABLE tmp")
                .readBytes()
        val corruptBytes =
            "SQLite format 3\u0000".encodeToByteArray() + ByteArray(4080) { 0xFF.toByte() }
        val zipFile =
            writeZip(
                "edge.zip",
                listOf("empty.sqlite" to emptyBytes, "corrupt.sqlite3" to corruptBytes),
            )
        val index = (ZipArchiveReader.inspect(zipFile) as ZipInspectResult.Ready).index
        val outDir = temporary.newFolder()

        val emptyExtraction =
            ZipArchiveReader.extractEntryToFile(
                archiveFile = zipFile,
                entry = index.entries.first { it.filename == "empty.sqlite" },
                targetDir = outDir,
                maxBytes = MAX_SQLITE_BYTES,
            )
        assertTrue(emptyExtraction is ZipExtractResult.Ready)
        assertEquals(
            SqliteInspectResult.Empty,
            SqliteDatabaseReader.inspectSchema((emptyExtraction as ZipExtractResult.Ready).file),
        )

        val corruptExtraction =
            ZipArchiveReader.extractEntryToFile(
                archiveFile = zipFile,
                entry = index.entries.first { it.filename == "corrupt.sqlite3" },
                targetDir = outDir,
                maxBytes = MAX_SQLITE_BYTES,
            )
        assertTrue(corruptExtraction is ZipExtractResult.Ready)
        assertEquals(
            SqliteInspectResult.Corrupt,
            SqliteDatabaseReader.inspectSchema((corruptExtraction as ZipExtractResult.Ready).file),
        )
    }
}
