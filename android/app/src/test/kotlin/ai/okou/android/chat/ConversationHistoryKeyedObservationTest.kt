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

    private inner class KeyedHistory(
        val scope: TestScope,
        val model: ConversationHistoryModel,
        val lease: ChatCacheStore.Lease,
    ) {
        private val collectors = mutableListOf<Job>()

        fun observeStates(threadId: String): Pair<MutableList<ConversationUiState>, Job> {
            val states = mutableListOf<ConversationUiState>()
            val job =
                scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                    model.observe(threadId).collect { states += it }
                }
            collectors += job
            return states to job
        }

        fun observe(threadId: String): MutableList<ConversationUiState> =
            observeStates(threadId).first

        suspend fun openReady(threadId: String) {
            model.open(thread(threadId))
            model.observe(threadId).first { it.phase == HistoryPhase.Ready }
        }

        fun runCurrent() = scope.runCurrent()

        fun cancelAll() = collectors.forEach(Job::cancel)
    }

    private fun withKeyedHistory(
        service: Service = Service(),
        block: suspend KeyedHistory.() -> Unit,
    ) =
        runTest(timeout = 15.seconds) {
            withHistoryModel(service) { model, lease ->
                val env = KeyedHistory(this, model, lease)
                try {
                    env.block()
                } finally {
                    env.cancelAll()
                }
            }
        }

    @Test
    fun concurrentObserversRetainInactiveTimelineWithoutExtraReads() {
        val readThreads = mutableListOf<String>()
        withKeyedHistory(replyService(readThreads = readThreads)) {
            val firstStates = observe(CHAT_PERSONAL)
            val secondStates = observe(CHAT_IN_PROJECT)
            // Passive observation never triggers fetches.
            runCurrent()
            assertTrue(readThreads.isEmpty())
            assertEquals(HistoryPhase.Loading, secondStates.last().phase)

            openReady(CHAT_PERSONAL)
            assertEquals(setOf(CHAT_PERSONAL), readThreads.toSet())
            val readsAfterFirst = readThreads.size
            assertEquals(HistoryPhase.Loading, secondStates.last().phase)

            openReady(CHAT_IN_PROJECT)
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
            assertEquals(setOf(CHAT_IN_PROJECT), readThreads.drop(readsAfterFirst).toSet())
        }
    }

    @Test
    fun inactiveThreadAccessLossAndDeletionNotifyMountedObserversWithoutDisturbingActiveThread() {
        val readThreads = mutableListOf<String>()
        val thirdId = UUID(0, 3).toString()
        withKeyedHistory(replyService(readThreads = readThreads)) {
            openReady(CHAT_PERSONAL)
            openReady(CHAT_IN_PROJECT)
            openReady(thirdId)
            val readsBeforeEviction = readThreads.size

            val firstStates = observe(CHAT_PERSONAL)
            val secondStates = observe(CHAT_IN_PROJECT)
            val thirdStates = observe(thirdId)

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
            assertEquals(setOf(CHAT_PERSONAL, CHAT_IN_PROJECT), model.unavailableThreads.value)
            assertEquals(HistoryPhase.Ready, thirdStates.last().phase)
            assertEquals(thirdId, model.uiState.value.thread?.id)
            assertEquals(readsBeforeEviction, readThreads.size)

            // Reopening a recovered thread restores it and clears only that thread from
            // unavailableThreads.
            openReady(CHAT_PERSONAL)
            assertFalse(CHAT_PERSONAL in model.unavailableThreads.value)
            assertTrue(CHAT_IN_PROJECT in model.unavailableThreads.value)
        }
    }

    @Test
    fun resubscribingAfterStopReflectsEvictionWhileUnsubscribed() = withKeyedHistory {
        val (firstCollect, job) = observeStates(CHAT_PERSONAL)
        openReady(CHAT_PERSONAL)
        assertEquals(HistoryPhase.Ready, firstCollect.last().phase)
        job.cancel()

        // Switch active chat and evict CHAT_PERSONAL while unsubscribed.
        openReady(CHAT_IN_PROJECT)
        model.denyWarmRead(lease.warmBaselineFor(CHAT_PERSONAL))
        runCurrent()

        // Re-subscribing after ON_STOP -> ON_START must immediately reflect Missing.
        assertEquals(HistoryPhase.Missing, model.observe(CHAT_PERSONAL).value.phase)
        val secondCollect = observe(CHAT_PERSONAL)
        assertEquals(HistoryPhase.Missing, secondCollect.last().phase)
        assertNull(secondCollect.last().transcript)
    }

    @Test
    fun passiveObservationRespectsRecentBudgetAndCloseClearsMountedObservers() {
        val service = Service()
        withKeyedHistory(service) {
            val ids = (1..5).map { UUID(0, it.toLong()).toString() }
            for (id in ids) openReady(id)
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

            val activeStates = observe(ids.last())
            val beforeCloseGeneration = activeStates.last().generation
            model.close()
            runCurrent()

            assertNull(activeStates.last().thread)
            assertNull(activeStates.last().transcript)
            assertTrue(activeStates.last().generation > beforeCloseGeneration)
            assertTrue(model.unavailableThreads.value.isEmpty())
        }
    }

    @Test
    fun switchingAwayFromInitialReadFailurePreservesInitialReadFailedForInactiveObserver() =
        withKeyedHistory(replyService(failThreadId = CHAT_PERSONAL)) {
            val firstStates = observe(CHAT_PERSONAL)
            model.open(thread(CHAT_PERSONAL))
            model.observe(CHAT_PERSONAL).first { it.phase == HistoryPhase.Failed }
            assertTrue(firstStates.last().initialReadFailed)

            openReady(CHAT_IN_PROJECT)
            runCurrent()

            assertEquals(HistoryPhase.Failed, firstStates.last().phase)
            assertTrue(firstStates.last().initialReadFailed)
        }
}
