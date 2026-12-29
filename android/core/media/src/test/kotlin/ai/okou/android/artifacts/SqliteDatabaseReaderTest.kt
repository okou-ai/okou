package ai.okou.android.artifacts

import ai.okou.android.artifacts.SqliteDatabaseReader as DatabaseReader
import ai.okou.android.artifacts.SqliteInspectResult as InspectResult
import ai.okou.android.artifacts.SqliteTableReadResult as TableResult
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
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
    fun classifiesSqliteEntriesAndMimeTypesInsideZip() {
        assertEquals(ZipEntryKind.Database, ZipArchiveReader.classifyEntry("data/app.sqlite"))
        assertEquals(ZipEntryKind.Database, ZipArchiveReader.classifyEntry("backup.SQLITE3"))
        assertEquals(ZipEntryKind.Database, ZipArchiveReader.classifyEntry("cache.db"))
        val actual = ZipArchiveReader.mimeTypeForEntry("data/app.sqlite")
        assertEquals("application/vnd.sqlite3", actual)
        assertEquals(MAX_SQLITE_BYTES, ZipArchiveReader.previewByteLimit(ZipEntryKind.Database))
    }
}
