package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.expectFailure
import android.database.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class HistoryStorageRevisionTest : ChatStorageFixture() {
    private val noReads = HistoryReads(0, 0)

    private fun driverLeaseTest(
        block: suspend CoroutineScope.(HistoryDriver, ChatCacheStore.Lease) -> Unit,
    ) = runTest {
        val driver = HistoryDriver()
        chatCacheStoreWithDriver(root, driver.sqlite).useCache { store ->
            store.withLease { lease -> coroutineScope { block(driver, lease) } }
        }
    }

    private fun checkpoint(thread: String = CHAT_PERSONAL) =
        testHistoryCheckpoint(listOf(testHistoryEvent(thread = thread)))

    private suspend fun ChatCacheStore.Lease.appendSingle(
        rows: List<HistoryEvent>,
        at: Long,
        baselines: Map<String, HistoryWarmBaseline>,
    ) = appendWarmedHistories(baselines, mapOf(CHAT_PERSONAL to rows), at) { null }

    private suspend fun ChatCacheStore.Lease.saveChecked(
        cp: HistoryCheckpoint,
        at: Long = 1234,
        base: CachedHistory? = null,
    ) = checkNotNull(saveHistory(cp, at, base))

    @Test
    fun aNewSnapshotCanAdvancePastTheRefreshThatSupersededItsBatch() = runTest {
        withCache { lease ->
            lease.saveHistory(testHistory(37..37), 100)
            val batch = lease.warmBaselineFor(CHAT_PERSONAL)
            lease.saveHistory(testHistory(37..38), 200)
            val snapshot = lease.beginRecoveryRequest(batch, startsSnapshot = true)
            val page = lease.beginRecoveryRequest(snapshot, startsSnapshot = false)
            val latest = testHistory(36..39)
            lease.saveWarmedHistory(latest.copy(replaced = true), 300, page) { null }
            assertEquals(latest, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun aFreshPageConfirmsAccessWithoutReplacingANewerPrefixAtTheSameCursor() = runTest {
        val initial = testHistory(37..37)
        val restored = testHistory(36..37)
        withCache { lease ->
            lease.saveHistory(initial, 100)
            val snapshot =
                lease.beginRecoveryRequest(
                    lease.warmBaselineFor(CHAT_PERSONAL),
                    startsSnapshot = true,
                )
            lease.saveHistory(restored.copy(replaced = true), 200)
            val earlier = lease.warmBaselineFor(CHAT_PERSONAL)
            val page = lease.beginRecoveryRequest(snapshot, startsSnapshot = false)
            lease.saveWarmedHistory(initial.copy(replaced = true), 300, page) { null }
            lease.deleteHistory(CHAT_PERSONAL, earlier.request)
        }
        withCache { assertEquals(restored, it.loadHistory(CHAT_PERSONAL)?.checkpoint) }
    }

    @Test
    fun warmBatchReadsScopesOnceAndContinuesPastAnOverlappingPush() =
        driverLeaseTest { driver, lease ->
            lease.saveChecked(testHistory(1..1), 100)
            val push = lease.historyBaselines(listOf(CHAT_PERSONAL))
            val fresh = testHistory(1..2, CHAT_IN_PROJECT)
            val events =
                mapOf(
                    CHAT_IN_PROJECT to fresh.rows,
                    "unchanged" to emptyList(),
                    CHAT_PERSONAL to testHistory(2..3).rows,
                )
            val batch = lease.historyBaselines(events.keys.toList())

            driver.resetCounts()
            lease.appendSingle(testHistory(2..2).rows, 200, baselines = push)
            assertEquals(1, driver.scopeQueries.get())
            driver.resetCounts()
            lease.appendWarmedHistories(batch, events, 300) { null }
            assertEquals(1, driver.scopeQueries.get())
            assertEquals(noReads, driver.reads())
            assertEquals(testHistory(1..3), lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
            assertEquals(fresh, lease.loadHistory(CHAT_IN_PROJECT)?.checkpoint)
            assertNull(lease.loadHistory("unchanged"))
        }

    @Test
    fun emptySelectedAndDeniedTailsNeedNoScopeReads() = driverLeaseTest { driver, lease ->
        val events =
            mapOf(
                "unchanged" to emptyList(),
                CHAT_PERSONAL to checkpoint().rows,
                CHAT_IN_PROJECT to checkpoint(CHAT_IN_PROJECT).rows,
            )
        val batch = lease.historyBaselines(events.keys.toList())
        lease.deleteHistory(CHAT_IN_PROJECT)
        driver.resetCounts()
        lease.appendWarmedHistories(batch, events, 100) { CHAT_PERSONAL }
        assertEquals(0, driver.scopeQueries.get())
        assertNull(lease.loadHistory(CHAT_PERSONAL))
        assertNull(lease.loadHistory(CHAT_IN_PROJECT))
    }

    @Test
    fun selectionAndNewerAccessDuringAnAppendExcludeLaterTails() =
        driverLeaseTest { driver, lease ->
            val ids = listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, "superseded")
            val batch = lease.historyBaselines(ids)
            val events = ids.associateWith { checkpoint(it).rows }
            val newer = lease.beginHistoryRead("superseded")
            val selected = AtomicReference<String?>()
            driver.beforeInsert = {
                selected.set(CHAT_IN_PROJECT)
                lease.confirmAccess("superseded", newer)
            }
            driver.resetCounts()
            lease.appendWarmedHistories(batch, events, 100, selected::get)
            assertEquals(1, driver.scopeQueries.get())
            assertEquals(checkpoint(), lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
            assertNull(lease.loadHistory(CHAT_IN_PROJECT))
            assertNull(lease.loadHistory("superseded"))
        }

    @Test
    fun warmBatchReservesOneBindForTheWorkspace() = driverLeaseTest { driver, lease ->
        val ids = List(999) { "thread-$it" }
        val batch = lease.historyBaselines(ids)
        val events = ids.associateWith { checkpoint(it).rows }
        driver.resetCounts()
        lease.appendWarmedHistories(batch, events, 100) { null }
        assertEquals(2, driver.scopeQueries.get())
        assertEquals(noReads, driver.reads())
        assertEquals(checkpoint(ids.first()), lease.loadHistory(ids.first())?.checkpoint)
        assertEquals(checkpoint(ids.last()), lease.loadHistory(ids.last())?.checkpoint)
    }

    @Test
    fun overlappingWarmWritesCannotJoinDifferentEventsAtTheSameSequence() = runTest {
        withCache { lease ->
            val earlier = lease.historyBaselines(listOf(CHAT_PERSONAL))
            val later = lease.historyBaselines(listOf(CHAT_PERSONAL))
            val stored = testHistory(37..38)
            lease.appendSingle(stored.rows, 100, baselines = earlier)
            lease.appendSingle(
                listOf(
                    stored.rows.first(),
                    testHistoryEvent("different", 38),
                    testHistoryEvent("reply", 39),
                ),
                200,
                baselines = later,
            )
            assertEquals(stored, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun aColdWarmBatchCanContinueFromANewlySavedEmptySnapshot() = runTest {
        withCache { lease ->
            val earlier = lease.warmBaselineFor(CHAT_PERSONAL)
            val later = lease.historyBaselines(listOf(CHAT_PERSONAL))
            lease.saveWarmedHistory(
                HistoryCheckpoint(CHAT_PERSONAL, emptyList(), HistoryCursor(), true),
                100,
                earlier,
            ) {
                null
            }
            val first = checkpoint()
            lease.appendSingle(first.rows, 200, baselines = later)
            assertEquals(first, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun corruptReadersDrainAndRecoverTheSameDatabaseOnce() = driverLeaseTest { driver, lease ->
        val data = testHistory(1..2)
        lease.saveHistory(data, 1234)
        val bothReading = CountDownLatch(2)
        driver.beforePayload = {
            bothReading.countDown()
            check(bothReading.await(5, TimeUnit.SECONDS))
            throw SQLException("Error code: 11, message: corrupt database")
        }
        val epoch = lease.databaseEpoch
        val readers = List(2) { async { lease.loadHistory(CHAT_PERSONAL) } }
        readers.forEachIndexed { index, reader -> assertNull("reader $index", reader.await()) }
        assertEquals(epoch + 1, lease.databaseEpoch)
        driver.beforePayload = {}
        lease.saveHistory(data, 2345)
        assertEquals(data, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun switchingWorkspacesWhileReadingHistoryRejectsTheOldSnapshot() = runTest {
        val driver = HistoryDriver()
        chatCacheStoreWithDriver(root, driver.sqlite).useCache { store ->
            store.withLease { old ->
                coroutineScope {
                    old.saveChecked(testHistory(1..2))
                    val barrier = RequestBarrier()
                    driver.beforePayload = barrier::hold
                    val reader = async { old.loadHistory(CHAT_PERSONAL) }
                    val replacement = barrier.run {
                        barrier.await()
                        store.open(identity.copy(workspaceId = "other")) { true }
                    }
                    replacement.use { current ->
                        expectFailure<CancellationException> { reader.await() }
                        driver.beforePayload = {}
                        assertNull(current.loadHistory(CHAT_PERSONAL))
                        val fresh = testHistory(1..3)
                        current.saveChecked(fresh)
                        old.close()
                        assertEquals(fresh, current.loadHistory(CHAT_PERSONAL)?.checkpoint)
                    }
                }
            }
        }
    }

    @Test
    fun deleteAndRecreateAtTheSameCursorReloadsTheNewPrefix() = driverLeaseTest { driver, lease ->
        val original = testHistory(2..2)
        val oldReceipt = lease.saveChecked(original)
        lease.deleteHistory(CHAT_PERSONAL)
        val recreated = testHistory(1..2)
        lease.saveHistory(recreated, 2345)

        driver.resetCounts()
        assertNull(lease.saveHistory(original, 3456, oldReceipt))
        assertEquals(original.cursor, recreated.cursor)
        assertEquals(
            recreated.rows,
            checkNotNull(lease.loadHistory(CHAT_PERSONAL)?.checkpoint).rows,
        )
        assertEquals(HistoryReads(1, 2), driver.reads())
    }

    @Test
    fun failedReplacementRollsBackAndPreservesTheCommittedReceipt() =
        driverLeaseTest { driver, lease ->
            val original = testHistory(2..2)
            val receipt = lease.saveChecked(original)
            driver.insertFailure.set(SQLException("Error code: 13, message: database is full"))
            assertTrue(
                runCatching { lease.saveHistory(testHistory(1..2).copy(replaced = true), 2345) }
                    .isFailure,
            )
            assertNull(driver.insertFailure.get())

            val stored = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
            driver.resetCounts()
            assertEquals(original.rows, lease.saveChecked(original, 1234, receipt).checkpoint.rows)
            assertEquals(original.rows, stored.checkpoint.rows)
            assertEquals(1234L, stored.confirmedAt)
            assertEquals(noReads, driver.reads())
        }

    @Test
    fun corruptWriteRetriesAndInvalidatesEarlierReceiptsAtTheSameCursor() =
        driverLeaseTest { driver, lease ->
            val original = testHistory(2..2)
            val receipt = lease.saveChecked(original)
            val rebuilt = testHistory(1..2).copy(replaced = true)
            // SQLITE_CORRUPT_INDEX uses SQLITE_CORRUPT as its primary result code.
            driver.insertFailure.set(SQLException("Error code: 779, message: malformed index"))

            assertNotNull(lease.saveHistory(rebuilt, 2345))
            assertNull(lease.saveHistory(original, 2345, receipt))
            val readback = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
            assertEquals(original.cursor, readback.checkpoint.cursor)
            assertEquals(rebuilt.rows, readback.checkpoint.rows)
            assertEquals(2345L, readback.confirmedAt)
        }

    @Test
    fun aNewLeaseRequiresDiskRowsForThePreviousLeasesReceipt() = runTest {
        val driver = HistoryDriver()
        chatCacheStoreWithDriver(root, driver.sqlite).useCache { store ->
            val original = testHistory(1..2)
            val receipt = store.open(identity) { true }.use { it.saveChecked(original) }
            store.withLease { lease ->
                driver.resetCounts()
                assertNull(lease.saveHistory(original, 2345, receipt))
                assertEquals(
                    original.rows,
                    checkNotNull(lease.loadHistory(CHAT_PERSONAL)?.checkpoint).rows,
                )
                assertEquals(HistoryReads(1, 2), driver.reads())
            }
        }
    }
}
