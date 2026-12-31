package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import ai.okou.android.chat.HistoryCheckpoint as Checkpoint
import ai.okou.android.chat.HistoryPhase.Failed
import ai.okou.android.chat.HistoryPhase.Missing
import ai.okou.android.chat.HistoryPhase.Ready
import ai.okou.android.chat.TestHistoryService as Service
import android.database.SQLException
import java.io.*
import kotlinx.coroutines.*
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
            lease.save(testHistory(1..2))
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
    fun aNewerCatchUpWithNoChangesProtectsThePositionFromAnOlderDenial() =
        sessionTest { lease, _, model ->
            val original = checkpoint()
            val anchor = lease.saveWithAnchor(original)
            val earlier = lease.baseline()
            lease.appendWarmedHistories(
                lease.historyBaselines(listOf(CHAT_PERSONAL)),
                mapOf(CHAT_PERSONAL to emptyList()),
                2345,
            ) {
                null
            }
            model.denyWarmRead(earlier)
            assertEquals(anchor, model.anchor())
            assertEquals(original, lease.cp())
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
        sessionAndCloseStore(chatCacheStoreWithDriver(dir, driver.sqlite)) { lease, model ->
            val anchor = lease.saveWithAnchor(testHistory(1..2))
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
        sessionAndCloseStore(testChatCacheStore(dir)) { next, offline ->
            svc.failOffline()
            offline.assertOpenFailsEmpty()
            assertNull(next.baseline().cursor)
            svc.rowsRead = read
            offline.refreshPhase()
        }
        testChatCacheStore(dir).useCache { store ->
            openLease(store).use { assertEquals(checkpoint().cursor, it.cp()?.cursor) }
        }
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
            val middle = testHistory(2..129).rows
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
}

internal abstract class HistoryCacheTestFixture : ConversationHistoryTestFixture() {
    protected val noReads = HistoryReads(0, 0)
    protected val emptyCursor = HistoryCursor()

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
        chatCacheStoreWithDriver(temporary.newFolder(), driver.sqlite).useCache { store ->
            withHistoryModel(service, openLease(store)) { model, lease ->
                block(driver, lease, service, model)
            }
        }
    }

    protected fun <T> CoroutineScope.asyncNow(block: suspend CoroutineScope.() -> T) =
        async(start = CoroutineStart.UNDISPATCHED, block = block)

    protected fun HistoryModel.st() = uiState.value

    protected suspend fun HistoryModel.anchor() = restoreReadingAnchor(CHAT_PERSONAL)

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

    protected suspend fun ChatCacheStore.Lease.save(cp: Checkpoint, at: Long = 1234) =
        saveHistory(cp, at)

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

    protected fun HistoryEvent.cursor() = HistoryCursor(id, seqId)

    protected fun ConversationUiState.ids() = transcript!!.messages.map { it.id }

    protected fun anchorOf(cp: Checkpoint) = ConversationAnchor(cp.rows.last().id, 28f)

    protected fun Service.failOffline() {
        rowsRead = { _, _ -> throw IOException("offline") }
    }
}
