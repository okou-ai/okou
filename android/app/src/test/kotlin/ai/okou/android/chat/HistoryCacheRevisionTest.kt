package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.chat.HistoryPhase.Failed
import ai.okou.android.chat.HistoryPhase.Loading
import ai.okou.android.chat.HistoryPhase.Missing
import ai.okou.android.chat.HistoryPhase.Ready
import ai.okou.android.historyEventWire
import android.database.SQLException
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class HistoryAccessTest : HistoryCacheTestFixture() {
    @Test
    fun reopeningAfterAWarmCommitUsesTheNewTailEvenWhenOffline() =
        sessionTest { lease, svc, model ->
            val initial = model.openPhase()
            model.openPhase(CHAT_IN_PROJECT)
            val reply = row("new-reply", 38)
            lease.appendSingle(listOf(reply), 2345) { model.st().thread?.id }
            svc.failOffline()
            model.open(thread())
            assertSame(initial.transcript, model.st().transcript)
            val failed = model.awaitPhase(Failed)
            assertEquals(reply.id, failed.ids().last())
            assertEquals(HistoryCursor(reply.id, reply.seqId), svc.requested.last())
            assertEquals(ChatListSource.Cache, failed.source)
            assertNull(failed.confirmation)
            assertEquals(0, svc.markCount)
        }

    @Test
    fun openingDuringAWarmCommitPreservesTheNewTailAcrossOfflineAndOnlineRefresh() {
        for (offline in listOf(true, false)) {
            val initial = checkpoint()
            val reply = row("new-reply", 38)
            val later = row("later-reply", 39)
            val barrier = Barrier()
            val requested = CompletableDeferred<HistoryCursor>()
            val respond = CompletableDeferred<Unit>()
            val svc =
                Service().apply {
                    rowsRead = { _, cursor ->
                        requested.complete(cursor)
                        respond.await()
                        if (offline) throw IOException("offline")
                        HistoryPage(listOf(later), later.cursor(), false)
                    }
                }
            sessionTest(svc) { lease, _, model ->
                lease.save(initial)
                val writer = async {
                    lease.appendSingle(listOf(reply), 2345) {
                        val selected = model.st().thread?.id
                        barrier.hold()
                        selected
                    }
                }
                barrier.run {
                    try {
                        barrier.await()
                        model.open(thread())
                        assertEquals(initial.cursor, requested.await())
                        assertEquals(initial.cursor.eventId, model.st().ids().last())
                        barrier.release()
                        writer.await()
                        val cached =
                            model.uiState.first {
                                it.cachedConfirmation?.cursor?.seqId == reply.seqId
                            }
                        assertEquals(Loading, cached.phase)
                        assertEquals(reply.id, cached.ids().last())
                        respond.complete(Unit)
                        if (offline) {
                            val failed = model.awaitPhase(Failed)
                            assertSame(cached.transcript, failed.transcript)
                            assertEquals(ChatListSource.Cache, failed.source)
                            assertNull(failed.confirmation)
                        } else {
                            val ready = model.awaitPhase(Ready)
                            assertEquals(
                                listOf(initial.cursor.eventId, reply.id, later.id),
                                ready.ids(),
                            )
                            assertEquals(later.seqId, ready.confirmation?.cursor?.seqId)
                        }
                        assertEquals(0, svc.markCount)
                    } finally {
                        respond.complete(Unit)
                    }
                }
            }
        }
    }

    @Test
    fun lateWarmCommitDuringSnapshotRestoresOfflineScreensWithoutRevealingDeniedAccess() {
        val cases =
            listOf(
                Triple(IOException("offline"), Failed, false),
                Triple(IOException("offline"), Missing, true),
                Triple(ApiFailure.Http(403, null, null, null), Missing, false),
            )
        for ((error, phase, previouslyDenied) in cases) {
            sessionTest { lease, svc, model ->
                val barrier = Barrier()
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
            val barrier = Barrier()
            driver.beforeDelete = barrier::hold
            val requested = CompletableDeferred<HistoryCursor>()
            val resume = CompletableDeferred<Unit>()
            barrier.run {
                try {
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
                } finally {
                    resume.complete(Unit)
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
                val barrier = Barrier()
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
            lease.appendWarmedHistories(
                before,
                mapOf(CHAT_PERSONAL to checkpoint().rows, CHAT_IN_PROJECT to other.rows),
                1234,
            ) {
                null
            }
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
            val barrier = Barrier()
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
        suspend fun assertSqlDenial(lease: ChatCacheStore.Lease, model: ConversationHistoryModel) {
            val base = lease.baseline()
            assertTrue(runCatching { model.denyWarmRead(base) }.exceptionOrNull() is SQLException)
        }
        suspend fun sessionAndCloseStore(
            store: ChatCacheStore,
            block: suspend (ChatCacheStore.Lease, ConversationHistoryModel) -> Unit,
        ) =
            try {
                withHistorySession(store = store, service = svc) { l, _, m -> block(l, m) }
            } finally {
                withContext(NonCancellable) { store.close() }
            }
        sessionAndCloseStore(cache(driver, dir)) { lease, model ->
            val anchor = lease.saveWithAnchor(history(1..2))
            try {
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
            } finally {
                resume.complete(Unit)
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class HistoryCacheRevisionTest : HistoryCacheTestFixture() {
    @Test
    fun laterWarmBatchAndSnapshotAdvanceBeyondAnOverlappingCommit() {
        for (rebuild in listOf(false, true)) {
            runTest {
                val root = temporary.newFolder()
                val original = history(37..37)
                val latest = history((if (rebuild) 36 else 37)..39)
                withLeaseAndCloseStore(cache(root)) { lease ->
                    lease.save(original, 100)
                    // A push is committing 38 when the foreground warmer reads the previous WAL
                    // snapshot.
                    val barrier = Barrier()
                    val push = async {
                        lease.appendSingle(history(38..38).rows, 200) {
                            barrier.hold()
                            null
                        }
                    }
                    val foreground = barrier.run {
                        barrier.await()
                        lease.historyBaselines(listOf(CHAT_PERSONAL))
                    }
                    push.await()
                    val baseline = foreground.getValue(CHAT_PERSONAL)
                    assertEquals(original.cursor, baseline.cursor)
                    assertEquals(38L, lease.cp()?.cursor?.seqId)
                    if (rebuild) lease.saveWarmed(latest.copy(replaced = true), 300, baseline)
                    else lease.appendSingle(latest.rows.drop(1), 300, baselines = foreground)
                }

                val svc = Service().apply { failOffline() }
                withHistorySession(store = cache(root), service = svc) { _, _, model ->
                    val failed = model.openPhase(phase = Failed)
                    assertEquals(latest.rows.map { it.id }, failed.ids())
                    assertEquals(latest.cursor, svc.requested.single())
                    assertNull(failed.confirmation)
                }
            }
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
        lease.saveWarmed(
            HistoryCheckpoint(CHAT_PERSONAL, emptyList(), emptyCursor, true),
            100,
            earlier,
        )
        val first = checkpoint()
        lease.appendSingle(first.rows, 200, baselines = later)
        assertEquals(first, lease.cp())
    }

    @Test
    fun warmCommitsAfterUnsavedAppendsAdvanceOrRebuildWithoutRollingBack() {
        for ((warmed, expected) in listOf(37..40 to 37..40, 36..39 to 36..39, 37..38 to 37..39)) {
            driverSessionTest { driver, lease, svc, model ->
                val initial = history(37..37)
                val unsaved = history(37..39)
                val background = history(warmed)
                val latest = history(expected)
                lease.save(initial, 100)
                svc.rowsRead = { _, _ -> HistoryPage(unsaved.rows.drop(1), unsaved.cursor, false) }
                driver.insertFailure.set(IOException("write failed"))
                val ready = model.openPhase()
                assertEquals(unsaved.cursor, ready.confirmation?.cursor)
                assertEquals(initial, lease.cp())

                svc.failOffline()
                model.openPhase(CHAT_IN_PROJECT, Failed)
                val selected = { model.st().thread?.id }
                if (warmed.first < initial.cursor.seqId) {
                    lease.saveWarmed(background.copy(replaced = true), 200, selected = selected)
                } else {
                    lease.appendSingle(background.rows.drop(1), 200, selected = selected)
                }
                assertEquals(background, lease.cp())
                driver.resetCounts()
                model.open(thread())
                assertSame(ready.transcript, model.st().transcript)
                val reopened = model.awaitPhase(Failed)
                assertEquals(latest.rows.map { it.id }, reopened.ids())
                assertEquals(latest.cursor, svc.requested.last())
                assertNull(reopened.confirmation)
                if (warmed != expected) assertEquals(noReads, driver.reads())

                driver.resetCounts()
                svc.rowsRead = { _, from -> HistoryPage(emptyList(), from, false) }
                assertEquals(latest.cursor, model.refreshPhase().confirmation?.cursor)
                if (warmed == expected) assertEquals(noReads, driver.reads())
                assertEquals(latest, lease.cp())
            }
        }
    }

    @Test
    fun anOldDiskPrefixCannotReplaceAnUnsavedSnapshotAtTheSameCursor() =
        driverSessionTest { driver, lease, svc, model ->
            val initial = checkpoint()
            lease.save(initial, 100)
            val rebuilt = listOf(row("archived", 36)) + initial.rows
            var expired = true
            svc.rowsRead = { _, cursor ->
                if (expired) {
                    expired = false
                    throw ApiFailure.Http(410, null, null, null)
                }
                HistoryPage(if (cursor.seqId == 0L) rebuilt else emptyList(), initial.cursor, false)
            }
            driver.insertFailure.set(IOException("write failed"))
            val fresh = model.openPhase()
            assertEquals(rebuilt.map { it.id }, fresh.ids())
            assertEquals(initial, lease.cp())
            svc.failOffline()
            model.openPhase(CHAT_IN_PROJECT, Failed)
            assertSame(fresh.transcript, model.openPhase(phase = Failed).transcript)
        }

    @Test
    fun concurrentReadAndReadFailureDuringReplacementCannotCertifyAnOlderCursor() {
        for ((range, failRead) in listOf((1..2) to false, (1..3) to true)) {
            driverLeaseTest { driver, lease ->
                val original = history(2..2)
                lease.save(original)
                val barrier = Barrier()
                driver.beforePayload = {
                    barrier.hold()
                    if (failRead) throw IOException("Unreadable old snapshot")
                }
                val reader = async { runCatching { lease.cachedHistory() } }
                val replacement = history(range)
                barrier.run {
                    barrier.await()
                    lease.save(replacement.copy(replaced = true), 2345)
                }
                val result = reader.await()
                if (failRead) {
                    assertTrue(result.exceptionOrNull() is IOException)
                    driver.beforePayload = {}
                    assertNull(lease.save(original, 3456))
                } else {
                    val stale = checkNotNull(result.getOrThrow())
                    assertEquals(original, stale.checkpoint)
                    assertNull(lease.save(original, 3456, stale))
                }
                assertEquals(replacement, lease.cp())
            }
        }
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
        val barrier = Barrier()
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
    fun closeDrainsAnAdmittedReaderBeforeReopening() = runTest {
        val driver = HistoryDriver()
        val store = cache(driver)
        val lease = openLease(store)
        val data = history(1..2)
        lease.save(data)
        val barrier = Barrier()
        driver.beforePayload = barrier::hold
        val reader = async { runCatching { lease.cachedHistory() } }
        barrier.await()
        withContext(Dispatchers.IO) {
            val closing = async(start = CoroutineStart.UNDISPATCHED) { store.close() }
            barrier.run {
                assertTrue(lease.retired)
                assertFalse(closing.isCompleted)
            }
            closing.await()
        }
        assertTrue(reader.await().exceptionOrNull() is CancellationException)
        assertEquals(data, openLease(store).cp())
    }

    @Test
    fun unrelatedChatReplacementAndDeletionPreserveReuseBeforeSaveAndAfterCommit() {
        val mutations: List<Pair<String, suspend (ChatCacheStore.Lease) -> Unit>> =
            listOf(
                "replacement" to
                    {
                        it.saveWarmed(
                            history(1..2, CHAT_IN_PROJECT).copy(replaced = true),
                            2345,
                        ) {
                            CHAT_PERSONAL
                        }
                    },
                "deletion" to
                    {
                        it.save(history(2..2, CHAT_IN_PROJECT), 2345)
                        it.deleteHistory(CHAT_IN_PROJECT)
                    },
            )
        for ((mutation, mutate) in mutations) {
            driverLeaseTest { driver, lease ->
                val baseline = lease.saveChecked(history(1..256))
                lease.save(history(2..2, CHAT_IN_PROJECT))
                mutate(lease)

                val appended = history(1..257)
                driver.resetCounts()
                val readback = lease.saveChecked(appended, 3456, baseline)
                val beforeSave = driver.reads()

                val nextCommit = lease.save(appended, 4567, readback)
                mutate(lease)
                driver.resetCounts()
                val nextReadback = lease.saveChecked(appended, 4567, nextCommit)
                val afterCommit = driver.reads()
                val measurement =
                    "$mutation, 257 rows: before save=$beforeSave; after commit=$afterCommit"
                assertEquals(appended.rows, readback.checkpoint.rows)
                assertEquals(appended.rows, nextReadback.checkpoint.rows)
                assertEquals(4567L, nextReadback.confirmedAt)
                assertEquals(
                    measurement,
                    listOf(noReads, noReads),
                    listOf(beforeSave, afterCommit),
                )
            }
        }
    }

    @Test
    fun warmingRepairPreservesOtherChatsAndReloadsTheRepairedPrefix() =
        driverLeaseTest { driver, lease ->
            val selected = history(1..257)
            val selectedReceipt = lease.saveChecked(selected)
            val original = history(2..2, CHAT_IN_PROJECT)
            val oldReceipt = lease.saveChecked(original)
            driver.failRead.set(true)
            assertTrue(runCatching { lease.cachedHistory(CHAT_IN_PROJECT) }.isFailure)
            assertFalse(driver.failRead.get())
            val repaired = history(1..2, CHAT_IN_PROJECT)
            val baselines = lease.historyBaselines(listOf(CHAT_IN_PROJECT))
            assertNull(baselines.getValue(CHAT_IN_PROJECT).cursor)
            lease.appendSingle(repaired.rows, 2345, CHAT_IN_PROJECT, baselines) { CHAT_PERSONAL }

            driver.resetCounts()
            val selectedRead = lease.saveChecked(selected, 3456, selectedReceipt)
            val selectedReads = driver.reads()
            driver.resetCounts()
            assertNull(lease.save(original, 3456, oldReceipt))
            assertEquals(selected.rows, selectedRead.checkpoint.rows)
            assertEquals(repaired.rows, checkNotNull(lease.cp(CHAT_IN_PROJECT)).rows)
            assertEquals(ReadWork(1, 2), driver.reads())
            assertEquals(
                "selected chat after warming repair: $selectedReads",
                noReads,
                selectedReads,
            )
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

    @Test
    fun warmingReadsOnlyScopeMetadataInBoundedBatchesAndKeepsCandidateOrder() = runTest {
        val driver = HistoryDriver()
        val store = cache(driver)
        store
            .open(identity.copy(workspaceId = "other")) { true }
            .use { it.save(history(1..1, "other-only")) }
        val histories =
            (101 downTo 1).map { history(it..it, "thread-$it") }.associateBy { it.threadId }
        val ids = histories.keys.toList()
        openLease(store).use { lease ->
            lease.appendWarmedHistories(
                lease.historyBaselines(ids),
                histories.mapValues { it.value.rows },
                1234,
            ) {
                null
            }
            suspend fun checkRead(candidates: List<String>, queries: Int) {
                driver.resetCounts()
                val baselines = lease.historyBaselines(candidates)
                assertEquals(queries, driver.scopeQueries.get())
                assertEquals(noReads, driver.reads())
                assertEquals(candidates, baselines.keys.toList())
                assertEquals(
                    candidates.map { histories[it]?.cursor },
                    baselines.values.map { it.cursor },
                )
            }
            checkRead(ids.take(1), 1)
            checkRead(ids, 1)
            checkRead(listOf("other-only") + ids.take(99) + "missing", 1)
            checkRead(ids.take(100) + List(898) { "missing-$it" } + ids.last(), 2)
        }
        store
            .open(identity.copy(authorizationScope = "changed")) { true }
            .use { lease ->
                assertTrue(lease.historyBaselines(ids).values.all { it.cursor == null })
            }
    }
}

internal abstract class HistoryCacheTestFixture : ConversationHistoryTestFixture() {
    protected val noReads = ReadWork(0, 0)
    protected val emptyCursor = HistoryCursor()

    protected class Barrier {
        private val entered = CompletableDeferred<Unit>()
        private val release = CountDownLatch(1)

        fun hold() {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
        }

        suspend fun await() = entered.await()

        fun release() = release.countDown()

        suspend fun <T> run(block: suspend () -> T): T =
            try {
                block()
            } finally {
                release()
            }
    }

    protected fun openLease(store: ChatCacheStore = cache()) = store.open(identity) { true }

    protected suspend fun withLeaseAndCloseStore(
        store: ChatCacheStore,
        block: suspend (ChatCacheStore.Lease) -> Unit,
    ) =
        try {
            openLease(store).use { block(it) }
        } finally {
            withContext(NonCancellable) { store.close() }
        }

    protected fun sessionTest(
        service: Service = Service(),
        wallMillis: (() -> Long)? = null,
        block: suspend TestScope.(ChatCacheStore.Lease, Service, ConversationHistoryModel) -> Unit,
    ) = runTest {
        withHistorySession(service = service, wallMillis = wallMillis) { l, s, m -> block(l, s, m) }
    }

    protected fun driverSessionTest(
        service: Service = Service(),
        block:
            suspend TestScope.(
                HistoryDriver,
                ChatCacheStore.Lease,
                Service,
                ConversationHistoryModel,
            ) -> Unit,
    ) = runTest {
        val driver = HistoryDriver()
        withHistorySession(driver, service = service) { l, s, m -> block(driver, l, s, m) }
    }

    protected suspend fun TestScope.withHistorySession(
        driver: SQLiteDriver? = null,
        store: ChatCacheStore = if (driver != null) cache(driver) else cache(),
        service: Service,
        wallMillis: (() -> Long)? = null,
        block: suspend (ChatCacheStore.Lease, Service, ConversationHistoryModel) -> Unit,
    ) {
        val lease = openLease(store)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                backgroundScope,
                { true },
                {},
                {},
                wallMillis = wallMillis ?: System::currentTimeMillis,
            )
        try {
            block(lease, service, model)
        } finally {
            try {
                model.close()
            } finally {
                lease.close()
            }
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

    protected fun ConversationHistoryModel.st() = uiState.value

    protected suspend fun ConversationHistoryModel.anchor() = restoreReadingAnchor(CHAT_PERSONAL)

    protected suspend fun ConversationHistoryModel.awaitPhase(phase: HistoryPhase) = uiState.first {
        it.phase == phase
    }

    protected suspend fun ConversationHistoryModel.openPhase(
        id: String = CHAT_PERSONAL,
        phase: HistoryPhase = Ready,
    ): ConversationUiState {
        open(thread(id))
        return awaitPhase(phase)
    }

    protected suspend fun ConversationHistoryModel.assertOpenFailsEmpty() =
        assertNull(openPhase(phase = Failed).transcript)

    protected suspend fun ConversationHistoryModel.refreshPhase(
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
        cp: HistoryCheckpoint,
        at: Long = 1234,
        base: CachedHistory? = null,
    ) = saveHistory(cp, at, base)

    protected suspend fun ChatCacheStore.Lease.saveChecked(
        cp: HistoryCheckpoint,
        at: Long = 1234,
        base: CachedHistory? = null,
    ) = checkNotNull(saveHistory(cp, at, base))

    protected suspend fun ChatCacheStore.Lease.saveWithAnchor(cp: HistoryCheckpoint) =
        anchorOf(cp).also {
            saveHistory(cp, 1234)
            saveReadingAnchor(CHAT_PERSONAL, it)
        }

    protected suspend fun ChatCacheStore.Lease.saveWarmed(
        cp: HistoryCheckpoint,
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

    protected fun anchorOf(cp: HistoryCheckpoint) = ConversationAnchor(cp.rows.last().id, 28f)

    protected fun Service.failOffline() {
        rowsRead = { _, _ -> throw IOException("offline") }
    }

    protected fun cache(driver: SQLiteDriver, root: File = temporary.newFolder()) =
        chatCacheStoreWithDriver(root, driver).also { stores += it }

    protected fun history(range: IntRange, thread: String = CHAT_PERSONAL): HistoryCheckpoint {
        val rows = range.map {
            HistoryEvent.decode(historyEventWire("$thread-$it", it.toLong(), thread))
        }
        return HistoryCheckpoint(thread, rows, rows.last().cursor())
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
