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
    fun concurrentObserversRetainInactiveTimelineWithoutExtraReads() =
        runTest(timeout = 15.seconds) {
            val readThreads = mutableListOf<String>()
            withHistoryModel(replyService(readThreads)) { model ->
                val firstStates = observe(model, CHAT_PERSONAL)
                val secondStates = observe(model, CHAT_IN_PROJECT)
                // Passive observation never triggers fetches.
                runCurrent()
                assertTrue(readThreads.isEmpty())
                assertEquals(HistoryPhase.Loading, secondStates.last().phase)

                model.openReady(CHAT_PERSONAL)
                assertEquals(setOf(CHAT_PERSONAL), readThreads.toSet())
                val readsAfterFirst = readThreads.size
                assertEquals(HistoryPhase.Loading, secondStates.last().phase)

                runStep { model.openReady(CHAT_IN_PROJECT) }

                val inactiveFirst = firstStates.last()
                assertEquals(CHAT_PERSONAL, inactiveFirst.thread?.id)
                assertEquals(HistoryPhase.Ready, inactiveFirst.phase)
                assertEquals(ChatListSource.Cache, inactiveFirst.source)
                assertNull(inactiveFirst.confirmation)
                assertEquals(
                    "reply-$CHAT_PERSONAL",
                    inactiveFirst.transcript?.messages?.single()?.blocks?.single()?.text,
                )
                assertEquals(
                    "reply-$CHAT_IN_PROJECT",
                    secondStates.last().transcript?.messages?.single()?.blocks?.single()?.text,
                )
                assertEquals(setOf(CHAT_IN_PROJECT), readThreads.drop(readsAfterFirst).toSet())
            }
        }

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
    fun resubscribingAfterStopReflectsEvictionWhileUnsubscribed() =
        runTest(timeout = 15.seconds) {
            val cache = FakeConversationHistoryCache()
            withHistoryModel(TestHistoryService(), cache) { model ->
                val (firstCollect, job) = observeStates(model, CHAT_PERSONAL)
                model.openReady(CHAT_PERSONAL)
                assertEquals(HistoryPhase.Ready, firstCollect.last().phase)
                job.cancel()

                // Switch active chat and evict CHAT_PERSONAL while unsubscribed.
                model.openReady(CHAT_IN_PROJECT)
                runStep { model.denyWarmRead(cache, CHAT_PERSONAL) }

                // Re-subscribing after ON_STOP -> ON_START must immediately reflect Missing.
                assertEquals(HistoryPhase.Missing, model.observe(CHAT_PERSONAL).value.phase)
                val secondCollect = observe(model, CHAT_PERSONAL)
                assertEquals(HistoryPhase.Missing, secondCollect.last().phase)
                assertNull(secondCollect.last().transcript)
            }
        }

    @Test
    fun passiveObservationRespectsRecentBudgetAndCloseClearsMountedObservers() =
        runTest(timeout = 15.seconds) {
            val service = TestHistoryService()
            withHistoryModel(service) { model ->
                val ids = (1..5).map { UUID(0, it.toLong()).toString() }
                for (id in ids) model.openReady(id)
                val readsAfterOpen = service.requested.size

                // Thread 1 was evicted past the 3-entry recent cache budget.
                val evictedSnapshot = model.observe(ids.first()).value
                assertEquals(HistoryPhase.Loading, evictedSnapshot.phase)
                assertNull(evictedSnapshot.transcript)
                // Thread 4 is still within the 3-entry recent cache budget.
                val recentSnapshot = model.observe(ids[3]).value
                assertEquals(HistoryPhase.Ready, recentSnapshot.phase)
                assertNotNull(recentSnapshot.transcript)
                assertEquals(readsAfterOpen, service.requested.size)

                val activeStates = observe(model, ids.last())
                val beforeCloseGeneration = activeStates.last().generation
                runStep { model.close() }

                assertNull(activeStates.last().thread)
                assertNull(activeStates.last().transcript)
                assertTrue(activeStates.last().generation > beforeCloseGeneration)
                assertTrue(model.unavailableThreads.value.isEmpty())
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
