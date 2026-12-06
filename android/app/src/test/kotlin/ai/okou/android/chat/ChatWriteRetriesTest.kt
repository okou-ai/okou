package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatWriteRetriesTest : ChatListModelTestFixture() {
    @Test
    fun retryUnexecutedWriteHonorsRetryAfterAndStopsOnAmbiguousOrRetiredScope() = runTest {
        val retryAfterTimes = mutableListOf<Long>()
        val started = testScheduler.currentTime
        val succeeded = retryUnexecutedWrite { retrying ->
            retryAfterTimes += testScheduler.currentTime - started
            when (retryAfterTimes.size) {
                1 -> {
                    assertFalse(retrying)
                    throw ApiFailure.Http(429, null, null, 2L)
                }
                2 -> {
                    assertTrue(retrying)
                    throw ApiFailure.Network(ConnectException("Offline"))
                }
                else -> {
                    assertTrue(retrying)
                    "ok"
                }
            }
        }
        assertEquals("ok", succeeded)
        assertEquals(listOf(0L, 2_000L, 5_000L), retryAfterTimes)

        var ambiguousAttempts = 0
        val timeout = runCatching {
            retryUnexecutedWrite {
                ambiguousAttempts++
                throw ApiFailure.Network(SocketTimeoutException("Response lost"))
            }
        }
        assertTrue(timeout.exceptionOrNull() is ApiFailure.Network)
        assertEquals(1, ambiguousAttempts)

        var serverErrorAttempts = 0
        val serverError = runCatching {
            retryUnexecutedWrite {
                serverErrorAttempts++
                throw ApiFailure.Http(500, null, null, 1L)
            }
        }
        assertTrue(serverError.exceptionOrNull() is ApiFailure.Http)
        assertEquals(1, serverErrorAttempts)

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
                    throw ApiFailure.Http(429, null, null, 40L)
                }
            }
        }
        runCurrent()
        assertEquals(1, scopeAttempts)
        active.value = false
        runCurrent()
        assertEquals(0L, testScheduler.currentTime - startedAt)
        assertTrue(deferred.await().exceptionOrNull() is CancellationException)
        advanceTimeBy(40_000)
        runCurrent()
        assertEquals(1, scopeAttempts)
    }

    @Test
    fun chatWriteRetriesSharesTwoRetryBudgetAcrossMultiStepWrites() = runTest {
        val retries = ChatWriteRetries()
        val firstTimes = mutableListOf<Long>()
        val started = testScheduler.currentTime
        retries.run {
            firstTimes += testScheduler.currentTime - started
            if (firstTimes.size == 1) throw ApiFailure.Http(429, null, null, 1L)
        }
        assertEquals(listOf(0L, 1_000L), firstTimes)

        val secondTimes = mutableListOf<Long>()
        val failed = runCatching {
            retries.run {
                secondTimes += testScheduler.currentTime - started
                when (secondTimes.size) {
                    1 -> throw ApiFailure.Http(429, null, null, null)
                    else -> throw ApiFailure.Network(ConnectException("Offline"))
                }
            }
        }
        assertTrue(failed.exceptionOrNull() is ApiFailure.Network)
        assertEquals(listOf(1_000L, 4_000L), secondTimes)
    }

    @Test
    fun archiveAndUndoRetry429WithRetryAfter() = runTest {
        val events = mutableListOf(chatEventWire())
        val archiveWrites = mutableListOf<Pair<Long, String>>()
        val undoWrites = mutableListOf<Pair<Long, String>>()
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page(events)

                override suspend fun setArchived(
                    threadId: String,
                    archived: Boolean,
                    eventId: String,
                ) {
                    if (archived) {
                        archiveWrites += testScheduler.currentTime to eventId
                        when (archiveWrites.size) {
                            1 -> throw ApiFailure.Http(429, null, null, 2L)
                            2 -> throw ApiFailure.Http(429, null, null, null)
                        }
                        events.add(chatEventWire(id = eventId, seq = 18, kind = "archived"))
                    } else {
                        undoWrites += testScheduler.currentTime to eventId
                        if (undoWrites.size == 1) throw ApiFailure.Http(429, null, null, 1L)
                        events.add(chatEventWire(id = eventId, seq = 19, kind = "unarchived"))
                    }
                }
            }
        withCatchUpModel(source) { model ->
            model.refresh()
            runCurrent()
            val started = testScheduler.currentTime
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive))
            runCurrent()
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(1, archiveWrites.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, archiveWrites.size)
            advanceTimeBy(2_999)
            runCurrent()
            assertEquals(2, archiveWrites.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(0L, 2_000L, 5_000L), archiveWrites.map { it.first - started })
            assertEquals(1, archiveWrites.map { it.second }.distinct().size)

            val undo = checkNotNull(model.uiState.value.rowUndo)
            val undoStarted = testScheduler.currentTime
            assertTrue(model.undoRowAction(undo))
            runCurrent()
            advanceTimeBy(999)
            runCurrent()
            assertEquals(1, undoWrites.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(0L, 1_000L), undoWrites.map { it.first - undoStarted })
            assertEquals(1, undoWrites.map { it.second }.distinct().size)
            assertFalse(model.uiState.value.threads.single().archived)
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun exhausted429ArchiveRollsBackImmediatelyWithoutListReadConfirmation() = runTest {
        val events = mutableListOf(chatEventWire())
        var listReads = 0
        val writes = mutableListOf<Long>()
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    listReads++
                    return page(events)
                }

                override suspend fun setArchived(
                    threadId: String,
                    archived: Boolean,
                    eventId: String,
                ) {
                    writes += testScheduler.currentTime
                    throw ApiFailure.Http(429, null, null, 1L)
                }
            }
        withCatchUpModel(source) { model ->
            model.refresh()
            runCurrent()
            val readsBefore = listReads
            val started = testScheduler.currentTime

            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Archive))
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(listOf(0L, 1_000L, 2_000L), writes.map { it - started })
            assertEquals(readsBefore, listReads)
            assertFalse(model.uiState.value.threads.single().archived)
            val failure = model.uiState.value.rowActionFailures.single()
            assertTrue(failure.rejected)
            assertFalse(failure.connectionFailed)
        }
    }

    @Test
    fun markReadAndUnreadRetry429WithRetryAfterAndSettleOnExhaustion() = runTest {
        val readWrites = mutableListOf<Long>()
        val unreadWrites = mutableListOf<Long>()
        var unread = true
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page()

                override suspend fun indicators() =
                    if (unread) {
                        Indicators(
                            mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.UNREAD),
                            mapOf(CHAT_PERSONAL to CHAT_DATE),
                        )
                    } else {
                        Indicators(emptyMap(), emptyMap())
                    }

                override suspend fun threadDetail(threadId: String) =
                    ThreadDetail(if (unread) null else CHAT_DATE, false)

                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    readWrites += testScheduler.currentTime
                    if (readWrites.size == 1) throw ApiFailure.Http(429, null, null, 2L)
                    unread = false
                    return ReadState(CHAT_DATE)
                }

                override suspend fun markUnread(threadId: String): ReadState {
                    unreadWrites += testScheduler.currentTime
                    throw ApiFailure.Http(429, null, null, 1L)
                }
            }
        withCatchUpModel(source) { model ->
            model.refresh()
            runCurrent()
            val started = testScheduler.currentTime
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(1, readWrites.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(0L, 2_000L), readWrites.map { it - started })
            assertFalse(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())

            val unreadStarted = testScheduler.currentTime
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf(0L, 1_000L, 2_000L), unreadWrites.map { it - unreadStarted })
            val failure = model.uiState.value.rowActionFailures.single()
            assertEquals(ChatRowAction.MarkUnread, failure.action)
            assertTrue(failure.rejected)
            assertFalse(failure.connectionFailed)
        }
    }

    @Test
    fun automaticReadSessionRetries429WithRetryAfterAndDoesNotRetryAmbiguousFailure() = runTest {
        val markTimes = mutableListOf<Long>()
        var failWithTimeout = false
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page()

                override suspend fun indicators() =
                    Indicators(
                        mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.UNREAD),
                        mapOf(CHAT_PERSONAL to CHAT_DATE),
                    )

                override suspend fun historySnapshot(threadId: String): Nothing =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    val event =
                        HistoryEvent.decode(
                            json
                                .parseToJsonElement(
                                    historyEventWire(thread = threadId, type = "run.completed"),
                                )
                                .jsonObject,
                        )
                    return HistoryPage(
                        listOf(event).filter { it.seqId > cursor.seqId },
                        HistoryCursor(event.id, event.seqId),
                        false,
                    )
                }

                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    markTimes += testScheduler.currentTime
                    if (failWithTimeout) {
                        throw ApiFailure.Network(SocketTimeoutException("Timed out"))
                    }
                    if (markTimes.size == 1) throw ApiFailure.Http(429, null, null, 2L)
                    return ReadState(CHAT_DATE)
                }
            }
        withCatchUpModel(source) { model ->
            model.refresh()
            runCurrent()
            val chat = model.uiState.value.threads.single { it.id == CHAT_PERSONAL }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val confirmation =
                checkNotNull(model.history.uiState.first { it.confirmation != null }.confirmation)
            val started = testScheduler.currentTime
            visit.confirmDisplayed(confirmation)
            runCurrent()
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(1, markTimes.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(0L, 2_000L), markTimes.map { it - started })
            assertEquals(HistoryReadState.Confirmed, visit.readState.value)
            visit.close()
        }

        markTimes.clear()
        failWithTimeout = true
        withCatchUpModel(source) { model ->
            model.refresh()
            runCurrent()
            val chat = model.uiState.value.threads.single { it.id == CHAT_PERSONAL }
            model.history.open(chat)
            val second =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val confirmation =
                checkNotNull(model.history.uiState.first { it.confirmation != null }.confirmation)
            second.confirmDisplayed(confirmation)
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(1, markTimes.size)
            assertEquals(HistoryReadState.Failed, second.readState.value)
            second.close()
        }
    }

    @Test
    fun deleteRetries429WithRetryAfterAndShortCircuitsWhenFeedConfirmsDeletion() = runTest {
        val events = mutableListOf(chatEventWire())
        val deleteWrites = mutableListOf<Pair<Long, String>>()
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page(events)

                override suspend fun deleteThread(threadId: String, eventId: String) {
                    deleteWrites += testScheduler.currentTime to eventId
                    when (deleteWrites.size) {
                        1 -> throw ApiFailure.Http(429, null, null, 2L)
                        2 -> throw ApiFailure.Network(ConnectException("Offline"))
                        else -> events.add(chatEventWire(id = eventId, seq = 18, kind = "deleted"))
                    }
                }
            }
        withCatchUpModel(source) { model ->
            model.refresh()
            runCurrent()
            val started = testScheduler.currentTime
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete))
            runCurrent()
            assertEquals(1, deleteWrites.size)
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(1, deleteWrites.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, deleteWrites.size)
            advanceTimeBy(3_000)
            runCurrent()

            assertEquals(listOf(0L, 2_000L, 5_000L), deleteWrites.map { it.first - started })
            assertEquals(1, deleteWrites.map { it.second }.distinct().size)
            assertTrue(model.uiState.value.threads.isEmpty())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }

        // Concurrent canonical deletion during backoff settles without retrying the delete write.
        val concurrentEvents = mutableListOf(chatEventWire())
        val concurrentDeletes = mutableListOf<String>()
        val concurrentSource =
            object : Service() {
                override suspend fun chatEvents(since: Long?) = page(concurrentEvents)

                override suspend fun deleteThread(threadId: String, eventId: String) {
                    concurrentDeletes += eventId
                    throw ApiFailure.Http(429, null, null, 3L)
                }
            }
        withCatchUpModel(concurrentSource) { model ->
            model.refresh()
            runCurrent()
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete))
            runCurrent()
            assertEquals(1, concurrentDeletes.size)

            concurrentEvents.add(
                chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 18,
                    kind = "deleted",
                ),
            )
            model.refreshList()
            runCurrent()
            advanceTimeBy(3_000)
            runCurrent()

            assertEquals(1, concurrentDeletes.size)
            assertTrue(model.uiState.value.threads.isEmpty())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }
}
