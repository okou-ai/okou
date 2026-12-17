package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.historyEventWire
import android.database.SQLException
import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class HistoryAccessTest : HistoryCacheTestFixture() {
    @Test
    fun reopeningAfterAWarmCommitUsesTheNewTailEvenWhenOffline() = runTest {
        withHistorySession { lease, service, model ->
            model.open(thread())
            val initial = model.awaitPhase(HistoryPhase.Ready)
            model.open(thread(CHAT_IN_PROJECT))
            model.awaitPhase(HistoryPhase.Ready)
            val reply = row(id = "new-reply", seq = 38)
            lease.appendWarmedHistories(
                lease.historyBaselines(listOf(CHAT_PERSONAL)),
                mapOf(CHAT_PERSONAL to listOf(reply)),
                2345,
            ) {
                model.uiState.value.thread?.id
            }
            service.failOffline()
            model.open(thread())
            assertSame(initial.transcript, model.uiState.value.transcript)
            val failed = model.awaitPhase(HistoryPhase.Failed)
            assertEquals(reply.id, failed.transcript!!.messages.last().id)
            assertEquals(HistoryCursor(reply.id, reply.seqId), service.requested.last())
            assertEquals(ChatListSource.Cache, failed.source)
            assertNull(failed.confirmation)
            assertEquals(0, service.markCount)
        }
    }

    @Test
    fun openingDuringAWarmCommitShowsTheNewTailAfterAFailedRefresh() = runTest {
        openDuringAppend(offline = true)
    }

    @Test
    fun aResponseToAnOlderCursorCannotDropAnInterveningWarmCommit() = runTest {
        openDuringAppend(offline = false)
    }

    private suspend fun TestScope.openDuringAppend(offline: Boolean) {
        val initial = checkpoint()
        val reply = row(id = "new-reply", seq = 38)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val requested = CompletableDeferred<HistoryCursor>()
        val respond = CompletableDeferred<Unit>()
        val later = row(id = "later-reply", seq = 39)
        val service =
            Service().apply {
                rowsRead = { _, cursor ->
                    requested.complete(cursor)
                    respond.await()
                    if (offline) throw IOException("offline")
                    HistoryPage(listOf(later), HistoryCursor(later.id, later.seqId), false)
                }
            }
        withHistorySession(service = service) { lease, _, model ->
            lease.saveHistory(initial, 1234)
            val writer = async {
                lease.appendWarmedHistories(
                    lease.historyBaselines(listOf(CHAT_PERSONAL)),
                    mapOf(CHAT_PERSONAL to listOf(reply)),
                    2345,
                ) {
                    val selected = model.uiState.value.thread?.id
                    entered.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    selected
                }
            }
            try {
                entered.await()
                model.open(thread())
                assertEquals(initial.cursor, requested.await())
                assertEquals(
                    initial.cursor.eventId,
                    model.uiState.value.transcript!!.messages.last().id,
                )
                release.countDown()
                writer.await()
                val cached =
                    model.uiState.first { it.cachedConfirmation?.cursor?.seqId == reply.seqId }
                assertEquals(HistoryPhase.Loading, cached.phase)
                assertEquals(reply.id, cached.transcript!!.messages.last().id)
                respond.complete(Unit)
                if (offline) {
                    val failed = model.awaitPhase(HistoryPhase.Failed)
                    assertSame(cached.transcript, failed.transcript)
                    assertEquals(ChatListSource.Cache, failed.source)
                    assertNull(failed.confirmation)
                } else {
                    val ready = model.awaitPhase(HistoryPhase.Ready)
                    assertEquals(
                        listOf(initial.cursor.eventId, reply.id, later.id),
                        ready.transcript!!.messages.map { it.id },
                    )
                    assertEquals(later.seqId, ready.confirmation?.cursor?.seqId)
                }
                assertEquals(0, service.markCount)
            } finally {
                release.countDown()
                respond.complete(Unit)
            }
        }
    }

    @Test
    fun aLateWarmCommitRestoresAnEmptyScreenAfterAnOfflineRead() = runTest {
        openDuringSnapshot(IOException("offline"), HistoryPhase.Failed)
    }

    @Test
    fun aFreshWarmCommitAfterADeniedChatsOfflineRetryEndsLoading() = runTest {
        openDuringSnapshot(IOException("offline"), HistoryPhase.Missing, previouslyDenied = true)
    }

    @Test
    fun aLateWarmCommitCannotRevealHistoryAfterAccessLoss() = runTest {
        openDuringSnapshot(ApiFailure.Http(403, null, null, null), HistoryPhase.Missing)
    }

    private suspend fun TestScope.openDuringSnapshot(
        error: Exception,
        phase: HistoryPhase,
        previouslyDenied: Boolean = false,
    ) = withHistorySession { lease, service, model ->
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val snapshot = checkpoint().copy(replaced = true)
        try {
            if (previouslyDenied) {
                model.open(thread())
                model.awaitPhase(HistoryPhase.Ready)
                model.denyWarmRead(lease.warmBaselineFor(CHAT_PERSONAL))
                model.open(thread(CHAT_IN_PROJECT))
                model.awaitPhase(HistoryPhase.Ready)
            }
            service.rowsRead = { _, _ -> throw error }
            val writer = async {
                lease.saveWarmedHistory(snapshot, 2345, lease.warmBaselineFor(CHAT_PERSONAL)) {
                    val selected = model.uiState.value.thread?.id
                    entered.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    selected
                }
            }
            entered.await()
            model.open(thread())
            assertNull(
                model.uiState
                    .first { it.phase == phase && (!previouslyDenied || it.readRound == null) }
                    .transcript,
            )
            release.countDown()
            writer.await()
            if (error is ApiFailure.Http) {
                assertNull(lease.loadHistory(CHAT_PERSONAL))
                assertEquals(HistoryPhase.Missing, model.uiState.value.phase)
                assertNull(model.uiState.value.transcript)
                assertNull(model.uiState.value.cachedConfirmation)
            } else {
                val restored = model.uiState.first { it.transcript != null }
                assertEquals(HistoryPhase.Failed, restored.phase)
                assertEquals(snapshot.cursor, restored.cachedConfirmation?.cursor)
                assertEquals(ChatListSource.Cache, restored.source)
                assertFalse(restored.initialReadFailed)
                assertNull(restored.readRound)
            }
            assertNull(model.uiState.value.confirmation)
            assertEquals(0, service.markCount)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun exactNetworkCommitPublishesWithoutAnotherScopeRead() = runTest {
        val driver = HistoryDriver()
        withHistorySession(driver = driver) { _, _, model ->
            model.open(thread())
            val published = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(checkpoint().cursor, published.confirmation?.cursor)
            // One scope check inside the write. The cold open has no database yet.
            assertEquals(1, driver.scopeQueries.get())
            assertEquals(ReadWork(0, 0), driver.reads())
        }
    }

    @Test
    fun openingADeniedChatDuringWarmingEvictionCannotRedisplayItsCachedHistory() = runTest {
        val driver = HistoryDriver()
        withHistorySession(driver = driver) { lease, service, model ->
            val denied = history(CHAT_PERSONAL, 1..2)
            lease.saveHistory(denied, 1234)
            val other = checkpoint(CHAT_IN_PROJECT)
            lease.saveHistory(other, 1234)
            val baselines = lease.historyBaselines(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT))
            val deleting = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            driver.beforeDelete = {
                deleting.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
            }
            val requested = CompletableDeferred<HistoryCursor>()
            val resume = CompletableDeferred<Unit>()
            try {
                val eviction = async { model.denyWarmRead(baselines.getValue(CHAT_PERSONAL)) }
                deleting.await()
                val fresh = checkpoint()
                service.rowsRead = { _, cursor ->
                    requested.complete(cursor)
                    resume.await()
                    HistoryPage(
                        if (cursor == HistoryCursor()) fresh.rows else emptyList(),
                        fresh.cursor,
                        false,
                    )
                }
                model.open(thread())
                val cursor = requested.await()
                assertNull(model.uiState.value.transcript)
                assertEquals(HistoryCursor(), cursor)
                assertEquals(other, lease.loadHistory(CHAT_IN_PROJECT)?.checkpoint)
                // A second denial must take effect even while waiting for the first writer.
                val queued =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        model.denyWarmRead(baselines.getValue(CHAT_IN_PROJECT))
                    }
                assertNull(lease.loadHistory(CHAT_IN_PROJECT))
                release.countDown()
                eviction.await()
                queued.await()
                resume.complete(Unit)
                val restored = model.awaitPhase(HistoryPhase.Ready)
                assertEquals(fresh.cursor, restored.confirmation?.cursor)
                assertEquals(fresh, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
            } finally {
                release.countDown()
                resume.complete(Unit)
            }
        }
    }

    @Test
    fun queuedWarmDenialSurvivesOpeningAndRetryingTheChatOffline() = runTest {
        checkQueuedDenial(stopWarming = false)
    }

    @Test
    fun queuedWarmDenialSurvivesStoppingTheWarmer() = runTest {
        checkQueuedDenial(stopWarming = true)
    }

    private suspend fun TestScope.checkQueuedDenial(stopWarming: Boolean) {
        val driver = HistoryDriver()
        val service = Service()
        val read = service.rowsRead
        service.failOffline()
        withHistorySession(driver = driver, service = service) { lease, _, model ->
            val denied = checkpoint()
            lease.saveHistory(denied, 1234)
            lease.saveReadingAnchor(CHAT_PERSONAL, ConversationAnchor(denied.rows.single().id, 28f))
            val baseline = lease.warmBaselineFor(CHAT_PERSONAL)
            val deleted = CompletableDeferred<Unit>()
            driver.beforeDelete = { deleted.complete(Unit) }
            val writing = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val writer = async {
                lease.saveWarmedHistory(
                    checkpoint(CHAT_IN_PROJECT),
                    1234,
                    lease.warmBaselineFor(CHAT_IN_PROJECT),
                ) {
                    writing.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    null
                }
            }
            try {
                writing.await()
                val eviction =
                    async(start = CoroutineStart.UNDISPATCHED) { model.denyWarmRead(baseline) }
                if (stopWarming) eviction.cancelAndJoin()
                model.open(thread())
                assertNull(model.awaitPhase(HistoryPhase.Failed).transcript)
                assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
                release.countDown()
                writer.await()
                if (!stopWarming) eviction.await()

                model.refresh()
                assertNull(model.awaitPhase(HistoryPhase.Failed).transcript)
                assertEquals(listOf(HistoryCursor(), HistoryCursor()), service.requested)
                assertNull(lease.loadHistory(CHAT_PERSONAL))

                // The same cursor can become authorized again. Its commit must outlive the delete.
                service.rowsRead = read
                model.refresh()
                model.awaitPhase(HistoryPhase.Ready)
                assertTrue(deleted.isCompleted)
                val stored = checkNotNull(lease.loadHistory(CHAT_PERSONAL)).checkpoint
                assertEquals(denied.cursor, stored.cursor)
                assertEquals(read(CHAT_PERSONAL, HistoryCursor()).rows, stored.rows)
                assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun warmDenialStillClearsTheSameHistoryAfterAForegroundReadFailure() = runTest {
        val driver = HistoryDriver()
        val service = Service().apply { failOffline() }
        withHistorySession(driver = driver, service = service) { lease, _, model ->
            val denied = checkpoint()
            lease.saveHistory(denied, 1234)
            lease.saveReadingAnchor(CHAT_PERSONAL, ConversationAnchor(denied.rows.single().id, 28f))
            val baseline = lease.warmBaselineFor(CHAT_PERSONAL)
            driver.failRead.set(true)
            model.open(thread())
            assertNull(model.awaitPhase(HistoryPhase.Failed).transcript)
            assertFalse(driver.failRead.get())
            model.open(thread(CHAT_IN_PROJECT))
            model.denyWarmRead(baseline)

            model.open(thread())
            assertNull(model.awaitPhase(HistoryPhase.Failed).transcript)
            assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
            assertNull(lease.loadHistory(CHAT_PERSONAL))
        }
    }

    @Test
    fun aLateWarmBatchCannotRestoreDeniedHistoryFromAnEmptyBaseline() = runTest {
        val service = Service().apply { failOffline() }
        withHistorySession(service = service) { lease, _, model ->
            val before = lease.historyBaselines(listOf(CHAT_PERSONAL, CHAT_IN_PROJECT))
            val denied = lease.historyBaselines(listOf(CHAT_PERSONAL))
            model.denyWarmRead(denied.getValue(CHAT_PERSONAL))
            val other = checkpoint(CHAT_IN_PROJECT)
            lease.appendWarmedHistories(
                before,
                mapOf(CHAT_PERSONAL to checkpoint().rows, CHAT_IN_PROJECT to other.rows),
                1234,
            ) {
                null
            }
            model.open(thread())
            assertNull(model.awaitPhase(HistoryPhase.Failed).transcript)
            assertEquals(other, lease.loadHistory(CHAT_IN_PROJECT)?.checkpoint)
        }
    }

    @Test
    fun oldWarmDenialCannotDiscardANetworkReadThatFailedToPersist() = runTest {
        val driver = HistoryDriver()
        val newer = row(id = "newer-event", seq = 38)
        val service =
            Service().apply {
                rowsRead = { _, _ ->
                    HistoryPage(listOf(newer), HistoryCursor(newer.id, newer.seqId), false)
                }
            }
        withHistorySession(driver = driver, service = service) { lease, _, model ->
            val original = checkpoint()
            lease.saveHistory(original, 1234)
            val baseline = lease.warmBaselineFor(CHAT_PERSONAL)
            driver.insertFailure.set(IOException("write failed"))
            model.open(thread())
            val fresh = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(newer.seqId, fresh.confirmation?.cursor?.seqId)
            assertNull(driver.insertFailure.get())
            service.failOffline()
            model.open(thread(CHAT_IN_PROJECT))
            model.denyWarmRead(baseline)
            driver.resetCounts()
            model.open(thread())
            assertSame(fresh.transcript, model.awaitPhase(HistoryPhase.Failed).transcript)
            assertEquals(fresh.confirmation?.cursor, service.requested.last())
            assertEquals(ReadWork(0, 0), driver.reads())
            service.rowsRead = { _, cursor -> HistoryPage(emptyList(), cursor, false) }
            model.refresh()
            model.awaitPhase(HistoryPhase.Ready)
            assertEquals(
                fresh.confirmation?.cursor,
                lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor,
            )
        }
    }

    @Test
    fun staleWarmDenialPreservesAReconfirmedHistoryAtTheSameCursor() = runTest {
        withHistorySession(wallMillis = { 1234 }) { lease, _, model ->
            val original = checkpoint()
            lease.saveHistory(original, 1234)
            val baseline = lease.warmBaselineFor(CHAT_PERSONAL)
            val anchor = ConversationAnchor(original.rows.single().id, 28f)
            model.open(thread())
            val fresh = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(original.cursor, fresh.confirmation?.cursor)
            model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
            model.open(thread(CHAT_IN_PROJECT))
            model.denyWarmRead(baseline)
            assertEquals(anchor, model.restoreReadingAnchor(CHAT_PERSONAL))
            assertEquals(original, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
            model.open(thread())
            assertSame(fresh.transcript, model.uiState.value.transcript)
        }
    }

    @Test
    fun anOlderWarmingCommitCannotDismissADenialFromANewerRequest() = runTest {
        withHistorySession { lease, _, model ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            try {
                val original = checkpoint()
                lease.saveHistory(original, 1234)
                val earlier = lease.warmBaselineFor(CHAT_PERSONAL)
                val writer = async {
                    lease.saveWarmedHistory(original.copy(replaced = true), 2345, earlier) {
                        entered.complete(Unit)
                        check(release.await(5, TimeUnit.SECONDS))
                        null
                    }
                }
                entered.await()
                val later = lease.warmBaselineFor(CHAT_PERSONAL)
                release.countDown()
                writer.await()
                assertEquals(2345L, lease.loadHistory(CHAT_PERSONAL)?.confirmedAt)
                model.denyWarmRead(later)
                assertNull(lease.loadHistory(CHAT_PERSONAL))
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun aNewSnapshotCanAdvancePastTheRefreshThatSupersededItsBatch() = runTest {
        val lease = cache().open(identity) { true }
        lease.saveHistory(history(CHAT_PERSONAL, 37..37), 100)
        val batch = lease.warmBaselineFor(CHAT_PERSONAL)
        lease.saveHistory(history(CHAT_PERSONAL, 37..38), 200)
        val snapshot = lease.beginRecoveryRequest(batch, startsSnapshot = true)
        val page = lease.beginRecoveryRequest(snapshot, startsSnapshot = false)
        val latest = history(CHAT_PERSONAL, 36..39)
        lease.saveWarmedHistory(latest.copy(replaced = true), 300, page) { null }
        assertEquals(latest, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun aNewerCatchUpWithNoChangesProtectsThePositionFromAnOlderDenial() = runTest {
        withHistorySession { lease, _, model ->
            val original = checkpoint()
            val anchor = ConversationAnchor(original.rows.single().id, 28f)
            lease.saveHistory(original, 1234)
            lease.saveReadingAnchor(CHAT_PERSONAL, anchor)
            val earlier = lease.warmBaselineFor(CHAT_PERSONAL)
            val later = lease.historyBaselines(listOf(CHAT_PERSONAL))
            lease.appendWarmedHistories(later, mapOf(CHAT_PERSONAL to emptyList()), 2345) { null }
            model.denyWarmRead(earlier)
            assertEquals(anchor, model.restoreReadingAnchor(CHAT_PERSONAL))
            assertEquals(original, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun aFailedPositionRewriteCannotRestoreADeletedChatsPositionAfterReopening() = runTest {
        val directory = temporary.newFolder()
        val store = cache(directory)
        val lease = store.open(identity) { true }
        val position = ConversationAnchor("old", 15f)
        lease.saveHistory(checkpoint(), 1234)
        lease.saveReadingAnchor(CHAT_PERSONAL, position)
        lease.saveReadingAnchor(CHAT_IN_PROJECT, position)
        val staging = directory.resolve("reading-${identity.workspaceStorageKey()}.json.new")
        assertTrue(staging.mkdir())
        lease.deleteHistory(CHAT_PERSONAL)
        store.close()
        assertTrue(staging.delete())

        val reopened = cache(directory)
        val next = reopened.open(identity) { true }
        assertNull(next.loadReadingAnchor(CHAT_PERSONAL))
        assertEquals(position, next.loadReadingAnchor(CHAT_IN_PROJECT))
        next.saveHistory(checkpoint(), 2345)
        reopened.close()

        val restored = cache(directory).open(identity) { true }
        assertNull(restored.loadReadingAnchor(CHAT_PERSONAL))
        assertEquals(position, restored.loadReadingAnchor(CHAT_IN_PROJECT))
        assertEquals(checkpoint(), restored.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun failedWarmDeletionCannotRestoreDeniedRowsBeforeFreshAccess() = runTest {
        val driver = HistoryDriver()
        val directory = temporary.newFolder()
        val store = cache(driver, directory)
        val service = Service()
        val read = service.rowsRead
        val request = CompletableDeferred<HistoryCursor>()
        val resume = CompletableDeferred<Unit>()
        try {
            withHistorySession(store = store, service = service) { lease, _, model ->
                val denied = history(CHAT_PERSONAL, 1..2)
                lease.saveHistory(denied, 1234)
                val anchor = ConversationAnchor(denied.rows.last().id, 28f)
                lease.saveReadingAnchor(CHAT_PERSONAL, anchor)
                try {
                    assertEquals(anchor, model.restoreReadingAnchor(CHAT_PERSONAL))
                    driver.beforeDelete = {
                        throw SQLException("Error code: 13, message: database is full")
                    }
                    val baseline = lease.warmBaselineFor(CHAT_PERSONAL)
                    assertTrue(
                        runCatching { model.denyWarmRead(baseline) }.exceptionOrNull()
                            is SQLException,
                    )
                    driver.beforeDelete = {}
                    assertNull(lease.loadHistory(CHAT_PERSONAL))
                    service.rowsRead = { id, cursor ->
                        request.complete(cursor)
                        resume.await()
                        read(id, cursor)
                    }
                    model.open(thread())
                    val cursor = request.await()
                    assertNull(model.uiState.value.transcript)
                    assertEquals(HistoryCursor(), cursor)
                    resume.complete(Unit)
                    val fresh = model.awaitPhase(HistoryPhase.Ready)
                    assertEquals(checkpoint().cursor, fresh.confirmation?.cursor)
                    assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
                    assertEquals(
                        read(CHAT_PERSONAL, HistoryCursor()).rows,
                        lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.rows,
                    )
                    // Lose access again and restart with the failed transaction still on disk.
                    model.open(thread(CHAT_IN_PROJECT))
                    driver.beforeDelete = { throw SQLException("delete rolled back") }
                    val current = lease.warmBaselineFor(CHAT_PERSONAL)
                    assertTrue(
                        runCatching { model.denyWarmRead(current) }.exceptionOrNull()
                            is SQLException,
                    )
                } finally {
                    resume.complete(Unit)
                }
            }
        } finally {
            store.close()
        }
        val reopened = cache(directory)
        try {
            withHistorySession(store = reopened, service = service) { next, _, offline ->
                service.failOffline()
                offline.open(thread())
                assertNull(offline.awaitPhase(HistoryPhase.Failed).transcript)
                assertNull(next.warmBaselineFor(CHAT_PERSONAL).cursor)
                service.rowsRead = read
                offline.refresh()
                offline.awaitPhase(HistoryPhase.Ready)
            }
        } finally {
            reopened.close()
        }
        val restored = cache(directory).open(identity) { true }
        assertEquals(checkpoint().cursor, restored.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor)
    }

    @Test
    fun rebuildingTheDatabaseCannotOverrideADenialOfARetainedConversation() = runTest {
        val driver = HistoryDriver()
        withHistorySession(driver = driver) { lease, service, model ->
            model.open(thread())
            model.awaitPhase(HistoryPhase.Ready)
            model.open(thread(CHAT_IN_PROJECT))
            model.awaitPhase(HistoryPhase.Ready)
            val baseline = lease.warmBaselineFor(CHAT_PERSONAL)
            driver.beforePayload = {
                throw SQLException("Error code: 11, message: corrupt database")
            }
            assertNull(lease.loadHistory(CHAT_IN_PROJECT))
            driver.beforePayload = {}
            model.denyWarmRead(baseline)

            service.failOffline()
            model.open(thread())
            assertNull(model.awaitPhase(HistoryPhase.Failed).transcript)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class HistoryCacheRevisionTest : HistoryCacheTestFixture() {
    @Test
    fun aLaterWarmBatchKeepsRepliesBeyondAnOverlappingCommit() = runTest {
        reopenAfterOverlappingWarmWrites(rebuild = false)
    }

    @Test
    fun aLaterWarmSnapshotCanRebuildBeyondAnOverlappingCommit() = runTest {
        reopenAfterOverlappingWarmWrites(rebuild = true)
    }

    private suspend fun TestScope.reopenAfterOverlappingWarmWrites(rebuild: Boolean) {
        val root = temporary.newFolder()
        val store = cache(root)
        val lease = store.open(identity) { true }
        val original = history(CHAT_PERSONAL, 37..37)
        val latest = history(CHAT_PERSONAL, (if (rebuild) 36 else 37)..39)
        lease.saveHistory(original, 100)

        // A push is committing 38 when the foreground warmer reads the previous WAL snapshot.
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val ids = listOf(CHAT_PERSONAL)
        val push = async {
            lease.appendWarmedHistories(
                lease.historyBaselines(ids),
                mapOf(CHAT_PERSONAL to history(CHAT_PERSONAL, 38..38).rows),
                200,
            ) {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                null
            }
        }
        val foreground =
            try {
                entered.await()
                lease.historyBaselines(ids)
            } finally {
                release.countDown()
            }
        push.await()
        val baseline = foreground.getValue(CHAT_PERSONAL)
        assertEquals(original.cursor, baseline.cursor)
        assertEquals(38L, lease.loadHistory(CHAT_PERSONAL)?.checkpoint?.cursor?.seqId)
        if (rebuild) {
            lease.saveWarmedHistory(latest.copy(replaced = true), 300, baseline) { null }
        } else {
            lease.appendWarmedHistories(
                foreground,
                mapOf(CHAT_PERSONAL to latest.rows.drop(1)),
                300,
            ) {
                null
            }
        }
        store.close()

        val service = Service().apply { failOffline() }
        withHistorySession(store = cache(root), service = service) { _, _, model ->
            model.open(thread())
            val failed = model.awaitPhase(HistoryPhase.Failed)
            assertEquals(latest.rows.map { it.id }, failed.transcript!!.messages.map { it.id })
            assertEquals(latest.cursor, service.requested.single())
            assertNull(failed.confirmation)
        }
    }

    @Test
    fun aFreshPageConfirmsAccessWithoutReplacingANewerPrefixAtTheSameCursor() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val lease = store.open(identity) { true }
        val initial = history(CHAT_PERSONAL, 37..37)
        val restored = history(CHAT_PERSONAL, 36..37)
        lease.saveHistory(initial, 100)
        val snapshot =
            lease.beginRecoveryRequest(lease.warmBaselineFor(CHAT_PERSONAL), startsSnapshot = true)
        lease.saveHistory(restored.copy(replaced = true), 200)
        val earlier = lease.warmBaselineFor(CHAT_PERSONAL)
        val page = lease.beginRecoveryRequest(snapshot, startsSnapshot = false)
        lease.saveWarmedHistory(initial.copy(replaced = true), 300, page) { null }
        lease.deleteHistory(CHAT_PERSONAL, earlier.request)
        store.close()

        val reopened = cache(root).open(identity) { true }
        assertEquals(restored, reopened.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun overlappingWarmWritesCannotJoinDifferentEventsAtTheSameSequence() = runTest {
        val lease = cache().open(identity) { true }
        val ids = listOf(CHAT_PERSONAL)
        val earlier = lease.historyBaselines(ids)
        val later = lease.historyBaselines(ids)
        val stored = history(CHAT_PERSONAL, 37..38)
        lease.appendWarmedHistories(earlier, mapOf(CHAT_PERSONAL to stored.rows), 100) { null }
        val conflicting = listOf(stored.rows.first(), row("different", 38), row("reply", 39))
        lease.appendWarmedHistories(later, mapOf(CHAT_PERSONAL to conflicting), 200) { null }
        assertEquals(stored, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun aColdWarmBatchCanContinueFromANewlySavedEmptySnapshot() = runTest {
        val lease = cache().open(identity) { true }
        val earlier = lease.warmBaselineFor(CHAT_PERSONAL)
        val later = lease.historyBaselines(listOf(CHAT_PERSONAL))
        val empty = HistoryCheckpoint(CHAT_PERSONAL, emptyList(), HistoryCursor(), replaced = true)
        lease.saveWarmedHistory(empty, 100, earlier) { null }
        val first = checkpoint()
        lease.appendWarmedHistories(later, mapOf(CHAT_PERSONAL to first.rows), 200) { null }
        assertEquals(first, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun aWarmCommitCanAdvancePastANetworkResultThatFailedToPersist() = runTest {
        reopenAfterFailedAppend(warmed = 37..40, expected = 37..40)
    }

    @Test
    fun aWarmCommitCanRebuildThePrefixOfAnUnsavedAppendAtTheSameCursor() = runTest {
        reopenAfterFailedAppend(warmed = 36..39, expected = 36..39)
    }

    @Test
    fun aPartialWarmCommitCannotRollBackAnUnsavedAppend() = runTest {
        reopenAfterFailedAppend(warmed = 37..38, expected = 37..39)
    }

    private suspend fun TestScope.reopenAfterFailedAppend(warmed: IntRange, expected: IntRange) {
        val driver = HistoryDriver()
        val initial = history(CHAT_PERSONAL, 37..37)
        val unsaved = history(CHAT_PERSONAL, 37..39)
        val background = history(CHAT_PERSONAL, warmed)
        val latest = history(CHAT_PERSONAL, expected)
        withHistorySession(driver = driver) { lease, service, model ->
            lease.saveHistory(initial, 100)
            service.rowsRead = { _, _ -> HistoryPage(unsaved.rows.drop(1), unsaved.cursor, false) }
            driver.insertFailure.set(IOException("write failed"))
            model.open(thread())
            val ready = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(unsaved.cursor, ready.confirmation?.cursor)
            assertEquals(initial, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)

            service.failOffline()
            model.open(thread(CHAT_IN_PROJECT))
            model.awaitPhase(HistoryPhase.Failed)
            val selected = { model.uiState.value.thread?.id }
            if (warmed.first < initial.cursor.seqId) {
                lease.saveWarmedHistory(
                    background.copy(replaced = true),
                    200,
                    lease.warmBaselineFor(CHAT_PERSONAL),
                    selected,
                )
            } else {
                lease.appendWarmedHistories(
                    lease.historyBaselines(listOf(CHAT_PERSONAL)),
                    mapOf(CHAT_PERSONAL to background.rows.drop(1)),
                    200,
                    selected,
                )
            }
            assertEquals(background, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
            driver.resetCounts()
            model.open(thread())
            assertSame(ready.transcript, model.uiState.value.transcript)
            val reopened = model.awaitPhase(HistoryPhase.Failed)
            assertEquals(latest.rows.map { it.id }, reopened.transcript!!.messages.map { it.id })
            assertEquals(latest.cursor, service.requested.last())
            assertNull(reopened.confirmation)
            if (warmed != expected) assertEquals(ReadWork(0, 0), driver.reads())

            driver.resetCounts()
            service.rowsRead = { _, from -> HistoryPage(emptyList(), from, false) }
            model.refresh()
            val refreshed = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(latest.cursor, refreshed.confirmation?.cursor)
            if (warmed == expected) assertEquals(ReadWork(0, 0), driver.reads())
            assertEquals(latest, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }

    @Test
    fun anOldDiskPrefixCannotReplaceAnUnsavedSnapshotAtTheSameCursor() = runTest {
        val driver = HistoryDriver()
        withHistorySession(driver = driver) { lease, service, model ->
            val initial = checkpoint()
            lease.saveHistory(initial, 100)
            val rebuilt = listOf(row(id = "archived", seq = 36)) + initial.rows
            var expired = true
            service.rowsRead = { _, cursor ->
                if (expired) {
                    expired = false
                    throw ApiFailure.Http(410, null, null, null)
                }
                HistoryPage(if (cursor.seqId == 0L) rebuilt else emptyList(), initial.cursor, false)
            }
            driver.insertFailure.set(IOException("write failed"))
            model.open(thread())
            val fresh = model.awaitPhase(HistoryPhase.Ready)
            assertEquals(rebuilt.map { it.id }, fresh.transcript!!.messages.map { it.id })
            assertEquals(initial, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
            service.failOffline()
            model.open(thread(CHAT_IN_PROJECT))
            model.awaitPhase(HistoryPhase.Failed)
            model.open(thread())
            assertSame(fresh.transcript, model.awaitPhase(HistoryPhase.Failed).transcript)
        }
    }

    @Test
    fun readingAnOlderSnapshotDuringReplacementCannotCertifyTheOldPrefix() = runTest {
        val driver = HistoryDriver()
        val lease = cache(driver).open(identity) { true }
        val original = history(CHAT_PERSONAL, 2..2)
        lease.saveHistory(original, 1234)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        driver.beforePayload = {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
        }
        val reader = async { checkNotNull(lease.loadHistory(CHAT_PERSONAL)) }
        val replacement = history(CHAT_PERSONAL, 1..2)
        try {
            entered.await()
            lease.saveHistory(replacement.copy(replaced = true), 2345)
        } finally {
            release.countDown()
        }
        val stale = reader.await()
        assertEquals(original, stale.checkpoint)
        assertNull(lease.saveHistory(original, 3456, stale))
        assertEquals(replacement, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun lateReadFailureCannotMakeARepairedHistoryAcceptAnOlderCursor() = runTest {
        val driver = HistoryDriver()
        val lease = cache(driver).open(identity) { true }
        val original = history(CHAT_PERSONAL, 2..2)
        lease.saveHistory(original, 1234)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        driver.beforePayload = {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            throw IOException("Unreadable old snapshot")
        }
        val reader = async { runCatching { lease.loadHistory(CHAT_PERSONAL) } }
        val replacement = history(CHAT_PERSONAL, 1..3)
        try {
            entered.await()
            lease.saveHistory(replacement.copy(replaced = true), 2345)
        } finally {
            release.countDown()
        }
        assertTrue(reader.await().exceptionOrNull() is IOException)
        driver.beforePayload = {}
        assertNull(lease.saveHistory(original, 3456))
        assertEquals(replacement, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun corruptReadersDrainAndRecoverTheSameDatabaseOnce() = runTest {
        val driver = HistoryDriver()
        val lease = cache(driver).open(identity) { true }
        val data = history(CHAT_PERSONAL, 1..2)
        lease.saveHistory(data, 1234)
        val bothReading = CountDownLatch(2)
        driver.beforePayload = {
            bothReading.countDown()
            check(bothReading.await(5, TimeUnit.SECONDS))
            throw SQLException("Error code: 11, message: corrupt database")
        }
        val epoch = lease.databaseEpoch
        val readers = List(2) { async { lease.loadHistory(CHAT_PERSONAL) } }
        readers.forEach { assertNull(it.await()) }
        assertEquals(epoch + 1, lease.databaseEpoch)
        driver.beforePayload = {}
        lease.saveHistory(data, 2345)
        assertEquals(data, lease.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun closeDrainsAnAdmittedReaderBeforeReopening() = runTest {
        val driver = HistoryDriver()
        val store = cache(driver)
        val lease = store.open(identity) { true }
        val data = history(CHAT_PERSONAL, 1..2)
        lease.saveHistory(data, 1234)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        driver.beforePayload = {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
        }
        val reader = async { runCatching { lease.loadHistory(CHAT_PERSONAL) } }
        entered.await()
        withContext(Dispatchers.IO) {
            val closing = async(start = CoroutineStart.UNDISPATCHED) { store.close() }
            try {
                assertTrue(lease.retired)
                assertFalse(closing.isCompleted)
            } finally {
                release.countDown()
            }
            closing.await()
        }
        assertTrue(reader.await().exceptionOrNull() is CancellationException)
        assertEquals(data, store.open(identity) { true }.loadHistory(CHAT_PERSONAL)?.checkpoint)
    }

    @Test
    fun anotherChatsReplacementPreservesReuseBeforeSaveAndAfterCommit() = runTest {
        val replacement = history(CHAT_IN_PROJECT, 1..2).copy(replaced = true)
        assertUnrelatedMutationPreservesReuse("replacement") { lease ->
            lease.saveWarmedHistory(replacement, 2345, lease.warmBaselineFor(CHAT_IN_PROJECT)) {
                CHAT_PERSONAL
            }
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
        withDriverLease { driver, lease ->
            val selected = history(CHAT_PERSONAL, 1..257)
            val selectedReceipt = checkNotNull(lease.saveHistory(selected, 1234))
            val original = history(CHAT_IN_PROJECT, 2..2)
            val oldReceipt = checkNotNull(lease.saveHistory(original, 1234))
            driver.failRead.set(true)
            assertTrue(runCatching { lease.loadHistory(CHAT_IN_PROJECT) }.isFailure)
            assertFalse(driver.failRead.get())
            val repaired = history(CHAT_IN_PROJECT, 1..2)
            val baselines = lease.historyBaselines(listOf(CHAT_IN_PROJECT))
            assertNull(baselines.getValue(CHAT_IN_PROJECT).cursor)
            lease.appendWarmedHistories(baselines, mapOf(CHAT_IN_PROJECT to repaired.rows), 2345) {
                CHAT_PERSONAL
            }

            driver.resetCounts()
            val selectedRead = checkNotNull(lease.saveHistory(selected, 3456, selectedReceipt))
            val selectedReads = driver.reads()
            driver.resetCounts()
            assertNull(lease.saveHistory(original, 3456, oldReceipt))
            val repairedRead = checkNotNull(lease.loadHistory(CHAT_IN_PROJECT))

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
        withDriverLease { driver, lease ->
            val original = history(CHAT_PERSONAL, 2..2)
            val oldReceipt = checkNotNull(lease.saveHistory(original, 1234))
            lease.deleteHistory(CHAT_PERSONAL)
            val recreated = history(CHAT_PERSONAL, 1..2)
            lease.saveHistory(recreated, 2345)

            driver.resetCounts()
            assertNull(lease.saveHistory(original, 3456, oldReceipt))
            val readback = checkNotNull(lease.loadHistory(CHAT_PERSONAL))

            assertEquals(original.cursor, recreated.cursor)
            assertEquals(recreated.rows, readback.checkpoint.rows)
            assertEquals(ReadWork(1, 2), driver.reads())
        }
    }

    @Test
    fun failedReplacementRollsBackAndPreservesTheCommittedReceipt() = runTest {
        withDriverLease { driver, lease ->
            val original = history(CHAT_PERSONAL, 2..2)
            val receipt = checkNotNull(lease.saveHistory(original, 1234))
            driver.insertFailure.set(SQLException("Error code: 13, message: database is full"))
            val failure = runCatching {
                lease.saveHistory(history(CHAT_PERSONAL, 1..2).copy(replaced = true), 2345)
            }
            assertTrue(failure.isFailure)
            assertNull(driver.insertFailure.get())

            val stored = checkNotNull(lease.loadHistory(CHAT_PERSONAL))
            driver.resetCounts()
            val reused = checkNotNull(lease.saveHistory(original, 1234, receipt))
            val reuseReads = driver.reads()

            assertEquals(original.rows, reused.checkpoint.rows)
            assertEquals(original.rows, stored.checkpoint.rows)
            assertEquals(1234L, stored.confirmedAt)
            assertEquals(ReadWork(0, 0), reuseReads)
        }
    }

    @Test
    fun corruptWriteRetriesAndInvalidatesEarlierReceiptsAtTheSameCursor() = runTest {
        withDriverLease { driver, lease ->
            val original = history(CHAT_PERSONAL, 2..2)
            val receipt = checkNotNull(lease.saveHistory(original, 1234))
            val rebuilt = history(CHAT_PERSONAL, 1..2).copy(replaced = true)
            // SQLITE_CORRUPT_INDEX uses SQLITE_CORRUPT as its primary result code.
            driver.insertFailure.set(SQLException("Error code: 779, message: malformed index"))

            assertNotNull(lease.saveHistory(rebuilt, 2345))
            assertNull(lease.saveHistory(original, 2345, receipt))
            val readback = checkNotNull(lease.loadHistory(CHAT_PERSONAL))

            assertEquals(original.cursor, readback.checkpoint.cursor)
            assertEquals(rebuilt.rows, readback.checkpoint.rows)
            assertEquals(2345L, readback.confirmedAt)
        }
    }

    @Test
    fun aNewLeaseRequiresDiskRowsForThePreviousLeasesReceipt() = runTest {
        val driver = HistoryDriver()
        val store = cache(driver)
        val original = history(CHAT_PERSONAL, 1..2)
        val receipt =
            store.open(identity) { true }.use { checkNotNull(it.saveHistory(original, 1234)) }
        store
            .open(identity) { true }
            .use { lease ->
                driver.resetCounts()
                assertNull(lease.saveHistory(original, 2345, receipt))
                val readback = checkNotNull(lease.loadHistory(CHAT_PERSONAL))

                assertEquals(original.rows, readback.checkpoint.rows)
                assertEquals(ReadWork(1, 2), driver.reads())
            }
    }

    private suspend fun assertUnrelatedMutationPreservesReuse(
        mutation: String,
        mutate: suspend (ChatCacheStore.Lease) -> Unit,
    ) = withDriverLease { driver, lease ->
        val original = history(CHAT_PERSONAL, 1..256)
        val baseline = checkNotNull(lease.saveHistory(original, 1234))
        lease.saveHistory(history(CHAT_IN_PROJECT, 2..2), 1234)
        mutate(lease)

        val appended = history(CHAT_PERSONAL, 1..257)
        driver.resetCounts()
        val readback = checkNotNull(lease.saveHistory(appended, 3456, baseline))
        val beforeSave = driver.reads()

        val nextCommit = lease.saveHistory(appended, 4567, readback)
        mutate(lease)
        driver.resetCounts()
        val nextReadback = checkNotNull(lease.saveHistory(appended, 4567, nextCommit))
        val afterCommit = driver.reads()
        val measurement = "$mutation, 257 rows: before save=$beforeSave; after commit=$afterCommit"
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class HistoryBaselineTest : HistoryCacheTestFixture() {
    @Test
    fun warmingReadsOnlyScopeMetadataInBoundedBatchesAndKeepsCandidateOrder() = runTest {
        val driver = HistoryDriver()
        val store = cache(driver)
        store
            .open(identity.copy(workspaceId = "other")) { true }
            .use { lease ->
                lease.saveHistory(history("other-only", 1..1), 1234)
            }
        val histories =
            (101 downTo 1).map { history("thread-$it", it..it) }.associateBy { it.threadId }
        val ids = histories.keys.toList()
        store
            .open(identity) { true }
            .use { lease ->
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
                    assertEquals(ReadWork(0, 0), driver.reads())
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
    protected suspend fun TestScope.withHistorySession(
        driver: SQLiteDriver? = null,
        store: ChatCacheStore = if (driver != null) cache(driver) else cache(),
        service: Service = Service(),
        wallMillis: (() -> Long)? = null,
        block: suspend (ChatCacheStore.Lease, Service, ConversationHistoryModel) -> Unit,
    ) {
        val lease = store.open(identity) { true }
        val model =
            if (wallMillis != null) {
                ConversationHistoryModel(
                    service,
                    lease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    wallMillis = wallMillis,
                )
            } else {
                ConversationHistoryModel(service, lease, backgroundScope, { true }, {}, {})
            }
        try {
            block(lease, service, model)
        } finally {
            model.close()
            lease.close()
        }
    }

    protected suspend fun withDriverLease(
        block: suspend (HistoryDriver, ChatCacheStore.Lease) -> Unit,
    ) {
        val driver = HistoryDriver()
        cache(driver).open(identity) { true }.use { lease -> block(driver, lease) }
    }

    protected suspend fun ConversationHistoryModel.awaitPhase(
        phase: HistoryPhase,
    ): ConversationUiState = uiState.first { it.phase == phase }

    protected fun Service.failOffline() {
        rowsRead = { _, _ -> throw IOException("offline") }
    }

    protected fun cache(driver: SQLiteDriver, root: File = temporary.newFolder()): ChatCacheStore =
        ChatCacheStore(root, Dispatchers.IO) { file ->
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

    protected fun history(thread: String, range: IntRange): HistoryCheckpoint {
        val rows = range.map { seq ->
            HistoryEvent.decode(
                historyEventWire(id = "$thread-$seq", seq = seq.toLong(), thread = thread),
            )
        }
        return HistoryCheckpoint(thread, rows, HistoryCursor(rows.last().id, rows.last().seqId))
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
                    val payloadPage =
                        sql.startsWith("SELECT") && sql.contains("FROM history_events ")
                    val historyInsert = sql.startsWith("INSERT") && sql.contains("history_events")
                    return object : SQLiteStatement by statement {
                        private var firstStep = true

                        override fun step(): Boolean {
                            if (firstStep) {
                                firstStep = false
                                if (sql.startsWith("DELETE FROM history_scopes ")) beforeDelete()
                                if (
                                    sql.startsWith("SELECT") && sql.contains("FROM history_scopes ")
                                )
                                    scopeQueries.incrementAndGet()
                                if (payloadPage) {
                                    beforePayload()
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
