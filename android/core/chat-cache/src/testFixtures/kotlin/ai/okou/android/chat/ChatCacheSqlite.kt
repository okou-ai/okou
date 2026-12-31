package ai.okou.android.chat

import androidx.sqlite.*
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

fun execSql(root: File, vararg statements: String): Unit =
    BundledSQLiteDriver().open(root.resolve("chats.db").path).use { db ->
        statements.forEach { db.execSQL(it) }
    }

fun interceptingSqliteDriver(
    onPrepare: (SQLiteConnection, String) -> SQLiteStatement,
): SQLiteDriver {
    val native = BundledSQLiteDriver()
    return object : SQLiteDriver by native {
        override fun open(fileName: String): SQLiteConnection {
            val connection = native.open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement = onPrepare(connection, sql)
            }
        }
    }
}

data class HistoryReads(val queries: Int, val rows: Int)

/** Observes executed payload pages while keeping Room and SQLite reads/writes real. */
class HistoryDriver {
    private val queries = AtomicInteger()
    private val rows = AtomicInteger()
    val scopeQueries = AtomicInteger()
    @Volatile var beforePayload: () -> Unit = {}
    @Volatile var beforeDelete: () -> Unit = {}
    @Volatile var beforeInsert: () -> Unit = {}
    val failRead = AtomicBoolean()
    val insertFailure = AtomicReference<Exception?>()

    fun resetCounts() {
        scopeQueries.set(0)
        queries.set(0)
        rows.set(0)
    }

    fun reads() = HistoryReads(queries.get(), rows.get())

    val sqlite = interceptingSqliteDriver { connection, sql ->
        val statement = connection.prepare(sql)
        val payloadPage = sql.startsWith("SELECT") && "FROM history_events " in sql
        val historyInsert = sql.startsWith("INSERT") && "history_events" in sql
        object : SQLiteStatement by statement {
            private var firstStep = true

            override fun step(): Boolean {
                if (firstStep) {
                    firstStep = false
                    if (sql.startsWith("DELETE FROM history_scopes ")) beforeDelete()
                    if (sql.startsWith("SELECT") && "FROM history_scopes " in sql)
                        scopeQueries.incrementAndGet()
                    if (payloadPage) {
                        beforePayload()
                        queries.incrementAndGet()
                        if (failRead.compareAndSet(true, false))
                            throw IOException("history read failure fixture")
                    }
                    if (historyInsert) {
                        beforeInsert()
                        val error = insertFailure.getAndSet(null)
                        if (error != null) throw error
                    }
                }
                return statement.step().also {
                    if (payloadPage && it) rows.incrementAndGet()
                }
            }

            override fun reset() {
                statement.reset()
                firstStep = true
            }
        }
    }
}
