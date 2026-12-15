package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
    @Test
    fun concurrentObserversRetainInactiveTimelineWithoutExtraReads() =
        runTest(timeout = 15.seconds) {
            val readThreads = mutableListOf<String>()
            val service =
                Service().apply {
                    rowsRead = { threadId, cursor ->
                        readThreads += threadId
                        if (cursor.seqId == 0L) {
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
            val lease = cache().open(identity) { true }
            val model =
                ConversationHistoryModel(
                    service,
                    lease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    StandardTestDispatcher(testScheduler),
                )
            try {
                val firstStates = mutableListOf<ConversationUiState>()
                val secondStates = mutableListOf<ConversationUiState>()
                val collectFirst =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        model.observe(CHAT_PERSONAL).collect { firstStates += it }
                    }
                val collectSecond =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        model.observe(CHAT_IN_PROJECT).collect { secondStates += it }
                    }
                try {
                    // Passive observation never triggers fetches.
                    runCurrent()
                    assertTrue(readThreads.isEmpty())
                    assertEquals(HistoryPhase.Loading, secondStates.last().phase)

                    model.open(thread(CHAT_PERSONAL))
                    model.observe(CHAT_PERSONAL).first { it.phase == HistoryPhase.Ready }
                    assertEquals(setOf(CHAT_PERSONAL), readThreads.toSet())
                    val readsAfterFirst = readThreads.size
                    assertEquals(HistoryPhase.Loading, secondStates.last().phase)

                    model.open(thread(CHAT_IN_PROJECT))
                    model.observe(CHAT_IN_PROJECT).first { it.phase == HistoryPhase.Ready }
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
            } finally {
                model.close()
                lease.close()
            }
        }

    @Test
    fun inactiveThreadAccessLossAndDeletionNotifyMountedObserversWithoutDisturbingActiveThread() =
        runTest(timeout = 15.seconds) {
            val readThreads = mutableListOf<String>()
            val service =
                Service().apply {
                    rowsRead = { threadId, cursor ->
                        readThreads += threadId
                        if (cursor.seqId == 0L) {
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
            val lease = cache().open(identity) { true }
            val model =
                ConversationHistoryModel(
                    service,
                    lease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    StandardTestDispatcher(testScheduler),
                )
            val thirdId = UUID(0, 3).toString()
            try {
                model.open(thread(CHAT_PERSONAL))
                model.observe(CHAT_PERSONAL).first { it.phase == HistoryPhase.Ready }
                model.open(thread(CHAT_IN_PROJECT))
                model.observe(CHAT_IN_PROJECT).first { it.phase == HistoryPhase.Ready }
                model.open(thread(thirdId))
                model.observe(thirdId).first { it.phase == HistoryPhase.Ready }
                val readsBeforeEviction = readThreads.size

                val firstStates = mutableListOf<ConversationUiState>()
                val secondStates = mutableListOf<ConversationUiState>()
                val thirdStates = mutableListOf<ConversationUiState>()
                val collectFirst =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        model.observe(CHAT_PERSONAL).collect { firstStates += it }
                    }
                val collectSecond =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        model.observe(CHAT_IN_PROJECT).collect { secondStates += it }
                    }
                val collectThird =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        model.observe(thirdId).collect { thirdStates += it }
                    }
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
                    model.open(thread(CHAT_PERSONAL))
                    model.observe(CHAT_PERSONAL).first { it.phase == HistoryPhase.Ready }
                    assertFalse(CHAT_PERSONAL in model.unavailableThreads.value)
                    assertTrue(CHAT_IN_PROJECT in model.unavailableThreads.value)
                } finally {
                    collectFirst.cancel()
                    collectSecond.cancel()
                    collectThird.cancel()
                }
            } finally {
                model.close()
                lease.close()
            }
        }

    @Test
    fun resubscribingAfterStopReflectsEvictionWhileUnsubscribed() =
        runTest(timeout = 15.seconds) {
            val service = Service()
            val lease = cache().open(identity) { true }
            val model =
                ConversationHistoryModel(
                    service,
                    lease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    StandardTestDispatcher(testScheduler),
                )
            try {
                val firstCollect = mutableListOf<ConversationUiState>()
                val job =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        model.observe(CHAT_PERSONAL).collect { firstCollect += it }
                    }
                model.open(thread(CHAT_PERSONAL))
                model.observe(CHAT_PERSONAL).first { it.phase == HistoryPhase.Ready }
                assertEquals(HistoryPhase.Ready, firstCollect.last().phase)
                job.cancel()

                // Switch active chat and evict CHAT_PERSONAL while unsubscribed.
                model.open(thread(CHAT_IN_PROJECT))
                model.observe(CHAT_IN_PROJECT).first { it.phase == HistoryPhase.Ready }
                model.denyWarmRead(lease.warmBaselineFor(CHAT_PERSONAL))
                runCurrent()

                // Re-subscribing after ON_STOP -> ON_START must immediately reflect Missing.
                assertEquals(HistoryPhase.Missing, model.observe(CHAT_PERSONAL).value.phase)
                val secondCollect = mutableListOf<ConversationUiState>()
                val resumedJob =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        model.observe(CHAT_PERSONAL).collect { secondCollect += it }
                    }
                try {
                    assertEquals(HistoryPhase.Missing, secondCollect.last().phase)
                    assertNull(secondCollect.last().transcript)
                } finally {
                    resumedJob.cancel()
                }
            } finally {
                model.close()
                lease.close()
            }
        }

    @Test
    fun passiveObservationRespectsRecentBudgetAndCloseClearsMountedObservers() =
        runTest(timeout = 15.seconds) {
            val service = Service()
            val lease = cache().open(identity) { true }
            val model =
                ConversationHistoryModel(
                    service,
                    lease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    StandardTestDispatcher(testScheduler),
                )
            try {
                val ids = (1..5).map { UUID(0, it.toLong()).toString() }
                for (id in ids) {
                    model.open(thread(id))
                    model.observe(id).first { it.phase == HistoryPhase.Ready }
                }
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

                val activeStates = mutableListOf<ConversationUiState>()
                val job =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        model.observe(ids.last()).collect { activeStates += it }
                    }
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
            } finally {
                model.close()
                lease.close()
            }
        }

    @Test
    fun switchingAwayFromInitialReadFailurePreservesInitialReadFailedForInactiveObserver() =
        runTest(timeout = 15.seconds) {
            val service =
                Service().apply {
                    rowsRead = { threadId, cursor ->
                        if (threadId == CHAT_PERSONAL) {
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
            val lease = cache().open(identity) { true }
            val model =
                ConversationHistoryModel(
                    service,
                    lease,
                    backgroundScope,
                    { true },
                    {},
                    {},
                    StandardTestDispatcher(testScheduler),
                )
            try {
                val firstStates = mutableListOf<ConversationUiState>()
                val collectFirst =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        model.observe(CHAT_PERSONAL).collect { firstStates += it }
                    }
                try {
                    model.open(thread(CHAT_PERSONAL))
                    model.observe(CHAT_PERSONAL).first { it.phase == HistoryPhase.Failed }
                    assertTrue(firstStates.last().initialReadFailed)

                    model.open(thread(CHAT_IN_PROJECT))
                    model.observe(CHAT_IN_PROJECT).first { it.phase == HistoryPhase.Ready }
                    runCurrent()

                    assertEquals(HistoryPhase.Failed, firstStates.last().phase)
                    assertTrue(firstStates.last().initialReadFailed)
                } finally {
                    collectFirst.cancel()
                }
            } finally {
                model.close()
                lease.close()
            }
        }
}
