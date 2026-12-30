package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import ai.okou.android.chat.HistoryCheckpoint as Checkpoint
import ai.okou.android.chat.HistoryPhase.Failed
import ai.okou.android.chat.HistoryPhase.Missing
import ai.okou.android.chat.HistoryPhase.Ready
import ai.okou.android.chat.TestHistoryService as Service
import android.database.SQLException
import androidx.sqlite.*
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class HistoryAccessTest : HistoryCacheTestFixture() {
    @Test
    fun lateWarmCommitDuringSnapshotRestoresOfflineScreensWithoutRevealingDeniedAccess() {
        val cases =
            listOf(
                Triple(IOException("offline"), Failed, false),
                Triple(IOException("offline"), Missing, true),
                Triple(httpError(403), Missing, false),
            )
        for ((error, phase, previouslyDenied) in cases) {
            sessionTest { lease, svc, model ->
                val barrier = RequestBarrier()
                val snapshot = checkpoint().copy(replaced = true)
                barrier.run {
                    if (previouslyDenied) {
                        model.openPhase()
                        model.denyWarmRead(lease.baseline())
                        model.openPhase(CHAT_IN_PROJECT)
                    }
                    svc.rowsRead = { _, _ -> throw error }
                    val writer = async {
                        lease.saveWarmed(snapshot, 2345) {
                            val selected = model.st().thread?.id
                            barrier.hold()
                            selected
                        }
                    }
                    barrier.await()
                    model.open(thread())
                    assertNull(
                        model.uiState
                            .first {
                                it.phase == phase && (!previouslyDenied || it.readRound == null)
                            }
                            .transcript,
                    )
                    barrier.release()
                    writer.await()
                    if (error is ApiFailure.Http) {
                        assertNull(lease.cachedHistory())
                        assertEquals(Missing, model.st().phase)
                        assertNull(model.st().transcript)
                        assertNull(model.st().cachedConfirmation)
                    } else {
                        val restored = model.uiState.first { it.transcript != null }
                        assertEquals(Failed, restored.phase)
                        assertEquals(snapshot.cursor, restored.cachedConfirmation?.cursor)
                        assertEquals(ChatListSource.Cache, restored.source)
                        assertFalse(restored.initialReadFailed)
                        assertNull(restored.readRound)
                    }
                    assertNull(model.st().confirmation)
                    assertEquals(0, svc.markCount)
                }
            }
        }
    }

    @Test
    fun exactNetworkCommitPublishesWithoutAnotherScopeRead() =
        driverSessionTest { driver, _, _, model ->
            assertEquals(checkpoint().cursor, model.openPhase().confirmation?.cursor)
            // One scope check inside the write. The cold open has no database yet.
            assertEquals(1, driver.scopeQueries.get())
            assertEquals(noReads, driver.reads())
        }

    @Test
    fun openingADeniedChatDuringWarmingEvictionCannotRedisplayItsCachedHistory() =
        driverSessionTest { driver, lease, svc, model ->
            lease.save(history(1..2))
            val other = checkpoint(CHAT_IN_PROJECT)
            lease.save(other)
            val baselines = lease.historyBaselines(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT))
            val barrier = RequestBarrier()
            driver.beforeDelete = barrier::hold
            val requested = CompletableDeferred<HistoryCursor>()
            val resume = CompletableDeferred<Unit>()
            barrier.run {
                completeOnExit(resume) {
                    val eviction = async { model.denyWarmRead(baselines.getValue(CHAT_PERSONAL)) }
                    barrier.await()
                    val fresh = checkpoint()
                    svc.rowsRead = { _, cursor ->
                        requested.complete(cursor)
                        resume.await()
                        HistoryPage(
                            if (cursor == emptyCursor) fresh.rows else emptyList(),
                            fresh.cursor,
                            false,
                        )
                    }
                    model.open(thread())
                    assertEquals(emptyCursor, requested.await())
                    assertNull(model.st().transcript)
                    assertEquals(other, lease.cp(CHAT_IN_PROJECT))
                    // A second denial must take effect even while waiting for the first writer.
                    val queued = asyncNow {
                        model.denyWarmRead(baselines.getValue(CHAT_IN_PROJECT))
                    }
                    assertNull(lease.cachedHistory(CHAT_IN_PROJECT))
                    barrier.release()
                    eviction.await()
                    queued.await()
                    resume.complete(Unit)
                    assertEquals(fresh.cursor, model.awaitPhase(Ready).confirmation?.cursor)
                    assertEquals(fresh, lease.cp())
                }
            }
        }

    @Test
    fun queuedWarmDenialSurvivesOfflineRetriesAndStoppingTheWarmer() {
        for (stopWarming in listOf(false, true)) {
            val svc = Service()
            val read = svc.rowsRead
            svc.failOffline()
            driverSessionTest(svc) { driver, lease, _, model ->
                val denied = checkpoint()
                lease.saveWithAnchor(denied)
                val baseline = lease.baseline()
                val deleted = CompletableDeferred<Unit>()
                driver.beforeDelete = { deleted.complete(Unit) }
                val barrier = RequestBarrier()
                val writer = async {
                    lease.saveWarmed(checkpoint(CHAT_IN_PROJECT), 1234) {
                        barrier.hold()
                        null
                    }
                }
                barrier.run {
                    barrier.await()
                    val eviction = asyncNow { model.denyWarmRead(baseline) }
                    if (stopWarming) eviction.cancelAndJoin()
                    model.assertOpenFailsEmpty()
                    assertNull(model.anchor())
                    barrier.release()
                    writer.await()
                    if (!stopWarming) eviction.await()

                    assertNull(model.refreshPhase(Failed).transcript)
                    assertEquals(listOf(emptyCursor, emptyCursor), svc.requested)
                    assertNull(lease.cachedHistory())

                    // The same cursor can become authorized again. Its commit must outlive the
                    // delete.
                    svc.rowsRead = read
                    model.refreshPhase()
                    assertTrue(deleted.isCompleted)
                    val stored = checkNotNull(lease.cp())
                    assertEquals(denied.cursor, stored.cursor)
                    assertEquals(read(CHAT_PERSONAL, emptyCursor).rows, stored.rows)
                    assertNull(model.anchor())
                }
            }
        }
    }

    @Test
    fun warmDenialStillClearsTheSameHistoryAfterAForegroundReadFailure() =
        driverSessionTest(Service().apply { failOffline() }) { driver, lease, _, model ->
            lease.saveWithAnchor(checkpoint())
            val baseline = lease.baseline()
            driver.failRead.set(true)
            model.assertOpenFailsEmpty()
            assertFalse(driver.failRead.get())
            model.open(thread(CHAT_IN_PROJECT))
            model.denyWarmRead(baseline)
            model.assertOpenFailsEmpty()
            assertNull(model.anchor())
            assertNull(lease.cachedHistory())
        }

    @Test
    fun aLateWarmBatchCannotRestoreDeniedHistoryFromAnEmptyBaseline() =
        sessionTest(Service().apply { failOffline() }) { lease, _, model ->
            val before = lease.historyBaselines(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT))
            model.denyWarmRead(lease.baseline())
            val other = checkpoint(CHAT_IN_PROJECT)
            val historyRows =
                mapOf(CHAT_PERSONAL to checkpoint().rows, CHAT_IN_PROJECT to other.rows)
            lease.appendWarmedHistories(before, historyRows, 1234) { null }
            model.assertOpenFailsEmpty()
            assertEquals(other, lease.cp(CHAT_IN_PROJECT))
        }

    @Test
    fun oldWarmDenialCannotDiscardANetworkReadThatFailedToPersist() =
        driverSessionTest { driver, lease, svc, model ->
            val newer = row("newer-event", 38)
            svc.rowsRead = { _, _ -> HistoryPage(listOf(newer), newer.cursor(), false) }
            lease.save(checkpoint())
            val baseline = lease.baseline()
            driver.insertFailure.set(IOException("write failed"))
            val fresh = model.openPhase()
            assertEquals(newer.seqId, fresh.confirmation?.cursor?.seqId)
            assertNull(driver.insertFailure.get())
            svc.failOffline()
            model.open(thread(CHAT_IN_PROJECT))
            model.denyWarmRead(baseline)
            driver.resetCounts()
            assertSame(fresh.transcript, model.openPhase(phase = Failed).transcript)
            assertEquals(fresh.confirmation?.cursor, svc.requested.last())
            assertEquals(noReads, driver.reads())
            svc.rowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, false) }
            model.refreshPhase()
            assertEquals(fresh.confirmation?.cursor, lease.cp()?.cursor)
        }

    @Test
    fun staleWarmDenialPreservesAReconfirmedHistoryAtTheSameCursor() =
        sessionTest(wallMillis = { 1234 }) { lease, _, model ->
            val original = checkpoint()
            lease.save(original)
            val baseline = lease.baseline()
            val anchor = anchorOf(original)
            val fresh = model.openPhase()
            assertEquals(original.cursor, fresh.confirmation?.cursor)
            model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
            model.open(thread(CHAT_IN_PROJECT))
            model.denyWarmRead(baseline)
            assertEquals(anchor, model.anchor())
            assertEquals(original, lease.cp())
            model.open(thread())
            assertSame(fresh.transcript, model.st().transcript)
        }

    @Test
    fun anOlderWarmingCommitCannotDismissADenialFromANewerRequest() =
        sessionTest { lease, _, model ->
            val barrier = RequestBarrier()
            barrier.run {
                val original = checkpoint()
                lease.save(original)
                val earlier = lease.baseline()
                val writer = async {
                    lease.saveWarmed(original.copy(replaced = true), 2345, earlier) {
                        barrier.hold()
                        null
                    }
                }
                barrier.await()
                val later = lease.baseline()
                barrier.release()
                writer.await()
                assertEquals(2345L, lease.cachedHistory()?.confirmedAt)
                model.denyWarmRead(later)
                assertNull(lease.cachedHistory())
            }
        }

    @Test
    fun aNewSnapshotCanAdvancePastTheRefreshThatSupersededItsBatch() = runTest {
        val lease = openLease()
        lease.save(history(37..37), 100)
        val batch = lease.baseline()
        lease.save(history(37..38), 200)
        val snapshot = lease.beginRecoveryRequest(batch, startsSnapshot = true)
        val page = lease.beginRecoveryRequest(snapshot, startsSnapshot = false)
        val latest = history(36..39)
        lease.saveWarmed(latest.copy(replaced = true), 300, page)
        assertEquals(latest, lease.cp())
    }

    @Test
    fun aNewerCatchUpWithNoChangesProtectsThePositionFromAnOlderDenial() =
        sessionTest { lease, _, model ->
            val original = checkpoint()
            val anchor = lease.saveWithAnchor(original)
            val earlier = lease.baseline()
            lease.appendSingle(emptyList(), 2345)
            model.denyWarmRead(earlier)
            assertEquals(anchor, model.anchor())
            assertEquals(original, lease.cp())
        }

    @Test
    fun aFailedPositionRewriteCannotRestoreADeletedChatsPositionAfterReopening() = runTest {
        val dir = temporary.newFolder()
        val pos = ConversationAnchor("old", 15f)
        val staging = dir.resolve("reading-${identity.workspaceStorageKey()}.json.new")
        withLeaseAndCloseStore(cache(dir)) { lease ->
            lease.save(checkpoint())
            lease.saveReadingAnchor(CHAT_PERSONAL, pos)
            lease.saveReadingAnchor(CHAT_IN_PROJECT, pos)
            assertTrue(staging.mkdir())
            lease.deleteHistory(CHAT_PERSONAL)
        }
        assertTrue(staging.delete())

        withLeaseAndCloseStore(cache(dir)) { next ->
            assertNull(next.loadReadingAnchor(CHAT_PERSONAL))
            assertEquals(pos, next.loadReadingAnchor(CHAT_IN_PROJECT))
            next.save(checkpoint(), 2345)
        }
        val restored = openLease(cache(dir))
        assertNull(restored.loadReadingAnchor(CHAT_PERSONAL))
        assertEquals(pos, restored.loadReadingAnchor(CHAT_IN_PROJECT))
        assertEquals(checkpoint(), restored.cp())
    }

    @Test
    fun failedWarmDeletionCannotRestoreDeniedRowsBeforeFreshAccess() = runTest {
        val driver = HistoryDriver()
        val dir = temporary.newFolder()
        val svc = Service()
        val read = svc.rowsRead
        val request = CompletableDeferred<HistoryCursor>()
        val resume = CompletableDeferred<Unit>()
        suspend fun assertSqlDenial(lease: ChatCacheStore.Lease, model: HistoryModel) {
            val base = lease.baseline()
            expectFailure<SQLException> { model.denyWarmRead(base) }
        }
        suspend fun sessionAndCloseStore(
            store: ChatCacheStore,
            block: suspend (ChatCacheStore.Lease, HistoryModel) -> Unit,
        ) = store.useCache {
            withHistoryModel(svc, openLease(store)) { model, lease -> block(lease, model) }
        }
        sessionAndCloseStore(cache(driver, dir)) { lease, model ->
            val anchor = lease.saveWithAnchor(history(1..2))
            completeOnExit(resume) {
                assertEquals(anchor, model.anchor())
                driver.beforeDelete = {
                    throw SQLException("Error code: 13, message: database is full")
                }
                assertSqlDenial(lease, model)
                driver.beforeDelete = {}
                assertNull(lease.cachedHistory())
                svc.rowsRead = { id, cursor ->
                    request.complete(cursor)
                    resume.await()
                    read(id, cursor)
                }
                model.open(thread())
                assertEquals(emptyCursor, request.await())
                assertNull(model.st().transcript)
                resume.complete(Unit)
                assertEquals(checkpoint().cursor, model.awaitPhase(Ready).confirmation?.cursor)
                assertNull(model.anchor())
                assertEquals(read(CHAT_PERSONAL, emptyCursor).rows, lease.cp()?.rows)
                // Lose access again and restart with the failed transaction still on disk.
                model.open(thread(CHAT_IN_PROJECT))
                driver.beforeDelete = { throw SQLException("delete rolled back") }
                assertSqlDenial(lease, model)
            }
        }
        sessionAndCloseStore(cache(dir)) { next, offline ->
            svc.failOffline()
            offline.assertOpenFailsEmpty()
            assertNull(next.baseline().cursor)
            svc.rowsRead = read
            offline.refreshPhase()
        }
        assertEquals(checkpoint().cursor, openLease(cache(dir)).cp()?.cursor)
    }

    @Test
    fun rebuildingTheDatabaseCannotOverrideADenialOfARetainedConversation() =
        driverSessionTest { driver, lease, svc, model ->
            model.openPhase()
            model.openPhase(CHAT_IN_PROJECT)
            val baseline = lease.baseline()
            driver.beforePayload = {
                throw SQLException("Error code: 11, message: corrupt database")
            }
            assertNull(lease.cachedHistory(CHAT_IN_PROJECT))
            driver.beforePayload = {}
            model.denyWarmRead(baseline)
            svc.failOffline()
            model.assertOpenFailsEmpty()
        }
}

