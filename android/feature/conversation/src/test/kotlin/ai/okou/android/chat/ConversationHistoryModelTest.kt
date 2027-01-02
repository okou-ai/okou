package ai.okou.android.chat

import ai.okou.android.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationHistoryModelTest {
    @Test
    fun openingStartsOnePositionReadAlongsideHistoryAndANewerScrollWins() = runTest {
        val position = CompletableDeferred<Unit>()
        val history = CompletableDeferred<Unit>()
        var reads = 0
        var restoring = false
        val cache =
            object : ConversationHistoryCache by FakeConversationHistoryCache() {
                override suspend fun loadReadingAnchor(threadId: String): ConversationAnchor? {
                    reads++
                    position.await()
                    return ConversationAnchor(HISTORY_LAST_EVENT, 12f)
                }

                override suspend fun restoreHistory(
                    threadId: String,
                    retained: CachedHistory?,
                    pending: PendingHistory?,
                ): CachedHistory? {
                    restoring = true
                    history.await()
                    return null
                }
            }
        withHistoryModel(TestHistoryService(), cache, gates = listOf(position, history)) { model ->
            model.open(testConfirmedChat())
            runCurrent()
            assertTrue(restoring)
            assertEquals(1, reads)
            assertNull(model.cachedReadingPosition(CHAT_PERSONAL))

            val route = async { model.restoreReadingAnchor(CHAT_PERSONAL) }
            runCurrent()
            assertFalse(route.isCompleted)
            val newer = ConversationAnchor(HISTORY_LAST_EVENT, 48f)
            model.rememberReadingAnchor(CHAT_PERSONAL, newer)
            position.complete(Unit)
            assertEquals(newer, route.await())
            assertEquals(1, reads)
            assertEquals(newer, model.cachedReadingPosition(CHAT_PERSONAL)?.anchor)
        }
    }

    @Test
    fun switchingChatsCancelsTheOldWaiterAndRetainsAKnownLatestPosition() = runTest {
        val first = CompletableDeferred<Unit>()
        var reads = 0
        val cache =
            object : ConversationHistoryCache by FakeConversationHistoryCache() {
                override suspend fun loadReadingAnchor(threadId: String): ConversationAnchor? {
                    if (threadId == CHAT_PERSONAL) {
                        reads++
                        first.await()
                    }
                    return null
                }
            }
        withHistoryModel(TestHistoryService(), cache, gates = listOf(first)) { model ->
            model.open(testConfirmedChat())
            val oldRoute = async { model.restoreReadingAnchor(CHAT_PERSONAL) }
            runCurrent()
            assertFalse(oldRoute.isCompleted)
            model.openReady(CHAT_IN_PROJECT)
            first.complete(Unit)
            runCurrent()
            assertTrue(oldRoute.isCancelled)
            assertEquals(1, reads)
            assertNull(model.cachedReadingPosition(CHAT_PERSONAL))
            assertEquals(ReadingPosition(null), model.cachedReadingPosition(CHAT_IN_PROJECT))
            model.open(testConfirmedChat())
            assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
            assertEquals(2, reads)
            model.open(testConfirmedChat(CHAT_IN_PROJECT))
            assertEquals(ReadingPosition(null), model.cachedReadingPosition(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun revisitingDuringReplacementKeepsRowsAndUsageWithTheSelectedRevision() = runTest {
        val cache = FakeConversationHistoryCache()
        suspend fun save(thread: String, reply: String) {
            val rows =
                listOf(
                    testHistoryEvent(reply, 1, thread),
                    testHistoryEvent("end", 2, thread, "run.completed", "null"),
                )
            cache.saveHistory(testHistoryCheckpoint(rows), 100)
        }
        fun assertDisplay(state: ConversationUiState, reply: String) {
            val transcript = checkNotNull(state.transcript)
            val rows = transcript.savedConversation.timeline
            assertEquals(listOf(ConversationCompletionKey, reply), rows.map { it.key })
            assertEquals(HISTORY_RUN, rows.usageRunId(rows.last(), transcript.terminatedRunIds))
        }

        save(CHAT_PERSONAL, "original")
        save(CHAT_IN_PROJECT, "other")
        val service = TestHistoryService(rowsRead = { _, cursor -> emptyHistoryPage(cursor) })
        withHistoryModel(service, cache) { model ->
            assertDisplay(model.openReady(CHAT_PERSONAL), "original")
            assertDisplay(model.openReady(CHAT_IN_PROJECT), "other")

            // The stored prefix changed at the same cursor. Leave before projection resumes.
            save(CHAT_PERSONAL, "replacement")
            model.open(testConfirmedChat(CHAT_PERSONAL))
            assertDisplay(model.state, "original")
            model.open(testConfirmedChat(CHAT_IN_PROJECT))
            runCurrent()
            assertDisplay(model.state, "other")
            assertDisplay(model.openReady(CHAT_PERSONAL), "replacement")
            model.denyWarmRead(cache, CHAT_PERSONAL)
            assertNull(model.state.transcript)
        }
    }

    @Test
    fun onlyRecentAccessibleTimelinesAreRestoredImmediately() = runTest {
        val service = TestHistoryService()
        val cache = FakeConversationHistoryCache()
        val model =
            withHistoryModel(service, cache) { model ->
                for (id in listOf(CHAT_PERSONAL, CHAT_IN_PROJECT, "third", "fourth", "fifth")) model
                    .openReady(id)
                model.open(testConfirmedChat())
                assertNull(model.state.transcript)
                model.awaitPhase(HistoryPhase.Ready)
                val anchor = ConversationAnchor(HISTORY_LAST_EVENT, 28f)
                model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
                model.open(testConfirmedChat("fifth"))
                assertNotNull(model.state.transcript)
                model.awaitPhase(HistoryPhase.Ready)
                model.denyWarmRead(cache, CHAT_PERSONAL)
                assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
                model.open(testConfirmedChat())
                assertNull(model.state.transcript)
                model.awaitPhase(HistoryPhase.Ready)

                model.rememberReadingAnchor(CHAT_PERSONAL, anchor)
                assertEquals(anchor, model.restoreReadingAnchor(CHAT_PERSONAL))
                service.threadStatus = 403
                model.refresh()
                assertNull(model.awaitPhase(HistoryPhase.Missing).transcript)
                assertNull(model.restoreReadingAnchor(CHAT_PERSONAL))
                model.open(testConfirmedChat("fifth"))
                model.open(testConfirmedChat())
                assertEquals(HistoryPhase.Missing, model.state.phase)
                assertNull(model.state.transcript)
            }
        assertNull(model.state.transcript)
    }
}
