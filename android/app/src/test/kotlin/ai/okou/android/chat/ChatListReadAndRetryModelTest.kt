package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListReadAndRetryModelTest : ChatListModelTestFixture() {
    private val read = Indicators(emptyMap(), emptyMap())
    private val newer = "2026-11-13T00:00:01.000Z"
    private val nextTerminalId = "88888888-8888-4888-8888-888888888889"

    private fun tooMany(retryAfter: Long? = null) = ApiFailure.Http(429, null, null, retryAfter)

    private fun offline() = ApiFailure.Network(ConnectException("Offline"))

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun TestScope.assertBoundary(
        ms: Long,
        before: Int,
        after: Int? = null,
        count: () -> Int,
    ) {
        advance(ms - 1)
        assertEquals(before, count())
        advance(1)
        if (after != null) assertEquals(after, count())
    }

    private fun TestScope.perform(model: ChatListModel, action: ChatRowAction) {
        assertTrue(model.performRowAction(CHAT_PERSONAL, action))
        runCurrent()
    }

    private fun assertSingleFailure(model: ChatListModel, action: ChatRowAction) {
        val failure = model.uiState.value.rowActionFailures.single()
        assertEquals(action, failure.action)
        assertFalse(failure.connectionFailed)
    }

    private fun assertWriteIds(
        started: Long,
        expected: List<Long>,
        writes: List<Pair<Long, String>>,
    ) {
        assertEquals(expected, writes.map { it.first - started })
        assertEquals(1, writes.map { it.second }.distinct().size)
    }

    private inner class RetryService(
        var onArchive: (suspend (Boolean, String) -> Unit)? = null,
        var onDelete: (suspend (String) -> Unit)? = null,
        var onMarkRead: (suspend () -> ReadState)? = null,
        var onMarkUnread: (suspend () -> ReadState)? = null,
        private val readIndicators: Boolean = false,
        private val allowThreadDetail: Boolean = false,
        private val allowHistory: Boolean = false,
    ) : Service() {
        val events: MutableList<String> = mutableListOf(chatEventWire())
        var unread: Boolean = true
        var listReads = 0

        override suspend fun chatEvents(since: Long?): ChatEvents {
            listReads++
            return page(events)
        }

        override suspend fun indicators() =
            if (!readIndicators) super.indicators() else if (unread) unreadIndicators() else read

        override suspend fun threadDetail(threadId: String) =
            if (allowThreadDetail) ThreadDetail(if (unread) null else CHAT_DATE)
            else super.threadDetail(threadId)

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            if (allowHistory)
                throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)
            else super.historySnapshot(threadId)

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            if (!allowHistory) return super.historyRows(threadId, cursor)
            val ev =
                HistoryEvent.decode(historyEventWire(thread = threadId, type = "run.completed"))
            return HistoryPage(
                listOf(ev).filter { it.seqId > cursor.seqId },
                HistoryCursor(ev.id, ev.seqId),
                false,
            )
        }

        override suspend fun setArchived(threadId: String, archived: Boolean, eventId: String) {
            val handler = onArchive
            if (handler != null) handler(archived, eventId)
            else super.setArchived(threadId, archived, eventId)
        }

        override suspend fun deleteThread(threadId: String, eventId: String) {
            val handler = onDelete
            if (handler != null) handler(eventId) else super.deleteThread(threadId, eventId)
        }

        override suspend fun markRead(threadId: String, throughEventId: String?) =
            onMarkRead?.invoke() ?: super.markRead(threadId, throughEventId)

        override suspend fun markUnread(threadId: String) =
            onMarkUnread?.invoke() ?: super.markUnread(threadId)
    }

    @Test
    fun archiveAndUndoRetry429WithRetryAfter() = runTest {
        val archiveWrites = mutableListOf<Pair<Long, String>>()
        val undoWrites = mutableListOf<Pair<Long, String>>()
        val source = RetryService()
        source.onArchive = { archived, eventId ->
            if (archived) {
                archiveWrites += testScheduler.currentTime to eventId
                when (archiveWrites.size) {
                    1 -> throw tooMany(2L)
                    2 -> throw tooMany()
                }
                source.events += chatEventWire(eventId, 18, kind = "archived")
            } else {
                undoWrites += testScheduler.currentTime to eventId
                if (undoWrites.size == 1) throw tooMany(1L)
                source.events += chatEventWire(eventId, 19, kind = "unarchived")
            }
        }
        withRefreshedModel(source) { model ->
            val started = testScheduler.currentTime
            perform(model, ChatRowAction.Archive)
            assertTrue(model.uiState.value.threads.single().archived)
            assertEquals(
                ChatRowAction.Archive,
                model.uiState.value.pendingRowActions[CHAT_PERSONAL],
            )
            assertNull(model.uiState.value.rowUndo)
            assertBoundary(2_000, 1, 2) { archiveWrites.size }
            assertFalse(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unarchive))
            assertBoundary(3_000, 2) { archiveWrites.size }
            assertWriteIds(started, listOf(0L, 2_000L, 5_000L), archiveWrites)
            assertEquals(ChatRowAction.Archive, model.uiState.value.rowUndo?.action)

            val undoStarted = testScheduler.currentTime
            assertTrue(model.undoRowAction(checkNotNull(model.uiState.value.rowUndo)))
            runCurrent()
            assertBoundary(1_000, 1) { undoWrites.size }
            assertWriteIds(undoStarted, listOf(0L, 1_000L), undoWrites)
            assertFalse(model.uiState.value.threads.single().archived)
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun exhausted429ArchiveRollsBackImmediatelyWithoutListReadConfirmation() = runTest {
        val writes = mutableListOf<Long>()
        val source =
            RetryService(
                onArchive = { _, _ ->
                    writes += testScheduler.currentTime
                    throw tooMany(1L)
                },
            )
        withRefreshedModel(source) { model ->
            val readsBefore = source.listReads
            val started = testScheduler.currentTime
            perform(model, ChatRowAction.Archive)
            advance(1_000)
            advance(1_000)
            assertEquals(listOf(0L, 1_000L, 2_000L), writes.map { it - started })
            assertEquals(readsBefore, source.listReads)
            assertFalse(model.uiState.value.threads.single().archived)
            assertSingleFailure(model, ChatRowAction.Archive)
        }
    }

    @Test
    fun markReadAndUnreadRetry429WithRetryAfterAndSettleOnExhaustion() = runTest {
        val readWrites = mutableListOf<Long>()
        val unreadWrites = mutableListOf<Long>()
        val source =
            RetryService(
                readIndicators = true,
                allowThreadDetail = true,
                onMarkUnread = {
                    unreadWrites += testScheduler.currentTime
                    throw tooMany(1L)
                },
            )
        source.onMarkRead = {
            readWrites += testScheduler.currentTime
            if (readWrites.size == 1) throw tooMany(2L)
            source.unread = false
            ReadState(CHAT_DATE)
        }
        withRefreshedModel(source) { model ->
            val started = testScheduler.currentTime
            perform(model, ChatRowAction.MarkRead)
            assertBoundary(2_000, 1) { readWrites.size }
            assertEquals(listOf(0L, 2_000L), readWrites.map { it - started })
            assertFalse(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())

            val unreadStarted = testScheduler.currentTime
            perform(model, ChatRowAction.MarkUnread)
            advance(1_000)
            advance(1_000)
            assertEquals(listOf(0L, 1_000L, 2_000L), unreadWrites.map { it - unreadStarted })
            assertSingleFailure(model, ChatRowAction.MarkUnread)
        }
    }

    @Test
    fun automaticReadSessionRetries429WithRetryAfterAndDoesNotRetryAmbiguousFailure() = runTest {
        val markTimes = mutableListOf<Long>()
        var failWithTimeout = false
        val source =
            RetryService(
                readIndicators = true,
                allowHistory = true,
                onMarkRead = {
                    markTimes += testScheduler.currentTime
                    if (failWithTimeout)
                        throw ApiFailure.Network(SocketTimeoutException("Timed out"))
                    if (markTimes.size == 1) throw tooMany(2L)
                    ReadState(CHAT_DATE)
                },
            )
        suspend fun withConfirmedVisit(block: suspend (ConversationReadSession, Long) -> Unit) =
            withRefreshedModel(source) { model ->
                val chat = model.uiState.value.threads.single { it.id == CHAT_PERSONAL }
                model.history.open(chat)
                val visit =
                    checkNotNull(
                        model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                    )
                val conf =
                    checkNotNull(
                        model.history.uiState.first { it.confirmation != null }.confirmation,
                    )
                val started = testScheduler.currentTime
                visit.confirmDisplayed(conf)
                runCurrent()
                try {
                    block(visit, started)
                } finally {
                    visit.close()
                }
            }

        withConfirmedVisit { visit, started ->
            assertBoundary(2_000, 1) { markTimes.size }
            assertEquals(listOf(0L, 2_000L), markTimes.map { it - started })
            assertEquals(HistoryReadState.Confirmed, visit.readState.value)
        }
        markTimes.clear()
        failWithTimeout = true
        withConfirmedVisit { second, _ ->
            advance(10_000)
            assertEquals(1, markTimes.size)
            assertEquals(HistoryReadState.Failed, second.readState.value)
        }
    }

    @Test
    fun deleteRetries429WithRetryAfterAndShortCircuitsWhenFeedConfirmsDeletion() = runTest {
        val deletes = mutableListOf<Pair<Long, String>>()
        val source = RetryService()
        source.onDelete = { eventId ->
            deletes += testScheduler.currentTime to eventId
            when (deletes.size) {
                1 -> throw tooMany(2L)
                2 -> throw offline()
                else -> source.events += chatEventWire(eventId, 18, kind = "deleted")
            }
        }
        withRefreshedModel(source) { model ->
            val started = testScheduler.currentTime
            perform(model, ChatRowAction.Delete)
            assertEquals(1, deletes.size)
            assertBoundary(2_000, 1, 2) { deletes.size }
            advance(3_000)
            assertWriteIds(started, listOf(0L, 2_000L, 5_000L), deletes)
            assertTrue(model.uiState.value.threads.isEmpty())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }

        // Concurrent canonical deletion during backoff settles without retrying the delete write.
        val concurrentDeletes = mutableListOf<String>()
        val concurrent =
            RetryService(
                onDelete = { eventId ->
                    concurrentDeletes += eventId
                    throw tooMany(3L)
                },
            )
        withRefreshedModel(concurrent) { model ->
            perform(model, ChatRowAction.Delete)
            assertEquals(1, concurrentDeletes.size)
            concurrent.events +=
                chatEventWire("77777777-7777-4777-8777-777777777777", 18, kind = "deleted")
            model.refreshList()
            runCurrent()
            advance(3_000)
            assertEquals(1, concurrentDeletes.size)
            assertTrue(model.uiState.value.threads.isEmpty())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    private fun cachedCheckpoint(): HistoryCheckpoint {
        val event =
            HistoryEvent.decode(
                historyEventWire(HISTORY_LAST_EVENT, 37, CHAT_IN_PROJECT, "run.completed"),
            )
        return HistoryCheckpoint(
            CHAT_IN_PROJECT,
            listOf(event),
            HistoryCursor(event.id, event.seqId),
        )
    }

    private inner class HistoryService : Service() {
        val readBoundaries = mutableListOf<String?>()
        val syncGate = CompletableDeferred<Unit>()
        var mark: suspend () -> ReadState = { ReadState(CHAT_DATE) }
        var markExplicitlyUnread: suspend () -> ReadState = { ReadState(null) }
        var followingTerminal: String? = null
        var beforeHistoryRows: suspend () -> Unit = { syncGate.await() }

        init {
            val proj =
                chatEventWire(
                    "77777777-7777-4777-8777-777777777777",
                    23,
                    CHAT_IN_PROJECT,
                    extra = ""","projectId":"$CHAT_PROJECT"""",
                )
            listRead = { page(listOf(chatEventWire(), proj)) }
            statusRead = { unreadIndicators(CHAT_IN_PROJECT, CHAT_DATE) }
        }

        fun submissions() = readBoundaries.size

        fun succeedRead(at: String = CHAT_DATE) {
            mark = {
                statusRead = { read }
                ReadState(at)
            }
        }

        override suspend fun historySnapshot(threadId: String): Nothing =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            beforeHistoryRows()
            val first = historyEventWire(HISTORY_LAST_EVENT, 37, threadId, "run.completed")
            val following = followingTerminal?.let {
                historyEventWire(
                    nextTerminalId,
                    38,
                    threadId,
                    "run.completed",
                    run = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    createdAt = it,
                )
            }
            val events = listOfNotNull(first, following).map { HistoryEvent.decode(it) }
            val last = events.last()
            return HistoryPage(
                events.filter { it.seqId > cursor.seqId },
                HistoryCursor(last.id, last.seqId),
                false,
            )
        }

        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
            readBoundaries += throughEventId
            return mark()
        }

        override suspend fun markUnread(threadId: String) = markExplicitlyUnread()
    }

    private inner class VisitEnv(
        val scope: TestScope,
        val service: HistoryService,
        val model: ChatListModel,
        val visit: ConversationReadSession,
        val cachedState: ConversationUiState,
        val cached: HistoryConfirmation,
    ) {
        fun unread() = model.uiState.value.isUnread(CHAT_IN_PROJECT)

        fun assertReadState(submissions: Int, unread: Boolean) {
            assertEquals("submissions", submissions, service.submissions())
            assertEquals("unread", unread, unread())
        }

        fun canConfirmCached() =
            model.uiState.value.canConfirmCachedRead(CHAT_IN_PROJECT, cached.readBoundary)

        suspend fun awaitSynced() = model.history.uiState.first { it.confirmation != null }

        fun confirm(c: HistoryConfirmation = cached, settle: Boolean = false) {
            visit.confirmDisplayed(c)
            if (settle) scope.advanceUntilIdle() else scope.runCurrent()
        }

        suspend fun syncAndConfirm(checkCacheCleared: Boolean = false) {
            service.syncGate.complete(Unit)
            val synced = awaitSynced()
            if (checkCacheCleared) assertNull(synced.cachedConfirmation)
            confirm(checkNotNull(synced.confirmation), settle = true)
        }

        fun advance(ms: Long) {
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }
    }

    private fun cachedVisitTest(
        setup: HistoryService.() -> Unit,
        beforeOpen: TestScope.(ChatListModel) -> Unit = {},
        block: suspend VisitEnv.() -> Unit,
    ) = runTest {
        val service = HistoryService().apply(setup)
        withRefreshedModel(service, settle = true) { model ->
            model.cache.saveHistory(cachedCheckpoint(), 100L)
            beforeOpen(model)
            val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val cachedState = model.history.uiState.first { it.cachedConfirmation != null }
            VisitEnv(
                    this,
                    service,
                    model,
                    visit,
                    cachedState,
                    checkNotNull(cachedState.cachedConfirmation),
                )
                .block()
        }
    }

    @Test
    fun upToDateCachedTranscriptMarksUnreadImmediatelyAndDeduplicatesNetworkSync() =
        cachedVisitTest(
            setup = { succeedRead() },
            beforeOpen = { assertTrue(it.uiState.value.isUnread(CHAT_IN_PROJECT)) },
        ) {
            assertEquals(ChatListSource.Cache, cachedState.source)
            assertNull(cachedState.confirmation)
            assertTrue(canConfirmCached())
            confirm()
            assertReadState(1, unread = false)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.unreadChatIds())
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            assertNull(model.history.uiState.value.confirmation)

            syncAndConfirm(checkCacheCleared = true)
            assertReadState(1, unread = false)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
        }

    @Test
    fun leavingAfterCachedDisplayKeepsProjectionThroughRetriesAndRollsBackOnTerminalFailure() =
        cachedVisitTest(setup = { mark = { throw offline() } }) {
            confirm()
            assertReadState(1, unread = false)
            model.history.endVisit(visit)
            advance(3_000)
            assertReadState(2, unread = false)
            advance(3_000)
            assertReadState(3, unread = true)
            assertEquals(List(3) { HISTORY_LAST_EVENT }, service.readBoundaries)
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
            service.syncGate.complete(Unit)
        }

    @Test
    fun staleCacheLocallyReadChatAndPendingManualUnreadRejectCachedAdmission() {
        cachedVisitTest(
            setup = {
                statusRead = { unreadIndicators(CHAT_IN_PROJECT, newer) }
                followingTerminal = newer
                succeedRead(newer)
            },
        ) {
            assertFalse(canConfirmCached())
            confirm()
            assertReadState(0, unread = true)
            syncAndConfirm()
            assertReadState(1, unread = false)
            assertEquals(listOf(nextTerminalId), service.readBoundaries)
        }

        cachedVisitTest(setup = { statusRead = { read } }) {
            assertFalse(canConfirmCached())
            confirm()
            assertEquals(0, service.submissions())
            syncAndConfirm()
            assertEquals(1, service.submissions())
        }

        val manualUnreadGate = CompletableDeferred<ReadState>()
        cachedVisitTest(
            setup = {
                statusRead = { read }
                markExplicitlyUnread = { manualUnreadGate.await() }
            },
            beforeOpen = { model ->
                assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkUnread))
                runCurrent()
            },
        ) {
            assertFalse(canConfirmCached())
            confirm()
            assertReadState(0, unread = true)
            manualUnreadGate.complete(ReadState(null))
            service.syncGate.complete(Unit)
        }
    }

    @Test
    fun failedCachedReadDoesNotLoopOnRecompositionOrSameOpenSyncAndRetriesOnRefresh() =
        cachedVisitTest(
            setup = {
                mark = {
                    if (submissions() == 1) throw ApiFailure.Http(503, null, null, null)
                    statusRead = { read }
                    ReadState(CHAT_DATE)
                }
            },
        ) {
            visit.confirmDisplayed(cached)
            val _ = visit.readState.first { it == HistoryReadState.Failed }
            scope.runCurrent()
            assertReadState(1, unread = true)

            // Simulate recomposition seeing unread again with the same cached confirmation.
            confirm()
            assertEquals(1, service.submissions())

            // Unchanged sync completion in the same open round must not hammer a failing 503 again.
            service.syncGate.complete(Unit)
            val synced = awaitSynced()
            assertEquals(cached, synced.confirmation)
            confirm(checkNotNull(synced.confirmation))
            assertEquals(1, service.submissions())
            assertEquals(HistoryReadState.Failed, visit.readState.value)

            // A subsequent refresh starts a new round and retries cleanly once.
            model.history.refresh()
            val refreshed =
                model.history.uiState.first {
                    it.confirmation != null && it.confirmation != synced.confirmation
                }
            visit.confirmDisplayed(checkNotNull(refreshed.confirmation))
            val _ = visit.readState.first { it == HistoryReadState.Confirmed }
            scope.advanceUntilIdle()
            assertReadState(2, unread = false)
        }

    @Test
    fun sameMillisecondNewerTerminalOrMissingAccessWithdrawsPendingCachedProjection() {
        val firstReceipt = CompletableDeferred<ReadState>()
        cachedVisitTest(
            setup = {
                followingTerminal = CHAT_DATE
                mark = {
                    if (submissions() == 1) firstReceipt.await()
                    else {
                        statusRead = { read }
                        ReadState(CHAT_DATE)
                    }
                }
            },
        ) {
            confirm()
            assertFalse(unread())
            service.syncGate.complete(Unit)
            val synced = awaitSynced()
            assertTrue(unread())
            firstReceipt.completeExceptionally(
                ApiFailure.Http(
                    400,
                    "BAD_REQUEST",
                    "Read boundary overlaps a later terminal event",
                    null,
                ),
            )
            scope.runCurrent()
            assertTrue(unread())
            confirm(checkNotNull(synced.confirmation), settle = true)
            assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
            assertFalse(unread())
        }

        val missingReceipt = CompletableDeferred<ReadState>()
        cachedVisitTest(
            setup = {
                beforeHistoryRows = {
                    syncGate.await()
                    throw ApiFailure.Http(403, null, null, null)
                }
                mark = { missingReceipt.await() }
            },
        ) {
            confirm()
            assertFalse(unread())
            service.syncGate.complete(Unit)
            assertNull(
                model.history.uiState.first { it.phase == HistoryPhase.Missing }.cachedConfirmation,
            )
            assertTrue(unread())
            missingReceipt.completeExceptionally(ApiFailure.Http(403, null, null, null))
        }
    }

    @Test
    fun inMemoryRecentCacheAdmitsImmediateReadWhenUnreadWhileKeepingNetworkConfirmationNull() =
        runTest {
            var holdSync: CompletableDeferred<Unit>? = null
            val service =
                HistoryService().apply {
                    beforeHistoryRows = {
                        val gate = holdSync
                        if (gate != null) gate.await()
                    }
                    succeedRead()
                }
            withRefreshedModel(service, settle = true) { model ->
                val projectChat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
                val personalChat = model.uiState.value.threads.single { it.id == CHAT_PERSONAL }
                for (chat in listOf(projectChat, personalChat)) {
                    model.history.open(chat)
                    val _ = model.history.uiState.first { it.phase == HistoryPhase.Ready }
                }

                holdSync = service.syncGate
                model.history.open(projectChat)
                val restored = model.history.uiState.value
                assertEquals(ChatListSource.Cache, restored.source)
                assertNull(restored.confirmation)
                assertNotNull(restored.cachedConfirmation)

                val visit =
                    checkNotNull(model.history.beginVisit(projectChat.id, restored.generation))
                val env =
                    VisitEnv(
                        this,
                        service,
                        model,
                        visit,
                        restored,
                        checkNotNull(restored.cachedConfirmation),
                    )
                env.confirm()
                env.assertReadState(1, unread = false)
                assertNull(model.history.uiState.value.confirmation)
                env.syncAndConfirm(checkCacheCleared = true)
                assertEquals(1, service.submissions())
            }
        }
}