internal class HistoryCacheRevisionTest : HistoryCacheTestFixture() {
    @Test
    fun refreshKeepsAnOlderAnchorWhenAnotherWriterReplacesHistoryAtTheSameCursor() =
        sessionTest { lease, service, model ->
            // The first message and last read boundary are on different pages. Usage advances
            // the cursor without moving the read boundary.
            val middle = history(2..129).rows
            val anchor = ConversationAnchor(middle.first().id, 28f)
            val tail = row("usage", 131, type = "usage.recorded", payload = "null")
            fun snapshot(version: String): Checkpoint {
                val end = row("$version-end", 130, type = "run.completed", payload = "null")
                val rows = listOf(row("$version-start", 1)) + middle + end + tail
                return Checkpoint(CHAT_PERSONAL, rows, tail.cursor())
            }

            lease.save(snapshot("old"))
            lease.saveReadingAnchor(CHAT_PERSONAL, anchor)
            val refresh = SuspendGate()
            service.rowsRead = { _, cursor ->
                refresh.hold()
                emptyHistoryPage(cursor)
            }
            completeOnExit(refresh.release) {
                model.open(thread())
                refresh.started.await()
                val cached = model.st()
                assertEquals(ChatListSource.Cache, cached.source)
                assertEquals(anchor, model.anchor())
                assertEquals(listOf("old-start", anchor.eventId), cached.ids().take(2))
                assertEquals("old-end", cached.cachedConfirmation?.readBoundary?.eventId)

                lease.save(snapshot("new").copy(replaced = true), 2345)
                refresh.release.complete(Unit)
                val ready = model.awaitPhase(Ready)
                assertEquals(listOf("new-start", anchor.eventId), ready.ids().take(2))
                assertEquals("new-end", ready.confirmation?.readBoundary?.eventId)
                assertEquals(anchor, model.anchor())
            }
        }

