package ai.okou.android.chat

import ai.okou.android.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationHistoryModelTest {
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
