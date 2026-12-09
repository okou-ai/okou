package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.historyEventWire
import android.database.SQLException
import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class HistoryCacheRevisionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val stores = mutableListOf<ChatCacheStore>()
    private val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user", "session", "workspace", "member")

    @After fun close() = runBlocking { stores.forEach { it.close() } }

    @Test
    fun anotherChatsReplacementPreservesReuseBeforeSaveAndAfterCommit() = runTest {
        val replacement = history(CHAT_IN_PROJECT, 1..2).copy(replaced = true)
        assertUnrelatedMutationPreservesReuse("replacement") { lease ->
            lease.saveWarmedHistory(replacement, 2345, replacement.cursor) { CHAT_PERSONAL }
        }
    }

    @Test
    fun anotherChatsDeletionPreservesReuseBeforeSaveAndAfterCommit() = runTest {
        assertUnrelatedMutationPreservesReuse("deletion") { lease ->
            lease.saveHistory(history(CHAT_IN_PROJECT, 2..2), 2345)
            lease.deleteHistory(CHAT_IN_PROJECT)
        }
    }

    @Test
    fun warmingRepairPreservesOtherChatsAndReloadsTheRepairedPrefix() = runTest {
        val driver = HistoryDriver()
        cache(driver)
            .open(identity) { true }
            .use { lease ->
                val selected = history(CHAT_PERSONAL, 1..257)
                val selectedReceipt = checkNotNull(lease.saveHistory(selected, 1234))
                val original = history(CHAT_IN_PROJECT, 2..2)
                val oldReceipt = checkNotNull(lease.saveHistory(original, 1234))
                driver.failRead.set(true)
                assertTrue(runCatching { lease.loadHistory(CHAT_IN_PROJECT) }.isFailure)
                assertFalse(driver.failRead.get())
                val repaired = history(CHAT_IN_PROJECT, 1..2)
                lease.appendWarmedHistories(
                    emptyMap(),
                    mapOf(CHAT_IN_PROJECT to repaired.rows),
                    2345,
                ) {
                    CHAT_PERSONAL
                }

                driver.resetCounts()
                val selectedRead = checkNotNull(lease.loadHistory(CHAT_PERSONAL, selectedReceipt))
                val selectedReads = driver.reads()
                driver.resetCounts()
                val repairedRead = checkNotNull(lease.loadHistory(CHAT_IN_PROJECT, oldReceipt))

                assertEquals(selected.rows, selectedRead.checkpoint.rows)
                assertEquals(repaired.rows, repairedRead.checkpoint.rows)
                assertEquals(ReadWork(1, 2), driver.reads())
                assertEquals(
                    "selected chat after warming repair: $selectedReads",
                    ReadWork(0, 0),
                    selectedReads,
                )
            }
    }

    @Test
    fun deleteAndRecreateAtTheSameCursorReloadsTheNewPrefix() = runTest {
        val driver = HistoryDriver()
        cache(driver)
            .open(identity) { true }
            .use { lease ->
                val original = history(CHAT_PERSONAL, 2..2)
                val oldReceipt = checkNotNull(lease.saveHistory(original, 1234))
                lease.deleteHistory(CHAT_PERSONAL)
                val recreated = history(CHAT_PERSONAL, 1..2)
                lease.saveHistory(recreated, 2345)

                driver.resetCounts()
                val readback = checkNotNull(lease.loadHistory(CHAT_PERSONAL, oldReceipt))

                assertEquals(original.cursor, recreated.cursor)
                assertEquals(recreated.rows, readback.checkpoint.rows)
                assertEquals(ReadWork(1, 2), driver.reads())
            }
    }

    @Test
    fun failedReplacementRollsBackAndPreservesTheCommittedReceipt() = runTest {
        val driver = HistoryDriver()
        cache(driver)
            .open(identity) { true }
            .use { lease ->
                val original = history(CHAT_PERSONAL, 2..2)
                val receipt = checkNotNull(lease.saveHistory(original, 1234))
                driver.insertFailure.set(SQLException("Error code: 13, message: database is full"))
                val failure = runCatching {
                    lease.saveHistory(history(CHAT_PERSONAL, 1..2).copy(replaced = true), 2345)
                }
                assertTrue(failure.isFailure)
                assertNull(driver.insertFailure.get())

                driver.resetCounts()
                val reused = checkNotNull(lease.loadHistory(CHAT_PERSONAL, receipt))
                val reuseReads = driver.reads()
                val stored = checkNotNull(lease.loadHistory(CHAT_PERSONAL))

                assertEquals(original.rows, reused.checkpoint.rows)
                assertEquals(original.rows, stored.checkpoint.rows)
                assertEquals(1234L, stored.confirmedAt)
                assertEquals(ReadWork(0, 0), reuseReads)
            }
    }

    @Test
    fun corruptWriteRetriesAndInvalidatesEarlierReceiptsAtTheSameCursor() = runTest {
        val driver = HistoryDriver()
        cache(driver)
            .open(identity) { true }
            .use { lease ->
                val original = history(CHAT_PERSONAL, 2..2)
                val receipt = checkNotNull(lease.saveHistory(original, 1234))
                val rebuilt = history(CHAT_PERSONAL, 1..2).copy(replaced = true)
                // SQLITE_CORRUPT_INDEX uses SQLITE_CORRUPT as its primary result code.
                driver.insertFailure.set(SQLException("Error code: 779, message: malformed index"))

                assertNotNull(lease.saveHistory(rebuilt, 2345))
                val readback = checkNotNull(lease.loadHistory(CHAT_PERSONAL, receipt))

                assertEquals(original.cursor, readback.checkpoint.cursor)
                assertEquals(rebuilt.rows, readback.checkpoint.rows)
                assertEquals(2345L, readback.confirmedAt)
            }
    }

    @Test
    fun aNewLeaseReloadsRowsInsteadOfReusingThePreviousLeasesReceipt() = runTest {
        val driver = HistoryDriver()
        val store = cache(driver)
        val original = history(CHAT_PERSONAL, 1..2)
        val receipt =
            store.open(identity) { true }.use { checkNotNull(it.saveHistory(original, 1234)) }
        store
            .open(identity) { true }
            .use { lease ->
                driver.resetCounts()
                val readback = checkNotNull(lease.loadHistory(CHAT_PERSONAL, receipt))

                assertEquals(original.rows, readback.checkpoint.rows)
                assertEquals(ReadWork(1, 2), driver.reads())
            }
    }

    private suspend fun assertUnrelatedMutationPreservesReuse(
        mutation: String,
        mutate: suspend (ChatCacheStore.Lease) -> Unit,
    ) {
        val driver = HistoryDriver()
        cache(driver)
            .open(identity) { true }
            .use { lease ->
                val original = history(CHAT_PERSONAL, 1..256)
                val baseline = checkNotNull(lease.saveHistory(original, 1234))
                lease.saveHistory(history(CHAT_IN_PROJECT, 2..2), 1234)
                mutate(lease)

                val appended = history(CHAT_PERSONAL, 1..257)
                driver.resetCounts()
                val committed = lease.saveHistory(appended, 3456, baseline)
                val readback = checkNotNull(lease.loadHistory(CHAT_PERSONAL, committed))
                val beforeSave = driver.reads()

                val nextCommit = lease.saveHistory(appended, 4567, readback)
                mutate(lease)
                driver.resetCounts()
                val nextReadback = checkNotNull(lease.loadHistory(CHAT_PERSONAL, nextCommit))
                val afterCommit = driver.reads()
                val measurement =
                    "$mutation, 257 rows: before save=$beforeSave; after commit=$afterCommit"
                println(measurement)

                assertEquals(appended.rows, readback.checkpoint.rows)
                assertEquals(appended.rows, nextReadback.checkpoint.rows)
                assertEquals(4567L, nextReadback.confirmedAt)
                assertEquals(
                    measurement,
                    listOf(ReadWork(0, 0), ReadWork(0, 0)),
                    listOf(beforeSave, afterCommit),
                )
            }
    }

    private fun cache(driver: SQLiteDriver): ChatCacheStore =
        ChatCacheStore(temporary.newFolder(), Dispatchers.IO) { file ->
                Room.databaseBuilder(
                        ApplicationProvider.getApplicationContext(),
                        ChatCacheDatabase::class.java,
                        file.path,
                    )
                    .setDriver(driver)
                    .setQueryCoroutineContext(Dispatchers.IO)
                    .build()
            }
            .also { stores += it }

    private fun history(thread: String, range: IntRange): HistoryCheckpoint {
        val rows = range.map { seq ->
            HistoryEvent.decode(
                historyEventWire(id = "$thread-$seq", seq = seq.toLong(), thread = thread),
            )
        }
        return HistoryCheckpoint(thread, rows, HistoryCursor(rows.last().id, rows.last().seqId))
    }

    private data class ReadWork(val queries: Int, val rows: Int)

    /** Observes executed payload pages while keeping Room and SQLite reads/writes real. */
    private class HistoryDriver : SQLiteDriver {
        private val native = BundledSQLiteDriver()
        private val queries = AtomicInteger()
        private val rows = AtomicInteger()
        val failRead = AtomicBoolean()
        val insertFailure = AtomicReference<Exception?>()

        fun resetCounts() {
            queries.set(0)
            rows.set(0)
        }

        fun reads() = ReadWork(queries.get(), rows.get())

        override fun open(fileName: String): SQLiteConnection {
            val connection = native.open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    val statement = connection.prepare(sql)
                    val payloadPage =
                        sql.startsWith("SELECT") && sql.contains("FROM history_events ")
                    val historyInsert = sql.startsWith("INSERT") && sql.contains("history_events")
                    return object : SQLiteStatement by statement {
                        private var firstStep = true

                        override fun step(): Boolean {
                            if (firstStep) {
                                firstStep = false
                                if (payloadPage) {
                                    queries.incrementAndGet()
                                    if (failRead.compareAndSet(true, false)) {
                                        throw IOException("history read failure fixture")
                                    }
                                }
                                if (historyInsert) {
                                    insertFailure.getAndSet(null)?.let { throw it }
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
        }
    }
}