    @Test
    fun aFreshPageConfirmsAccessWithoutReplacingANewerPrefixAtTheSameCursor() = runTest {
        val root = temporary.newFolder()
        val initial = history(37..37)
        val restored = history(36..37)
        withLeaseAndCloseStore(cache(root)) { lease ->
            lease.save(initial, 100)
            val snapshot = lease.beginRecoveryRequest(lease.baseline(), startsSnapshot = true)
            lease.save(restored.copy(replaced = true), 200)
            val earlier = lease.baseline()
            val page = lease.beginRecoveryRequest(snapshot, startsSnapshot = false)
            lease.saveWarmed(initial.copy(replaced = true), 300, page)
            lease.deleteHistory(CHAT_PERSONAL, earlier.request)
        }
        assertEquals(restored, openLease(cache(root)).cp())
    }

    @Test
    fun warmBatchReadsScopesOnceAndContinuesPastAnOverlappingPush() =
        driverLeaseTest { driver, lease ->
            lease.saveChecked(history(1..1), 100)
            val push = lease.historyBaselines(listOf(CHAT_PERSONAL))
            val fresh = history(1..2, CHAT_IN_PROJECT)
            val events =
                mapOf(
                    CHAT_IN_PROJECT to fresh.rows,
                    "unchanged" to emptyList(),
                    CHAT_PERSONAL to history(2..3).rows,
                )
            val batch = lease.historyBaselines(events.keys.toList())

            driver.resetCounts()
            lease.appendSingle(history(2..2).rows, 200, baselines = push)
            assertEquals(1, driver.scopeQueries.get())
            driver.resetCounts()
            lease.appendWarmedHistories(batch, events, 300) { null }
            assertEquals(1, driver.scopeQueries.get())
            assertEquals(noReads, driver.reads())
            assertEquals(history(1..3), lease.cp())
            assertEquals(fresh, lease.cp(CHAT_IN_PROJECT))
            assertNull(lease.cp("unchanged"))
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
        assertNull(lease.cp())
        assertNull(lease.cp(CHAT_IN_PROJECT))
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
            assertEquals(checkpoint(), lease.cp())
            assertNull(lease.cp(CHAT_IN_PROJECT))
            assertNull(lease.cp("superseded"))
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
        assertEquals(checkpoint(ids.first()), lease.cp(ids.first()))
        assertEquals(checkpoint(ids.last()), lease.cp(ids.last()))
    }

