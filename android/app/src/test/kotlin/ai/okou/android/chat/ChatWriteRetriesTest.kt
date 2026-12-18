package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.api.retryUnexecutedWrite
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatWriteRetriesTest : ChatListModelTestFixture() {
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
            if (!readIndicators) super.indicators()
            else if (unread) unreadIndicators() else Indicators(emptyMap(), emptyMap())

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
    fun retryUnexecutedWriteHonorsRetryAfterAndStopsOnAmbiguousOrRetiredScope() = runTest {
        val times = mutableListOf<Long>()
        val started = testScheduler.currentTime
        val succeeded = retryUnexecutedWrite { retrying ->
            times += testScheduler.currentTime - started
            when (times.size) {
                1 -> {
                    assertFalse(retrying)
                    throw tooMany(2L)
                }
                2 -> {
                    assertTrue(retrying)
                    throw offline()
                }
                else -> {
                    assertTrue(retrying)
                    "ok"
                }
            }
        }
        assertEquals("ok", succeeded)
        assertEquals(listOf(0L, 2_000L, 5_000L), times)

        suspend fun assertNoRetry(error: Throwable, check: (Throwable?) -> Boolean) {
            var attempts = 0
            val err = runCatching {
                retryUnexecutedWrite {
                    attempts++
                    throw error
                }
            }
                .exceptionOrNull()
            assertTrue(check(err))
            assertEquals(1, attempts)
        }
        assertNoRetry(ApiFailure.Network(SocketTimeoutException("Response lost"))) {
            it is ApiFailure.Network
        }
        assertNoRetry(ApiFailure.Http(500, null, null, 1L)) { it is ApiFailure.Http }

        val active = MutableStateFlow(true)
        var scopeAttempts = 0
        val startedAt = testScheduler.currentTime
        val deferred = async {
            runCatching {
                retryUnexecutedWrite(
                    canWrite = { active.value },
                    awaitRetired = { active.first { !it } },
                ) {
                    scopeAttempts++
                    throw tooMany(40L)
                }
            }
        }
        runCurrent()
        assertEquals(1, scopeAttempts)
        active.value = false
        runCurrent()
        assertEquals(0L, testScheduler.currentTime - startedAt)
        assertTrue(deferred.await().exceptionOrNull() is CancellationException)
        advance(40_000)
        assertEquals(1, scopeAttempts)
    }

    @Test
    fun chatWriteRetriesSharesTwoRetryBudgetAcrossMultiStepWrites() = runTest {
        val retries = ChatWriteRetries()
        val first = mutableListOf<Long>()
        val started = testScheduler.currentTime
        retries.run {
            first += testScheduler.currentTime - started
            if (first.size == 1) throw tooMany(1L)
        }
        assertEquals(listOf(0L, 1_000L), first)

        val second = mutableListOf<Long>()
        val failed = runCatching {
            retries.run {
                second += testScheduler.currentTime - started
                if (second.size == 1) throw tooMany() else throw offline()
            }
        }
        assertTrue(failed.exceptionOrNull() is ApiFailure.Network)
        assertEquals(listOf(1_000L, 4_000L), second)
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
            assertBoundary(2_000, 1, 2) { archiveWrites.size }
            assertBoundary(3_000, 2) { archiveWrites.size }
            assertWriteIds(started, listOf(0L, 2_000L, 5_000L), archiveWrites)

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
}
