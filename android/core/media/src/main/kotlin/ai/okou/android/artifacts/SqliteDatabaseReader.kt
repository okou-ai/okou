package ai.okou.android.artifacts

import ai.okou.android.api.FALLBACK_BINARY_MIME_TYPE
import androidx.compose.runtime.Immutable
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_NOFOLLOW
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import androidx.sqlite.driver.bundled.SQLITE_OPEN_URI
import androidx.sqlite.execSQL
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

const val MAX_SQLITE_BYTES = MAX_ZIP_BYTES
const val MIN_SQLITE_BYTES = 100L
const val MAX_SQLITE_OBJECTS = 200
const val MAX_SQLITE_COLUMNS = 64
const val MAX_SQLITE_ROWS = 500
const val MAX_SQLITE_CELLS = 4_000
const val MAX_SQLITE_TEXT_CELL_CHARS = 1_024
const val MAX_SQLITE_ROW_COUNT_SCAN = 1_000

private const val SQLITE_CACHE_SIZE_KIB = -4_096
private const val SQLITE_OPEN_FLAGS =
    SQLITE_OPEN_READONLY or SQLITE_OPEN_URI or SQLITE_OPEN_NOFOLLOW

private val sqliteHeaderMagic = "SQLite format 3\u0000".encodeToByteArray()
private val sqliteExtensions = setOf("sqlite", "sqlite3", "db")
private val sqliteMimeTypes =
    setOf(
        "application/vnd.sqlite3",
        "application/x-sqlite3",
        "application/sqlite3",
    )

private fun sqliteLowercaseExtension(filename: String): String {
    val name = filename.substringAfterLast('/').substringAfterLast('\\').trim()
    val dot = name.lastIndexOf('.')
    return if (dot > 0 && dot < name.lastIndex) name.substring(dot + 1).lowercase(Locale.ROOT)
    else ""
}

fun sqliteMimeTypeForFilename(filename: String): String? =
    if (sqliteLowercaseExtension(filename) in sqliteExtensions) "application/vnd.sqlite3" else null

fun isSqliteCandidate(contentType: String, filename: String): Boolean {
    val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
    return when {
        mime in sqliteMimeTypes -> true
        mime.isEmpty() || mime == FALLBACK_BINARY_MIME_TYPE ->
            sqliteLowercaseExtension(filename) in sqliteExtensions
        else -> false
    }
}

enum class SqliteObjectKind {
    Table,
    View,
    VirtualTable,
}

@Immutable
data class SqliteColumn(
    val name: String,
    val declaredType: String,
    val isPrimaryKey: Boolean,
)

@Immutable
data class SqliteSchemaObject(
    val name: String,
    val kind: SqliteObjectKind,
    val columns: List<SqliteColumn>,
    val rowCount: Int? = null,
    val rowCountCapped: Boolean = false,
    val hasMoreColumns: Boolean = false,
    /** Excludes virtual columns and stops one past the preview limit to detect overflow. */
    val storedColumnCount: Int = columns.size,
) {
    val key: String = "${kind.name}:$name"
}

@Immutable
data class SqliteDatabaseIndex(
    val fileSizeBytes: Long,
    val objects: List<SqliteSchemaObject>,
    val truncatedObjects: Boolean = false,
) {
    val tables: List<SqliteSchemaObject> = objects.filter { it.kind == SqliteObjectKind.Table }
    val views: List<SqliteSchemaObject> = objects.filter { it.kind == SqliteObjectKind.View }
    val unsupportedObjects: List<SqliteSchemaObject> = objects.filter {
        it.kind == SqliteObjectKind.VirtualTable
    }
}

sealed interface SqliteInspectResult {
    data class Ready(val index: SqliteDatabaseIndex) : SqliteInspectResult

    data object Empty : SqliteInspectResult

    data object Oversized : SqliteInspectResult

    data object NotSqlite : SqliteInspectResult

    data object Corrupt : SqliteInspectResult
}

@Immutable
sealed interface SqliteCellValue {
    data object Null : SqliteCellValue

    data class Blob(val byteLength: Long) : SqliteCellValue