    @Test
    fun overlappingWarmWritesCannotJoinDifferentEventsAtTheSameSequence() = runTest {
        val lease = openLease()
        val earlier = lease.historyBaselines(listOf(CHAT_PERSONAL))
        val later = lease.historyBaselines(listOf(CHAT_PERSONAL))
        val stored = history(37..38)
        lease.appendSingle(stored.rows, 100, baselines = earlier)
        lease.appendSingle(
            listOf(stored.rows.first(), row("different", 38), row("reply", 39)),
            200,
            baselines = later,
        )
        assertEquals(stored, lease.cp())
    }

    @Test
    fun aColdWarmBatchCanContinueFromANewlySavedEmptySnapshot() = runTest {
        val lease = openLease()
        val earlier = lease.baseline()
        val later = lease.historyBaselines(listOf(CHAT_PERSONAL))
        lease.saveWarmed(Checkpoint(CHAT_PERSONAL, emptyList(), emptyCursor, true), 100, earlier)
        val first = checkpoint()
        lease.appendSingle(first.rows, 200, baselines = later)
        assertEquals(first, lease.cp())
    }

    @Test
    fun corruptReadersDrainAndRecoverTheSameDatabaseOnce() = driverLeaseTest { driver, lease ->
        val data = history(1..2)
        lease.save(data)
        val bothReading = CountDownLatch(2)
        driver.beforePayload = {
            bothReading.countDown()
            check(bothReading.await(5, TimeUnit.SECONDS))
            throw SQLException("Error code: 11, message: corrupt database")
        }
        val epoch = lease.databaseEpoch
        val readers = List(2) { async { lease.cachedHistory() } }
        readers.forEachIndexed { index, reader -> assertNull("reader $index", reader.await()) }
        assertEquals(epoch + 1, lease.databaseEpoch)
        driver.beforePayload = {}
        lease.save(data, 2345)
        assertEquals(data, lease.cp())
    }

