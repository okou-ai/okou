package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.httpError
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationHistoryObserverTest {
    private fun replyService(
        readThreads: MutableList<String>? = null,
        failThreadId: String? = null,
    ) =
        TestHistoryService(
            rowsRead = { threadId, cursor ->
                readThreads?.add(threadId)
                if (threadId == failThreadId) throw httpError(400, message = "bad request")
                if (cursor.seqId == 0L) {
                    historyPage(
                        testHistoryEvent(
                            thread = threadId,
                            payload = """{"content":"reply-$threadId"}""",
                        ),
                    )
                } else emptyHistoryPage(cursor)
            },
        )

    private fun TestScope.observeStates(
        model: HistoryModel,
        threadId: String,
    ): Pair<List<ConversationUiState>, Job> {
        val states = mutableListOf<ConversationUiState>()
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                model.observe(threadId).collect { states += it }
            }
        return states to job
    }

    private fun TestScope.observe(model: HistoryModel, threadId: String) =
        observeStates(model, threadId).first

    @Test
    fun inactiveThreadAccessLossAndDeletionNotifyMountedObserversWithoutDisturbingActiveThread() =
        runTest(timeout = 15.seconds) {
            val readThreads = mutableListOf<String>()
            val thirdId = UUID(0, 3).toString()
            val cache = FakeConversationHistoryCache()
            withHistoryModel(replyService(readThreads), cache) { model ->
                model.openReady(CHAT_PERSONAL)
                model.openReady(CHAT_IN_PROJECT)
                model.openReady(thirdId)
                val readsBeforeEviction = readThreads.size

                val firstStates = observe(model, CHAT_PERSONAL)
                val secondStates = observe(model, CHAT_IN_PROJECT)
                val thirdStates = observe(model, thirdId)

                runStep { model.denyWarmRead(cache, CHAT_PERSONAL) }

                assertEquals(HistoryPhase.Missing, firstStates.last().phase)
                assertNull(firstStates.last().transcript)
                assertTrue(CHAT_PERSONAL in model.unavailableThreads.value)
                assertEquals(HistoryPhase.Ready, secondStates.last().phase)
                assertEquals(HistoryPhase.Ready, thirdStates.last().phase)
                assertEquals(thirdId, model.uiState.value.thread?.id)
                assertNotNull(model.uiState.value.transcript)
                assertEquals(readsBeforeEviction, readThreads.size)

                runStep { model.forgetDeletedHistory(CHAT_IN_PROJECT) }

                assertEquals(HistoryPhase.Missing, secondStates.last().phase)
                assertNull(secondStates.last().transcript)
                assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), model.unavailableThreads.value)
                assertEquals(HistoryPhase.Ready, thirdStates.last().phase)
                assertEquals(thirdId, model.uiState.value.thread?.id)
                assertEquals(readsBeforeEviction, readThreads.size)

                runStep { model.openReady(CHAT_PERSONAL) }
                assertEquals(HistoryPhase.Ready, firstStates.last().phase)
                assertNotNull(firstStates.last().transcript)
                assertEquals(HistoryPhase.Missing, secondStates.last().phase)
                assertEquals(setOf(CHAT_IN_PROJECT), model.unavailableThreads.value)
            }
        }

    @Test
    fun switchingAwayFromInitialReadFailurePreservesInitialReadFailedForInactiveObserver() =
        runTest(timeout = 15.seconds) {
            withHistoryModel(replyService(failThreadId = CHAT_PERSONAL)) { model ->
                val firstStates = observe(model, CHAT_PERSONAL)
                model.open(testConfirmedChat(CHAT_PERSONAL))
                model.observe(CHAT_PERSONAL).first { it.phase == HistoryPhase.Failed }
                assertTrue(firstStates.last().initialReadFailed)

                runStep { model.openReady(CHAT_IN_PROJECT) }

                assertEquals(HistoryPhase.Failed, firstStates.last().phase)
                assertTrue(firstStates.last().initialReadFailed)
            }
        }
}