    data class Number(val value: String) : SqliteCellValue

    data class Text(val value: String) : SqliteCellValue
}

/** Rows that fit in a preview of the given number of stored columns. */
fun sqlitePreviewRowLimit(
    columnCount: Int,
    maxRows: Int = MAX_SQLITE_ROWS,
    maxCells: Int = MAX_SQLITE_CELLS,
): Int = minOf(maxRows, maxOf(1, maxCells / columnCount))

@Immutable
data class SqliteTablePage(
    val columns: List<SqliteColumn>,
    val rows: List<List<SqliteCellValue>>,
    val truncatedRows: Boolean,
    val truncatedColumns: Boolean,
)

sealed interface SqliteTableReadResult {
    data class Ready(val page: SqliteTablePage) : SqliteTableReadResult

    data object Unsupported : SqliteTableReadResult

    data object Failed : SqliteTableReadResult
}

internal fun encodeSqliteUriPath(path: String): String =
    path.replace("%", "%25").replace("?", "%3f").replace("#", "%23")

internal fun quoteSqliteIdentifier(identifier: String): String =
    "\"${identifier.replace("\"", "\"\"")}\""

private sealed interface SqliteHeaderCheck {
    data class Valid(val fileSizeBytes: Long) : SqliteHeaderCheck

    data object Oversized : SqliteHeaderCheck

    data object NotSqlite : SqliteHeaderCheck

    data object Corrupt : SqliteHeaderCheck
}

private val defaultSqliteDispatcher = Dispatchers.IO.limitedParallelism(1)

/**
 * Pure read-only SQLite inspector for untrusted database files. Opens short-lived connections with
 * `immutable=1` and strict `PRAGMA` guardrails on a serialized IO dispatcher, bounding inspected
 * objects, columns, rows, and per-cell text/BLOB payloads at the SQL layer.
 */
object SqliteDatabaseReader {
    private val driver = BundledSQLiteDriver()

    suspend fun inspectSchema(
        file: File,
        maxBytes: Long = MAX_SQLITE_BYTES,
        dispatcher: CoroutineDispatcher = defaultSqliteDispatcher,
    ): SqliteInspectResult =
        withContext(dispatcher) {
            val coroutineContext = currentCoroutineContext()
            inspectSchemaBlocking(
                file = file,
                maxBytes = maxBytes,
                checkActive = { coroutineContext.ensureActive() },
            )
        }

    suspend fun readTablePage(
        file: File,
        schemaObject: SqliteSchemaObject,
        maxBytes: Long = MAX_SQLITE_BYTES,
        maxRows: Int = MAX_SQLITE_ROWS,
        maxColumns: Int = MAX_SQLITE_COLUMNS,
        maxCells: Int = MAX_SQLITE_CELLS,
        maxTextChars: Int = MAX_SQLITE_TEXT_CELL_CHARS,
        dispatcher: CoroutineDispatcher = defaultSqliteDispatcher,
    ): SqliteTableReadResult =
        withContext(dispatcher) {
            val coroutineContext = currentCoroutineContext()
            readTablePageBlocking(
                file = file,
                schemaObject = schemaObject,
                maxBytes = maxBytes,
                maxRows = maxRows,
                maxColumns = maxColumns,
                maxCells = maxCells,
                maxTextChars = maxTextChars,
                checkActive = { coroutineContext.ensureActive() },
            )
        }