    @Test
    fun switchingWorkspacesWhileReadingHistoryRejectsTheOldSnapshot() = runTest {
        val driver = HistoryDriver()
        val store = cache(driver)
        val old = openLease(store)
        old.saveChecked(history(1..2))
        val barrier = RequestBarrier()
        driver.beforePayload = barrier::hold
        val reader = async { runCatching { old.cachedHistory() } }
        val replacement = barrier.run {
            barrier.await()
            store.open(identity.copy(workspaceId = "other")) { true }
        }
        replacement.use { current ->
            assertTrue(reader.await().exceptionOrNull() is CancellationException)
            driver.beforePayload = {}
            assertNull(current.cp())
            val fresh = history(1..3)
            current.saveChecked(fresh)
            old.close()
            assertEquals(fresh, current.cp())
        }
    }

    @Test
    fun deleteAndRecreateAtTheSameCursorReloadsTheNewPrefix() = driverLeaseTest { driver, lease ->
        val original = history(2..2)
        val oldReceipt = lease.saveChecked(original)
        lease.deleteHistory(CHAT_PERSONAL)
        val recreated = history(1..2)
        lease.save(recreated, 2345)

        driver.resetCounts()
        assertNull(lease.save(original, 3456, oldReceipt))
        assertEquals(original.cursor, recreated.cursor)
        assertEquals(recreated.rows, checkNotNull(lease.cp()).rows)
        assertEquals(ReadWork(1, 2), driver.reads())
    }

