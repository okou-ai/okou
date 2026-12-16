package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
internal class ConversationHistoryKeyedObservationTest : ConversationHistoryTestFixture() {
    private fun replyService(
        readThreads: MutableList<String>? = null,
        failThreadId: String? = null,
    ) =
        Service().apply {
            rowsRead = { threadId, cursor ->
                readThreads?.add(threadId)
                if (threadId == failThreadId) {
                    throw ApiFailure.Http(400, null, "bad request", null)
                } else if (cursor.seqId == 0L) {
                    HistoryPage(
                        listOf(
                            row(
                                id = HISTORY_LAST_EVENT,
                                seq = 37,
                                thread = threadId,
                                payload = """{"content":"reply-$threadId"}""",
                            ),
                        ),
                        HistoryCursor(HISTORY_LAST_EVENT, 37),
                        false,
                    )
                } else {
                    HistoryPage(emptyList(), cursor, false)
                }
            }
        }

    private fun TestScope.observeStates(
        model: ConversationHistoryModel,
        threadId: String,
    ): Pair<MutableList<ConversationUiState>, Job> {
        val states = mutableListOf<ConversationUiState>()
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                model.observe(threadId).collect { states += it }
            }
        return states to job
    }

    private suspend fun ConversationHistoryModel.openObservedReady(threadId: String) {
        open(thread(threadId))
        observe(threadId).first { it.phase == HistoryPhase.Ready }
    }

    @Test
    fun concurrentObserversRetainInactiveTimelineWithoutExtraReads() =
        runTest(timeout = 15.seconds) {
            val readThreads = mutableListOf<String>()
            withHistoryModel(replyService(readThreads = readThreads)) { model, _ ->
                val (firstStates, collectFirst) = observeStates(model, CHAT_PERSONAL)
                val (secondStates, collectSecond) = observeStates(model, CHAT_IN_PROJECT)
                try {
                    // Passive observation never triggers fetches.
                    runCurrent()
                    assertTrue(readThreads.isEmpty())
                    assertEquals(HistoryPhase.Loading, secondStates.last().phase)

                    model.openObservedReady(CHAT_PERSONAL)
                    assertEquals(setOf(CHAT_PERSONAL), readThreads.toSet())
                    val readsAfterFirst = readThreads.size
                    assertEquals(HistoryPhase.Loading, secondStates.last().phase)

                    model.openObservedReady(CHAT_IN_PROJECT)
                    runCurrent()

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
                    assertEquals(
                        setOf(CHAT_IN_PROJECT),
                        readThreads.drop(readsAfterFirst).toSet(),
                    )
                } finally {
                    collectFirst.cancel()
                    collectSecond.cancel()
                }
            }
        }

    @Test
    fun inactiveThreadAccessLossAndDeletionNotifyMountedObserversWithoutDisturbingActiveThread() =
        runTest(timeout = 15.seconds) {
            val readThreads = mutableListOf<String>()
            val thirdId = UUID(0, 3).toString()
            withHistoryModel(replyService(readThreads = readThreads)) { model, lease ->
                model.openObservedReady(CHAT_PERSONAL)
                model.openObservedReady(CHAT_IN_PROJECT)
                model.openObservedReady(thirdId)
                val readsBeforeEviction = readThreads.size

                val (firstStates, collectFirst) = observeStates(model, CHAT_PERSONAL)
                val (secondStates, collectSecond) = observeStates(model, CHAT_IN_PROJECT)
                val (thirdStates, collectThird) = observeStates(model, thirdId)
                try {
                    model.denyWarmRead(lease.warmBaselineFor(CHAT_PERSONAL))
                    runCurrent()

                    assertEquals(HistoryPhase.Missing, firstStates.last().phase)
                    assertNull(firstStates.last().transcript)
                    assertTrue(CHAT_PERSONAL in model.unavailableThreads.value)
                    assertEquals(HistoryPhase.Ready, secondStates.last().phase)
                    assertEquals(HistoryPhase.Ready, thirdStates.last().phase)
                    assertEquals(thirdId, model.uiState.value.thread?.id)
                    assertNotNull(model.uiState.value.transcript)
                    assertEquals(readsBeforeEviction, readThreads.size)

                    model.forgetDeletedHistory(CHAT_IN_PROJECT)
                    runCurrent()

                    assertEquals(HistoryPhase.Missing, secondStates.last().phase)
                    assertNull(secondStates.last().transcript)
                    assertEquals(
                        setOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                        model.unavailableThreads.value,
                    )
                    assertEquals(HistoryPhase.Ready, thirdStates.last().phase)
                    assertEquals(thirdId, model.uiState.value.thread?.id)
                    assertEquals(readsBeforeEviction, readThreads.size)

                    // Reopening a recovered thread restores it and clears only that thread from
                    // unavailableThreads.
                    model.openObservedReady(CHAT_PERSONAL)
                    assertFalse(CHAT_PERSONAL in model.unavailableThreads.value)
                    assertTrue(CHAT_IN_PROJECT in model.unavailableThreads.value)
                } finally {
                    collectFirst.cancel()
                    collectSecond.cancel()
                    collectThird.cancel()
                }
            }
        }

    @Test
    fun resubscribingAfterStopReflectsEvictionWhileUnsubscribed() =
        runTest(timeout = 15.seconds) {
            withHistoryModel { model, lease ->
                val (firstCollect, job) = observeStates(model, CHAT_PERSONAL)
                model.openObservedReady(CHAT_PERSONAL)
                assertEquals(HistoryPhase.Ready, firstCollect.last().phase)
                job.cancel()

                // Switch active chat and evict CHAT_PERSONAL while unsubscribed.
                model.openObservedReady(CHAT_IN_PROJECT)
                model.denyWarmRead(lease.warmBaselineFor(CHAT_PERSONAL))
                runCurrent()

                // Re-subscribing after ON_STOP -> ON_START must immediately reflect Missing.
                assertEquals(HistoryPhase.Missing, model.observe(CHAT_PERSONAL).value.phase)
                val (secondCollect, resumedJob) = observeStates(model, CHAT_PERSONAL)
                try {
                    assertEquals(HistoryPhase.Missing, secondCollect.last().phase)
                    assertNull(secondCollect.last().transcript)
                } finally {
                    resumedJob.cancel()
                }
            }
        }

    @Test
    fun passiveObservationRespectsRecentBudgetAndCloseClearsMountedObservers() =
        runTest(timeout = 15.seconds) {
            val service = Service()
            withHistoryModel(service) { model, _ ->
                val ids = (1..5).map { UUID(0, it.toLong()).toString() }
                for (id in ids) model.openObservedReady(id)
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

                val (activeStates, job) = observeStates(model, ids.last())
                try {
                    val beforeCloseGeneration = activeStates.last().generation
                    model.close()
                    runCurrent()

                    assertNull(activeStates.last().thread)
                    assertNull(activeStates.last().transcript)
                    assertTrue(activeStates.last().generation > beforeCloseGeneration)
                    assertTrue(model.unavailableThreads.value.isEmpty())
                } finally {
                    job.cancel()
                }
            }
        }

    @Test
    fun switchingAwayFromInitialReadFailurePreservesInitialReadFailedForInactiveObserver() =
        runTest(timeout = 15.seconds) {
            withHistoryModel(replyService(failThreadId = CHAT_PERSONAL)) { model, _ ->
                val (firstStates, collectFirst) = observeStates(model, CHAT_PERSONAL)
                try {
                    model.open(thread(CHAT_PERSONAL))
                    model.observe(CHAT_PERSONAL).first { it.phase == HistoryPhase.Failed }
                    assertTrue(firstStates.last().initialReadFailed)

                    model.openObservedReady(CHAT_IN_PROJECT)
                    runCurrent()

                    assertEquals(HistoryPhase.Failed, firstStates.last().phase)
                    assertTrue(firstStates.last().initialReadFailed)
                } finally {
                    collectFirst.cancel()
                }
            }
        }
}