    internal fun inspectSchemaBlocking(
        file: File,
        maxBytes: Long = MAX_SQLITE_BYTES,
        checkActive: () -> Unit = {},
    ): SqliteInspectResult {
        checkActive()
        val fileSizeBytes =
            when (val header = checkSqliteHeader(file, maxBytes)) {
                is SqliteHeaderCheck.Valid -> header.fileSizeBytes
                SqliteHeaderCheck.Oversized -> return SqliteInspectResult.Oversized
                SqliteHeaderCheck.NotSqlite -> return SqliteInspectResult.NotSqlite
                SqliteHeaderCheck.Corrupt -> return SqliteInspectResult.Corrupt
            }
        return try {
            openHardenedReadOnly(file).use { conn ->
                checkActive()
                val rawObjects = readMasterObjects(conn, checkActive)
                val truncatedObjects = rawObjects.size > MAX_SQLITE_OBJECTS
                val boundedObjects =
                    if (truncatedObjects) rawObjects.take(MAX_SQLITE_OBJECTS) else rawObjects
                if (boundedObjects.isEmpty()) return SqliteInspectResult.Empty

                val inspected = boundedObjects.map { raw ->
                    checkActive()
                    when (raw.kind) {
                        SqliteObjectKind.VirtualTable ->
                            SqliteSchemaObject(
                                name = raw.name,
                                kind = SqliteObjectKind.VirtualTable,
                                columns = emptyList(),
                            )
                        SqliteObjectKind.View -> {
                            val (columns, hasMoreColumns) =
                                readColumnsQuietly(conn, raw.name, MAX_SQLITE_COLUMNS)
                            SqliteSchemaObject(
                                name = raw.name,
                                kind = SqliteObjectKind.View,
                                columns = columns,
                                hasMoreColumns = hasMoreColumns,
                            )
                        }
                        SqliteObjectKind.Table -> {
                            val (columns, hasMoreColumns, storedColumnCount) =
                                readColumnsQuietly(conn, raw.name, MAX_SQLITE_COLUMNS)
                            val (count, capped) =
                                readBoundedRowCountQuietly(conn, raw.name, checkActive)
                            SqliteSchemaObject(
                                name = raw.name,
                                kind = SqliteObjectKind.Table,
                                columns = columns,
                                rowCount = count,
                                rowCountCapped = capped,
                                hasMoreColumns = hasMoreColumns,
                                storedColumnCount = storedColumnCount,
                            )
                        }
                    }
                }
                SqliteInspectResult.Ready(
                    SqliteDatabaseIndex(
                        fileSizeBytes = fileSizeBytes,
                        objects = inspected,
                        truncatedObjects = truncatedObjects,
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SQLiteException) {
            SqliteInspectResult.Corrupt
        } catch (_: IOException) {
            SqliteInspectResult.Corrupt
        } catch (_: SecurityException) {
            SqliteInspectResult.Corrupt
        } catch (_: IllegalArgumentException) {
            SqliteInspectResult.Corrupt
        }
    }

    internal fun readTablePageBlocking(
        file: File,
        schemaObject: SqliteSchemaObject,
        maxBytes: Long = MAX_SQLITE_BYTES,
        maxRows: Int = MAX_SQLITE_ROWS,
        maxColumns: Int = MAX_SQLITE_COLUMNS,
        maxCells: Int = MAX_SQLITE_CELLS,
        maxTextChars: Int = MAX_SQLITE_TEXT_CELL_CHARS,
        checkActive: () -> Unit = {},
    ): SqliteTableReadResult {
        if (schemaObject.kind != SqliteObjectKind.Table) {
            return SqliteTableReadResult.Unsupported
        }
        checkActive()
        if (checkSqliteHeader(file, maxBytes) !is SqliteHeaderCheck.Valid) {
            return SqliteTableReadResult.Failed
        }
        return try {
            openHardenedReadOnly(file).use { conn ->
                checkActive()
                // The overview was read on a different connection. Only this file's stored
                // columns may enter the projection, even if a name was reused by a view.
                val tableQuoted = quoteSqliteIdentifier(schemaObject.name)
                conn.prepare("PRAGMA main.table_list($tableQuoted)").use { stmt ->
                    if (!stmt.step() || objectKind(stmt.getText(2)) != SqliteObjectKind.Table) {
                        return SqliteTableReadResult.Unsupported
                    }
                }
                val (columns, hasMoreColumns) =
                    readColumns(conn, schemaObject.name, maxColumns, storedOnly = true)
                if (columns.isEmpty()) return SqliteTableReadResult.Failed
                val colLimit = columns.size
                val rowLimit = sqlitePreviewRowLimit(colLimit, maxRows, maxCells)
                val projection =
                    columns.joinToString(", ") { column ->
                        val q = quoteSqliteIdentifier(column.name)
                        "typeof($q), " +
                            "CASE " +
                            "WHEN typeof($q) = 'blob' THEN length($q) " +
                            "WHEN typeof($q) = 'text' AND length($q) > $maxTextChars " +
                            "THEN substr($q, 1, $maxTextChars) || '…' " +
                            "ELSE $q " +
                            "END"
                    }
                val sql = "SELECT $projection FROM main.$tableQuoted LIMIT ${rowLimit + 1}"
                val rows = mutableListOf<List<SqliteCellValue>>()
                var truncatedRows = false
                conn.prepare(sql).use { stmt ->
                    while (true) {
                        checkActive()
                        if (!stmt.step()) break
                        if (rows.size >= rowLimit) {
                            truncatedRows = true
                            break
                        }
                        val row = ArrayList<SqliteCellValue>(colLimit)
                        for (index in 0 until colLimit) {
                            val typeCol = index * 2
                            val valCol = typeCol + 1
                            val typeTag =
                                if (stmt.isNull(typeCol)) "null" else stmt.getText(typeCol)
                            val cell =
                                when {
                                    typeTag == "null" || stmt.isNull(valCol) -> SqliteCellValue.Null
                                    typeTag == "blob" ->
                                        SqliteCellValue.Blob(stmt.getLong(valCol).coerceAtLeast(0L))
                                    typeTag == "integer" ->
                                        SqliteCellValue.Number(stmt.getLong(valCol).toString())
                                    typeTag == "real" ->
                                        SqliteCellValue.Number(stmt.getText(valCol))
                                    else -> SqliteCellValue.Text(stmt.getText(valCol))
                                }
                            row.add(cell)
                        }
                        rows.add(row)
                    }
                }
                SqliteTableReadResult.Ready(
                    SqliteTablePage(
                        columns = columns,
                        rows = rows,
                        truncatedRows = truncatedRows,
                        truncatedColumns = hasMoreColumns,
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SQLiteException) {
            SqliteTableReadResult.Failed
        } catch (_: IOException) {
            SqliteTableReadResult.Failed
        } catch (_: SecurityException) {
            SqliteTableReadResult.Failed
        } catch (_: IllegalArgumentException) {
            SqliteTableReadResult.Failed
        }
    }

    private fun checkSqliteHeader(file: File, maxBytes: Long): SqliteHeaderCheck {
        if (!file.isFile || !file.canRead()) return SqliteHeaderCheck.Corrupt
        val length = file.length()
        val header = ByteArray(sqliteHeaderMagic.size)
        val read =
            try {
                file.inputStream().use { input ->
                    var offset = 0
                    while (offset < header.size) {
                        val n = input.read(header, offset, header.size - offset)
                        if (n < 0) break
                        offset += n
                    }
                    offset
                }
            } catch (_: IOException) {
                return SqliteHeaderCheck.Corrupt
            } catch (_: SecurityException) {
                return SqliteHeaderCheck.Corrupt
            }
        if (read < sqliteHeaderMagic.size || !header.contentEquals(sqliteHeaderMagic)) {
            return SqliteHeaderCheck.NotSqlite
        }
        if (length > maxBytes) return SqliteHeaderCheck.Oversized
        if (length < MIN_SQLITE_BYTES) return SqliteHeaderCheck.Corrupt
        return SqliteHeaderCheck.Valid(length)
    }

    private fun openHardenedReadOnly(file: File): SQLiteConnection {
        // NOFOLLOW refuses a link anywhere in the path, and an app's own storage can be reached
        // through one (/data/user/0). Resolve the folder, so only a linked file is refused.
        val source = file.absoluteFile
        val resolved = source.parentFile?.let { File(it.canonicalFile, source.name) } ?: source
        val uri = "file:${encodeSqliteUriPath(resolved.path)}?immutable=1"
        val conn = driver.open(uri, SQLITE_OPEN_FLAGS)
        try {
            conn.execSQL("PRAGMA query_only = ON")
            conn.execSQL("PRAGMA trusted_schema = OFF")
            conn.execSQL("PRAGMA temp_store = MEMORY")
            conn.execSQL("PRAGMA cache_size = $SQLITE_CACHE_SIZE_KIB")
            return conn
        } catch (error: Throwable) {
            try {
                conn.close()
            } catch (_: Throwable) {}
            throw error
        }
    }

    private data class RawSchemaObject(val name: String, val kind: SqliteObjectKind)

    private fun objectKind(type: String): SqliteObjectKind? =
        when (type) {
            "table",
            "shadow" -> SqliteObjectKind.Table
            "view" -> SqliteObjectKind.View
            "virtual" -> SqliteObjectKind.VirtualTable
            else -> null
        }

    private fun readMasterObjects(
        conn: SQLiteConnection,
        checkActive: () -> Unit,
    ): List<RawSchemaObject> {
        // Resolve the built-in pragma outside the file's schema, which can define its own
        // object named pragma_table_list. SQLite classifies objects regardless of DDL comments.
        val sql =
            "SELECT name, type FROM temp.pragma_table_list() " +
                "WHERE schema = 'main' " +
                "AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' " +
                "ORDER BY type = 'view', lower(name), name " +
                "LIMIT ${MAX_SQLITE_OBJECTS + 1}"
        val objects = mutableListOf<RawSchemaObject>()
        conn.prepare(sql).use { stmt ->
            while (stmt.step()) {
                checkActive()
                val kind = objectKind(stmt.getText(1)) ?: continue
                objects.add(RawSchemaObject(name = stmt.getText(0), kind = kind))
            }
        }
        return objects
    }

    private data class ColumnRead(
        val columns: List<SqliteColumn>,
        val hasMore: Boolean,
        val storedCount: Int,
    )

    private fun readColumns(
        conn: SQLiteConnection,
        objectName: String,
        maxColumns: Int,
        storedOnly: Boolean,
    ): ColumnRead {
        val quoted = quoteSqliteIdentifier(objectName)
        val columns = mutableListOf<SqliteColumn>()
        var hasMore = false
        var storedCount = 0
        conn.prepare("PRAGMA main.table_xinfo($quoted)").use { stmt ->
            while (stmt.step()) {
                when (stmt.getLong(6)) {
                    0L,
                    3L -> storedCount++ // Ordinary and STORED generated columns.
                    2L -> if (storedOnly) continue // VIRTUAL generated columns are schema-only.
                    else -> continue
                }
                if (columns.size >= maxColumns) {
                    hasMore = true
                    // The schema can fill up before the preview. Count only column kinds beyond it.
                    if (storedCount > maxColumns) break
                    continue
                }
                val name = if (stmt.isNull(1)) "" else stmt.getText(1)
                val type = if (stmt.isNull(2)) "" else stmt.getText(2).trim()
                val isPk = !stmt.isNull(5) && stmt.getLong(5) > 0L
                columns.add(SqliteColumn(name = name, declaredType = type, isPrimaryKey = isPk))
            }
        }
        return ColumnRead(columns, hasMore, storedCount)
    }

    private fun readColumnsQuietly(
        conn: SQLiteConnection,
        objectName: String,
        maxColumns: Int,
    ): ColumnRead =
        try {
            readColumns(conn, objectName, maxColumns, storedOnly = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SQLiteException) {
            ColumnRead(emptyList(), hasMore = false, storedCount = 0)
        }

    private fun readBoundedRowCountQuietly(
        conn: SQLiteConnection,
        tableName: String,
        checkActive: () -> Unit,
    ): Pair<Int?, Boolean> =
        try {
            val quoted = quoteSqliteIdentifier(tableName)
            var count = 0
            conn.prepare("SELECT 1 FROM main.$quoted LIMIT ${MAX_SQLITE_ROW_COUNT_SCAN + 1}").use {
                stmt ->
                while (stmt.step()) {
                    if (count and 63 == 0) checkActive()
                    count++
                    if (count > MAX_SQLITE_ROW_COUNT_SCAN) {
                        return MAX_SQLITE_ROW_COUNT_SCAN to true
                    }
                }
            }
            count to false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SQLiteException) {
            null to false
        }
}