    @Test
    fun failedReplacementRollsBackAndPreservesTheCommittedReceipt() =
        driverLeaseTest { driver, lease ->
            val original = history(2..2)
            val receipt = lease.saveChecked(original)
            driver.insertFailure.set(SQLException("Error code: 13, message: database is full"))
            assertTrue(
                runCatching { lease.save(history(1..2).copy(replaced = true), 2345) }.isFailure,
            )
            assertNull(driver.insertFailure.get())

            val stored = checkNotNull(lease.cachedHistory())
            driver.resetCounts()
            assertEquals(original.rows, lease.saveChecked(original, 1234, receipt).checkpoint.rows)
            assertEquals(original.rows, stored.checkpoint.rows)
            assertEquals(1234L, stored.confirmedAt)
            assertEquals(noReads, driver.reads())
        }

    @Test
    fun corruptWriteRetriesAndInvalidatesEarlierReceiptsAtTheSameCursor() =
        driverLeaseTest { driver, lease ->
            val original = history(2..2)
            val receipt = lease.saveChecked(original)
            val rebuilt = history(1..2).copy(replaced = true)
            // SQLITE_CORRUPT_INDEX uses SQLITE_CORRUPT as its primary result code.
            driver.insertFailure.set(SQLException("Error code: 779, message: malformed index"))

            assertNotNull(lease.save(rebuilt, 2345))
            assertNull(lease.save(original, 2345, receipt))
            val readback = checkNotNull(lease.cachedHistory())
            assertEquals(original.cursor, readback.checkpoint.cursor)
            assertEquals(rebuilt.rows, readback.checkpoint.rows)
            assertEquals(2345L, readback.confirmedAt)
        }

