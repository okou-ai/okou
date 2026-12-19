package ai.okou.android.artifacts

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ZipSqliteEntryTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun createSqliteBytes(vararg statements: String): ByteArray {
        val file = File(temporary.newFolder(), "source.sqlite")
        BundledSQLiteDriver().open(file.path).use { connection ->
            for (sql in statements) {
                connection.execSQL(sql)
            }
        }
        return file.readBytes()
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
            createSqliteBytes(
                "CREATE TABLE events (id INTEGER PRIMARY KEY, name TEXT)",
                "INSERT INTO events VALUES (1, 'launch')",
            )
        val zipFile = writeZip("bundle.zip", listOf("db/events.sqlite" to dbBytes))
        val index = (ZipArchiveReader.readIndex(zipFile) as ZipIndexResult.Ready).index
        val entry = index.entries.single()
        assertEquals(ZipEntryKind.Database, entry.kind)

        val extracted = File(temporary.newFolder(), "events.sqlite")
        val extraction =
            ZipArchiveReader.extractEntryToFile(
                zipFile,
                entry,
                extracted,
                ZipArchiveReader.previewByteLimit(entry.kind),
            )
        assertTrue(extraction is ZipExtractResult.Ready)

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
        val index = (ZipArchiveReader.readIndex(zipFile) as ZipIndexResult.Ready).index
        val entry = index.entries.single()
        assertEquals(ZipEntryKind.Database, entry.kind)

        val extracted = File(temporary.newFolder(), "notes.db")
        val extraction =
            ZipArchiveReader.extractEntryToFile(
                zipFile,
                entry,
                extracted,
                ZipArchiveReader.previewByteLimit(entry.kind),
            )
        assertTrue(extraction is ZipExtractResult.Ready)
        assertEquals(SqliteInspectResult.NotSqlite, SqliteDatabaseReader.inspectSchema(extracted))
    }

    @Test
    fun handlesEmptyAndCorruptSqliteEntriesInsideZip() = runTest {
        val emptyBytes = createSqliteBytes("CREATE TABLE tmp (id INT)", "DROP TABLE tmp")
        val corruptBytes =
            "SQLite format 3\u0000".encodeToByteArray() + ByteArray(4080) { 0xFF.toByte() }
        val zipFile =
            writeZip(
                "edge.zip",
                listOf("empty.sqlite" to emptyBytes, "corrupt.sqlite3" to corruptBytes),
            )
        val index = (ZipArchiveReader.readIndex(zipFile) as ZipIndexResult.Ready).index
        val outDir = temporary.newFolder()

        val emptyOut = File(outDir, "empty.sqlite")
        assertTrue(
            ZipArchiveReader.extractEntryToFile(
                zipFile,
                index.entries.first { it.name == "empty.sqlite" },
                emptyOut,
                MAX_SQLITE_BYTES,
            ) is ZipExtractResult.Ready,
        )
        assertEquals(SqliteInspectResult.Empty, SqliteDatabaseReader.inspectSchema(emptyOut))

        val corruptOut = File(outDir, "corrupt.sqlite3")
        assertTrue(
            ZipArchiveReader.extractEntryToFile(
                zipFile,
                index.entries.first { it.name == "corrupt.sqlite3" },
                corruptOut,
                MAX_SQLITE_BYTES,
            ) is ZipExtractResult.Ready,
        )
        assertEquals(SqliteInspectResult.Corrupt, SqliteDatabaseReader.inspectSchema(corruptOut))
    }
}
