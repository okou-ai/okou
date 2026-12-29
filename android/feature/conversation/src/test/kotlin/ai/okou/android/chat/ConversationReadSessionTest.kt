package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.expectAfter
import ai.okou.android.runStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationReadSessionTest {
    @Test
    fun refreshesOneVisibleRunAndCancelsItsRequestOnReplacement() {
        val requests = mutableListOf<Pair<String, String>>()
        val firstRunRefresh = CompletableDeferred<String>()
        var firstRunCancelled = false
        readSessionTest(
            onSummarizeRunActivity = { threadId, runId ->
                requests += threadId to runId
                if (runId == "run-a" && requests.size == 2) {
                    try {
                        firstRunRefresh.await()
                    } finally {
                        firstRunCancelled = true
                    }
                } else {
                    "Activity from $runId"
                }
            },
        ) { visit ->
            runStep { visit.showRunActivity("run-a") }
            assertEquals(RunActivityText("run-a", "Activity from run-a"), visit.activityText.value)
            visit.showRunActivity("run-a")
            advanceTimeBy(14_999)
            assertEquals(listOf(CHAT_PERSONAL to "run-a"), requests)
            expectAfter(1) { assertEquals(2, requests.size) }

            runStep { visit.showRunActivity("run-b") }
            assertTrue(firstRunCancelled)
            firstRunRefresh.complete("Old run")
            assertEquals(RunActivityText("run-b", "Activity from run-b"), visit.activityText.value)

            visit.showRunActivity(null)
            advanceTimeBy(30_000)
            assertNull(visit.activityText.value)
            assertEquals(listOf("run-a", "run-a", "run-b"), requests.map { it.second })
        }
    }

    @Test
    fun requestsTheFollowupOnceForEachNewCompletedInputKey() {
        val requests = mutableListOf<String>()
        val firstKey = CompletableDeferred<ConversationFollowup?>()
        readSessionTest(
            onSuggestFollowup = { _, userEventId ->
                requests += userEventId
                if (userEventId == "input-a") firstKey.await()
                else ConversationFollowup("Next after $userEventId", ConversationFollowupKind.Talk)
            },
        ) { visit ->
            runStep { visit.showFollowup("input-a") }
            runStep { visit.showFollowup("input-b") }
            firstKey.complete(ConversationFollowup("Older key", ConversationFollowupKind.Talk))
            runCurrent()
            val conversationFollowup =
                ConversationFollowup("Next after input-b", ConversationFollowupKind.Talk)
            val current = ConversationFollowupResult("input-b", conversationFollowup)
            assertEquals(current, visit.followup.value)

            // A new message clears the key without discarding the resolved suggestion.
            visit.showFollowup(null)
            runStep { visit.showFollowup("input-b") }
            assertEquals(current, visit.followup.value)
            assertEquals(listOf("input-a", "input-b"), requests)
        }
    }

    private fun readSessionTest(
        onSummarizeRunActivity: suspend (String, String) -> String = { _, _ ->
            error("Unexpected activity summary")
        },
        onSuggestFollowup: suspend (String, String) -> ConversationFollowup? = { _, _ ->
            error("Unexpected followup")
        },
        block: suspend TestScope.(ConversationReadSession) -> Unit,
    ) = runTest {
        val service =
            object : ConversationHistoryService {
                override suspend fun historySnapshot(threadId: String) = error("Unexpected read")

                override suspend fun historyArchive(url: String) = error("Unexpected read")

                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    error("Unexpected read")

                override suspend fun threadDetail(threadId: String) = error("Unexpected read")

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    error("Unexpected write")

                override suspend fun summarizeRunActivity(threadId: String, runId: String) =
                    onSummarizeRunActivity(threadId, runId)

                override suspend fun suggestFollowup(threadId: String, userEventId: String) =
                    onSuggestFollowup(threadId, userEventId)
            }
        val visit =
            ConversationReadSession(
                CHAT_PERSONAL,
                service,
                backgroundScope,
                { true },
                { null },
                { throw it },
                {},
                ChatReadCoordinator(),
                markRead = { id, _ ->
                    service.markRead(id)
                    true
                },
            )
        try {
            block(visit)
        } finally {
            visit.close()
        }
    }
}