    @Test
    fun aNewLeaseRequiresDiskRowsForThePreviousLeasesReceipt() = runTest {
        val driver = HistoryDriver()
        val store = cache(driver)
        val original = history(1..2)
        val receipt = openLease(store).use { it.saveChecked(original) }
        openLease(store).use { lease ->
            driver.resetCounts()
            assertNull(lease.save(original, 2345, receipt))
            assertEquals(original.rows, checkNotNull(lease.cp()).rows)
            assertEquals(ReadWork(1, 2), driver.reads())
        }
    }
}

internal abstract class HistoryCacheTestFixture : ConversationHistoryTestFixture() {
    protected val noReads = ReadWork(0, 0)
    protected val emptyCursor = HistoryCursor()

    protected fun openLease(store: ChatCacheStore = cache()) = store.open(identity) { true }

    protected suspend fun withLeaseAndCloseStore(
        store: ChatCacheStore,
        block: suspend (ChatCacheStore.Lease) -> Unit,
    ) = store.useCache { openLease(store).use { block(it) } }

    protected fun sessionTest(
        service: Service = Service(),
        wallMillis: () -> Long = System::currentTimeMillis,
        block: suspend TestScope.(ChatCacheStore.Lease, Service, HistoryModel) -> Unit,
    ) = runTest {
        withHistoryModel(service, wallMillis = wallMillis) { model, lease ->
            block(lease, service, model)
        }
    }

    protected fun driverSessionTest(
        service: Service = Service(),
        block:
            suspend TestScope.(HistoryDriver, ChatCacheStore.Lease, Service, HistoryModel) -> Unit,
    ) = runTest {
        val driver = HistoryDriver()
        withHistoryModel(service, openLease(cache(driver))) { model, lease ->
            block(driver, lease, service, model)
        }
    }

    protected fun driverLeaseTest(
        block: suspend TestScope.(HistoryDriver, ChatCacheStore.Lease) -> Unit,
    ) = runTest {
        val driver = HistoryDriver()
        openLease(cache(driver)).use { block(driver, it) }
    }

    protected fun <T> CoroutineScope.asyncNow(block: suspend CoroutineScope.() -> T) =
        async(start = CoroutineStart.UNDISPATCHED, block = block)

    protected fun HistoryModel.st() = uiState.value

    protected suspend fun HistoryModel.anchor() = restoreReadingAnchor(CHAT_PERSONAL)

    protected suspend fun HistoryModel.awaitPhase(phase: HistoryPhase) = uiState.first {
        it.phase == phase
    }

