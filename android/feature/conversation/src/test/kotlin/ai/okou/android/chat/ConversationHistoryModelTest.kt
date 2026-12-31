package ai.okou.android.chat

import ai.okou.android.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationHistoryModelTest {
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
            val saved = checkNotNull(state.transcript?.savedConversation)
            assertEquals(listOf(ConversationCompletionKey, reply), saved.timeline.map { it.key })
            assertEquals(mapOf(reply to HISTORY_RUN), saved.usageAnchors)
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
