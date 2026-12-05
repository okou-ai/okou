package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class CachedAutomaticReadModelTest : ChatListModelTestFixture() {
    private val read = Indicators(emptyMap(), emptyMap())
    private val newer = "2026-11-13T00:00:01.000Z"
    private val nextTerminalId = "88888888-8888-4888-8888-888888888889"

    private fun unread(at: String) =
        Indicators(
            mapOf(CHAT_IN_PROJECT to IndicatorsThreadsValue.UNREAD),
            mapOf(CHAT_IN_PROJECT to at),
        )

    private fun cachedCheckpoint(
        threadId: String = CHAT_IN_PROJECT,
        createdAt: String = CHAT_DATE,
    ): HistoryCheckpoint {
        val event =
            HistoryEvent.decode(
                json
                    .parseToJsonElement(
                        historyEventWire(
                            id = HISTORY_LAST_EVENT,
                            seq = 37,
                            thread = threadId,
                            type = "run.completed",
                            createdAt = createdAt,
                        ),
                    )
                    .jsonObject,
            )
        return HistoryCheckpoint(threadId, listOf(event), HistoryCursor(event.id, event.seqId))
    }

    private inner class HistoryService : Service() {
        val readBoundaries = mutableListOf<String?>()
        var mark: suspend () -> ReadState = { ReadState(CHAT_DATE) }
        var markExplicitlyUnread: suspend () -> ReadState = { ReadState(null) }
        var followingTerminal: String? = null
        var beforeHistoryRows: suspend () -> Unit = {}

        init {
            listRead = {
                page(
                    listOf(
                        chatEventWire(),
                        chatEventWire(
                            id = "77777777-7777-4777-8777-777777777777",
                            seq = 23,
                            thread = CHAT_IN_PROJECT,
                            extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                        ),
                    ),
                )
            }
            statusRead = { unread(CHAT_DATE) }
        }

        override suspend fun historySnapshot(threadId: String): Nothing =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            beforeHistoryRows()
            val first =
                historyEventWire(
                    id = HISTORY_LAST_EVENT,
                    seq = 37,
                    thread = threadId,
                    type = "run.completed",
                )
            val following = followingTerminal?.let { at ->
                historyEventWire(
                    id = nextTerminalId,
                    seq = 38,
                    thread = threadId,
                    type = "run.completed",
                    run = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    createdAt = at,
                )
            }
            val events =
                listOfNotNull(first, following).map {
                    HistoryEvent.decode(json.parseToJsonElement(it).jsonObject)
                }
            val last = events.last()
            return HistoryPage(
                events.filter { it.seqId > cursor.seqId },
                HistoryCursor(last.id, last.seqId),
                false,
            )
        }

        override suspend fun threadDetail(threadId: String) = ThreadDetail(null, false)

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
            readBoundaries += throughEventId
            return mark()
        }

        override suspend fun markUnread(threadId: String) = markExplicitlyUnread()
    }

    @Test
    fun upToDateCachedTranscriptMarksUnreadImmediatelyAndDeduplicatesNetworkSync() = runTest {
        val syncGate = CompletableDeferred<Unit>()
        var submissions = 0
        val service =
            HistoryService().apply {
                beforeHistoryRows = { syncGate.await() }
                mark = {
                    submissions++
                    statusRead = { read }
                    ReadState(CHAT_DATE)
                }
            }
        withCatchUpModel(service) { model ->
            model.refresh()
            advanceUntilIdle()
            model.cache.saveHistory(cachedCheckpoint(), 100L)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val cachedState = model.history.uiState.first { it.cachedConfirmation != null }
            assertEquals(ChatListSource.Cache, cachedState.source)
            assertNull(cachedState.confirmation)

            val cachedConfirmation = checkNotNull(cachedState.cachedConfirmation)
            assertTrue(
                model.uiState.value.canConfirmCachedRead(
                    CHAT_IN_PROJECT,
                    cachedConfirmation.readBoundary,
                ),
            )
            visit.confirmDisplayed(cachedConfirmation)
            runCurrent()

            assertEquals(1, submissions)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.unreadChatIds())
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            assertNull(model.history.uiState.value.confirmation)

            syncGate.complete(Unit)
            val synced = model.history.uiState.first { it.confirmation != null }
            assertNull(synced.cachedConfirmation)
            visit.confirmDisplayed(checkNotNull(synced.confirmation))
            advanceUntilIdle()

            assertEquals(1, submissions)
            assertEquals(listOf(HISTORY_LAST_EVENT), service.readBoundaries)
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun leavingAfterCachedDisplayKeepsProjectionThroughRetriesAndRollsBackOnTerminalFailure() =
        runTest {
            val syncGate = CompletableDeferred<Unit>()
            var submissions = 0
            val service =
                HistoryService().apply {
                    beforeHistoryRows = { syncGate.await() }
                    mark = {
                        submissions++
                        throw ApiFailure.Network(ConnectException("Offline"))
                    }
                }
            withCatchUpModel(service) { model ->
                model.refresh()
                advanceUntilIdle()
                model.cache.saveHistory(cachedCheckpoint(), 100L)

                val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
                model.history.open(chat)
                val visit =
                    checkNotNull(
                        model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                    )
                val cached =
                    checkNotNull(
                        model.history.uiState
                            .first { it.cachedConfirmation != null }
                            .cachedConfirmation,
                    )
                visit.confirmDisplayed(cached)
                runCurrent()
                assertEquals(1, submissions)
                assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))

                model.history.endVisit(visit)
                advanceTimeBy(3_000)
                runCurrent()
                assertEquals(2, submissions)
                assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))

                advanceTimeBy(3_000)
                runCurrent()
                assertEquals(3, submissions)
                assertEquals(List(3) { HISTORY_LAST_EVENT }, service.readBoundaries)
                assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
                assertTrue(model.uiState.value.rowActionFailures.isEmpty())
                syncGate.complete(Unit)
            }
        }

    @Test
    fun staleCacheLocallyReadChatAndPendingManualUnreadRejectCachedAdmission() = runTest {
        val syncGate = CompletableDeferred<Unit>()
        var submissions = 0
        val service =
            HistoryService().apply {
                statusRead = { unread(newer) }
                followingTerminal = newer
                beforeHistoryRows = { syncGate.await() }
                mark = {
                    submissions++
                    statusRead = { read }
                    ReadState(newer)
                }
            }
        withCatchUpModel(service) { model ->
            model.refresh()
            advanceUntilIdle()
            model.cache.saveHistory(cachedCheckpoint(createdAt = CHAT_DATE), 100L)

            val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val staleCached =
                checkNotNull(
                    model.history.uiState
                        .first { it.cachedConfirmation != null }
                        .cachedConfirmation,
                )
            assertFalse(
                model.uiState.value.canConfirmCachedRead(CHAT_IN_PROJECT, staleCached.readBoundary),
            )
            visit.confirmDisplayed(staleCached)
            runCurrent()
            assertEquals(0, submissions)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            syncGate.complete(Unit)
            val synced = model.history.uiState.first { it.confirmation != null }
            visit.confirmDisplayed(checkNotNull(synced.confirmation))
            advanceUntilIdle()
            assertEquals(1, submissions)
            assertEquals(listOf(nextTerminalId), service.readBoundaries)
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
        }

        val readSyncGate = CompletableDeferred<Unit>()
        var readSubmissions = 0
        val readService =
            HistoryService().apply {
                statusRead = { read }
                beforeHistoryRows = { readSyncGate.await() }
                mark = {
                    readSubmissions++
                    ReadState(CHAT_DATE)
                }
            }
        withCatchUpModel(readService) { model ->
            model.refresh()
            advanceUntilIdle()
            model.cache.saveHistory(cachedCheckpoint(), 100L)

            val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val cached =
                checkNotNull(
                    model.history.uiState
                        .first { it.cachedConfirmation != null }
                        .cachedConfirmation,
                )
            assertFalse(
                model.uiState.value.canConfirmCachedRead(CHAT_IN_PROJECT, cached.readBoundary),
            )
            visit.confirmDisplayed(cached)
            runCurrent()
            assertEquals(0, readSubmissions)

            readSyncGate.complete(Unit)
            val synced = model.history.uiState.first { it.confirmation != null }
            visit.confirmDisplayed(checkNotNull(synced.confirmation))
            advanceUntilIdle()
            assertEquals(1, readSubmissions)
        }

        val manualUnreadGate = CompletableDeferred<ReadState>()
        val manualSyncGate = CompletableDeferred<Unit>()
        var manualSubmissions = 0
        val manualService =
            HistoryService().apply {
                statusRead = { read }
                beforeHistoryRows = { manualSyncGate.await() }
                markExplicitlyUnread = { manualUnreadGate.await() }
                mark = {
                    manualSubmissions++
                    ReadState(CHAT_DATE)
                }
            }
        withCatchUpModel(manualService) { model ->
            model.refresh()
            advanceUntilIdle()
            model.cache.saveHistory(cachedCheckpoint(), 100L)
            assertTrue(model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkUnread))
            runCurrent()

            val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val cached =
                checkNotNull(
                    model.history.uiState
                        .first { it.cachedConfirmation != null }
                        .cachedConfirmation,
                )
            assertFalse(
                model.uiState.value.canConfirmCachedRead(CHAT_IN_PROJECT, cached.readBoundary),
            )
            visit.confirmDisplayed(cached)
            runCurrent()
            assertEquals(0, manualSubmissions)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            manualUnreadGate.complete(ReadState(null))
            manualSyncGate.complete(Unit)
        }
    }

    @Test
    fun failedCachedReadDoesNotLoopOnRecompositionOrSameOpenSyncAndRetriesOnRefresh() = runTest {
        val syncGate = CompletableDeferred<Unit>()
        var submissions = 0
        val service =
            HistoryService().apply {
                beforeHistoryRows = { syncGate.await() }
                mark = {
                    if (++submissions == 1) throw ApiFailure.Http(503, null, null, null)
                    statusRead = { read }
                    ReadState(CHAT_DATE)
                }
            }
        withCatchUpModel(service) { model ->
            model.refresh()
            advanceUntilIdle()
            model.cache.saveHistory(cachedCheckpoint(), 100L)

            val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val cached =
                checkNotNull(
                    model.history.uiState
                        .first { it.cachedConfirmation != null }
                        .cachedConfirmation,
                )
            visit.confirmDisplayed(cached)
            visit.readState.first { it == HistoryReadState.Failed }
            runCurrent()
            assertEquals(1, submissions)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            // Simulate recomposition seeing unread again with the same cached confirmation.
            visit.confirmDisplayed(cached)
            runCurrent()
            assertEquals(1, submissions)

            // Unchanged sync completion in the same open round must not hammer a failing 503 again.
            syncGate.complete(Unit)
            val synced = model.history.uiState.first { it.confirmation != null }
            assertEquals(cached, synced.confirmation)
            visit.confirmDisplayed(checkNotNull(synced.confirmation))
            runCurrent()
            assertEquals(1, submissions)
            assertEquals(HistoryReadState.Failed, visit.readState.value)

            // A subsequent refresh starts a new round and retries cleanly once.
            model.history.refresh()
            val refreshed =
                model.history.uiState.first {
                    it.confirmation != null && it.confirmation != synced.confirmation
                }
            visit.confirmDisplayed(checkNotNull(refreshed.confirmation))
            visit.readState.first { it == HistoryReadState.Confirmed }
            advanceUntilIdle()
            assertEquals(2, submissions)
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun sameMillisecondNewerTerminalOrMissingAccessWithdrawsPendingCachedProjection() = runTest {
        val syncGate = CompletableDeferred<Unit>()
        val firstReceipt = CompletableDeferred<ReadState>()
        val service =
            HistoryService().apply {
                followingTerminal = CHAT_DATE
                beforeHistoryRows = { syncGate.await() }
                mark = {
                    if (readBoundaries.size == 1) firstReceipt.await()
                    else {
                        statusRead = { read }
                        ReadState(CHAT_DATE)
                    }
                }
            }
        withCatchUpModel(service) { model ->
            model.refresh()
            advanceUntilIdle()
            model.cache.saveHistory(cachedCheckpoint(), 100L)

            val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val cached =
                checkNotNull(
                    model.history.uiState
                        .first { it.cachedConfirmation != null }
                        .cachedConfirmation,
                )
            visit.confirmDisplayed(cached)
            runCurrent()
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            syncGate.complete(Unit)
            val synced = model.history.uiState.first { it.confirmation != null }
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            firstReceipt.completeExceptionally(
                ApiFailure.Http(
                    400,
                    "BAD_REQUEST",
                    "Read boundary overlaps a later terminal event",
                    null,
                ),
            )
            runCurrent()
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            visit.confirmDisplayed(checkNotNull(synced.confirmation))
            advanceUntilIdle()
            assertEquals(listOf(HISTORY_LAST_EVENT, nextTerminalId), service.readBoundaries)
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
        }

        val missingSyncGate = CompletableDeferred<Unit>()
        val missingReceipt = CompletableDeferred<ReadState>()
        val missingService =
            HistoryService().apply {
                beforeHistoryRows = {
                    missingSyncGate.await()
                    throw ApiFailure.Http(403, null, null, null)
                }
                mark = { missingReceipt.await() }
            }
        withCatchUpModel(missingService) { model ->
            model.refresh()
            advanceUntilIdle()
            model.cache.saveHistory(cachedCheckpoint(), 100L)

            val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
            model.history.open(chat)
            val visit =
                checkNotNull(
                    model.history.beginVisit(chat.id, model.history.uiState.value.generation),
                )
            val cached =
                checkNotNull(
                    model.history.uiState
                        .first { it.cachedConfirmation != null }
                        .cachedConfirmation,
                )
            visit.confirmDisplayed(cached)
            runCurrent()
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            missingSyncGate.complete(Unit)
            val missingState = model.history.uiState.first { it.phase == HistoryPhase.Missing }
            assertNull(missingState.cachedConfirmation)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            missingReceipt.completeExceptionally(ApiFailure.Http(403, null, null, null))
        }
    }

    @Test
    fun inMemoryRecentCacheAdmitsImmediateReadWhenUnreadWhileKeepingNetworkConfirmationNull() =
        runTest {
            var holdSync: CompletableDeferred<Unit>? = null
            var submissions = 0
            val service =
                HistoryService().apply {
                    beforeHistoryRows = { holdSync?.await() }
                    mark = {
                        submissions++
                        statusRead = { read }
                        ReadState(CHAT_DATE)
                    }
                }
            withCatchUpModel(service) { model ->
                model.refresh()
                advanceUntilIdle()
                val projectChat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
                val personalChat = model.uiState.value.threads.single { it.id == CHAT_PERSONAL }

                model.history.open(projectChat)
                model.history.uiState.first { it.phase == HistoryPhase.Ready }
                model.history.open(personalChat)
                model.history.uiState.first { it.phase == HistoryPhase.Ready }

                val syncGate = CompletableDeferred<Unit>()
                holdSync = syncGate
                model.history.open(projectChat)
                val restoredState = model.history.uiState.value
                assertEquals(ChatListSource.Cache, restoredState.source)
                assertNull(restoredState.confirmation)
                assertNotNull(restoredState.cachedConfirmation)

                val visit =
                    checkNotNull(model.history.beginVisit(projectChat.id, restoredState.generation))
                visit.confirmDisplayed(checkNotNull(restoredState.cachedConfirmation))
                runCurrent()

                assertEquals(1, submissions)
                assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
                assertNull(model.history.uiState.value.confirmation)

                syncGate.complete(Unit)
                val synced = model.history.uiState.first { it.confirmation != null }
                assertNull(synced.cachedConfirmation)
                visit.confirmDisplayed(checkNotNull(synced.confirmation))
                advanceUntilIdle()
                assertEquals(1, submissions)
            }
        }
}