    protected suspend fun HistoryModel.openPhase(
        id: String = CHAT_PERSONAL,
        phase: HistoryPhase = Ready,
    ): ConversationUiState {
        open(thread(id))
        return awaitPhase(phase)
    }

    protected suspend fun HistoryModel.assertOpenFailsEmpty() =
        assertNull(openPhase(phase = Failed).transcript)

    protected suspend fun HistoryModel.refreshPhase(
        phase: HistoryPhase = Ready,
    ): ConversationUiState {
        refresh()
        return awaitPhase(phase)
    }

    protected suspend fun ChatCacheStore.Lease.cachedHistory(id: String = CHAT_PERSONAL) =
        loadHistory(id)

    protected suspend fun ChatCacheStore.Lease.cp(id: String = CHAT_PERSONAL) =
        loadHistory(id)?.checkpoint

    protected suspend fun ChatCacheStore.Lease.baseline(id: String = CHAT_PERSONAL) =
        warmBaselineFor(id)

    protected suspend fun ChatCacheStore.Lease.save(
        cp: Checkpoint,
        at: Long = 1234,
        base: CachedHistory? = null,
    ) = saveHistory(cp, at, base)

    protected suspend fun ChatCacheStore.Lease.saveChecked(
        cp: Checkpoint,
        at: Long = 1234,
        base: CachedHistory? = null,
    ) = checkNotNull(saveHistory(cp, at, base))

    protected suspend fun ChatCacheStore.Lease.saveWithAnchor(cp: Checkpoint) =
        anchorOf(cp).also {
            saveHistory(cp, 1234)
            saveReadingAnchor(CHAT_PERSONAL, it)
        }

    protected suspend fun ChatCacheStore.Lease.saveWarmed(
        cp: Checkpoint,
        at: Long,
        base: HistoryWarmBaseline? = null,
        selected: () -> String? = { null },
    ) = saveWarmedHistory(cp, at, base ?: baseline(cp.threadId), selected)

    protected suspend fun ChatCacheStore.Lease.appendSingle(
        rows: List<HistoryEvent>,
        at: Long,
        thread: String = CHAT_PERSONAL,
        baselines: Map<String, HistoryWarmBaseline>? = null,
        selected: () -> String? = { null },
    ) =
        appendWarmedHistories(
            baselines ?: historyBaselines(listOf(thread)),
            mapOf(thread to rows),
            at,
            selected,
        )

    protected fun HistoryEvent.cursor() = HistoryCursor(id, seqId)

    protected fun ConversationUiState.ids() = transcript!!.messages.map { it.id }

    protected fun anchorOf(cp: Checkpoint) = ConversationAnchor(cp.rows.last().id, 28f)

    protected fun Service.failOffline() {
        rowsRead = { _, _ -> throw IOException("offline") }
    }

    protected fun cache(driver: SQLiteDriver, root: File = temporary.newFolder()) =
        chatCacheStoreWithDriver(root, driver).also { stores += it }

    protected fun history(range: IntRange, thread: String = CHAT_PERSONAL): Checkpoint {
        val rows = range.map { testHistoryEvent("$thread-$it", it.toLong(), thread) }
        return Checkpoint(thread, rows, rows.last().cursor())
    }

    protected data class ReadWork(val queries: Int, val rows: Int)

    /** Observes executed payload pages while keeping Room and SQLite reads/writes real. */
    protected class HistoryDriver : SQLiteDriver {
        private val native = BundledSQLiteDriver()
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

        fun reads() = ReadWork(queries.get(), rows.get())

        override fun open(fileName: String): SQLiteConnection {
            val connection = native.open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    val statement = connection.prepare(sql)
                    val payloadPage = sql.startsWith("SELECT") && "FROM history_events " in sql
                    val historyInsert = sql.startsWith("INSERT") && "history_events" in sql
                    return object : SQLiteStatement by statement {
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
        }
    }
}
