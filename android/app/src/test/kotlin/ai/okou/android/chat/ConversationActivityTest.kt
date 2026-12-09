package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationActivityTest {
    @Test
    fun refreshesOneVisibleRunAndCancelsItsRequestOnReplacement() = runTest {
        val requests = mutableListOf<Pair<String, String>>()
        val firstRunRefresh = CompletableDeferred<String>()
        var firstRunCancelled = false
        val service =
            object : ConversationHistoryService {
                override suspend fun historySnapshot(threadId: String) = error("Unexpected read")

                override suspend fun historyArchive(url: String) = error("Unexpected read")

                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    error("Unexpected read")

                override suspend fun threadDetail(threadId: String) = error("Unexpected read")

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    error("Unexpected write")

                override suspend fun summarizeRunActivity(threadId: String, runId: String): String {
                    requests += threadId to runId
                    if (runId == "run-a" && requests.size == 2) {
                        try {
                            return firstRunRefresh.await()
                        } finally {
                            firstRunCancelled = true
                        }
                    }
                    return "Activity from $runId"
                }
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
                { null },
                markRead = { id, _ ->
                    service.markRead(id)
                    true
                },
            )
        try {
            visit.showRunActivity("run-a")
            runCurrent()
            assertEquals(RunActivityText("run-a", "Activity from run-a"), visit.activityText.value)
            visit.showRunActivity("run-a")
            advanceTimeBy(14_999)
            assertEquals(listOf(CHAT_PERSONAL to "run-a"), requests)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, requests.size)

            visit.showRunActivity("run-b")
            runCurrent()
            assertTrue(firstRunCancelled)
            firstRunRefresh.complete("Old run")
            assertEquals(RunActivityText("run-b", "Activity from run-b"), visit.activityText.value)

            visit.showRunActivity(null)
            advanceTimeBy(30_000)
            assertNull(visit.activityText.value)
            assertEquals(listOf("run-a", "run-a", "run-b"), requests.map { it.second })
        } finally {
            visit.close()
        }
    }

    @Test
    fun requestsTheFollowupOnceForEachNewCompletedInputKey() = runTest {
        val requests = mutableListOf<String>()
        val firstKey = CompletableDeferred<ConversationFollowup?>()
        val service =
            object : ConversationHistoryService {
                override suspend fun historySnapshot(threadId: String) = error("Unexpected read")

                override suspend fun historyArchive(url: String) = error("Unexpected read")

                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    error("Unexpected read")

                override suspend fun threadDetail(threadId: String) = error("Unexpected read")

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    error("Unexpected write")

                override suspend fun suggestFollowup(
                    threadId: String,
                    userEventId: String,
                ): ConversationFollowup? {
                    requests += userEventId
                    if (userEventId == "input-a") return firstKey.await()
                    return ConversationFollowup(
                        "Next after $userEventId",
                        ConversationFollowupKind.Talk,
                    )
                }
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
                { null },
                markRead = { id, _ ->
                    service.markRead(id)
                    true
                },
            )
        try {
            visit.showFollowup("input-a")
            runCurrent()
            visit.showFollowup("input-b")
            runCurrent()
            firstKey.complete(ConversationFollowup("Older key", ConversationFollowupKind.Talk))
            runCurrent()
            val current =
                ConversationFollowupResult(
                    "input-b",
                    ConversationFollowup("Next after input-b", ConversationFollowupKind.Talk),
                )
            assertEquals(current, visit.followup.value)

            // A new message clears the key without discarding the resolved suggestion.
            visit.showFollowup(null)
            visit.showFollowup("input-b")
            runCurrent()
            assertEquals(current, visit.followup.value)
            assertEquals(listOf("input-a", "input-b"), requests)
        } finally {
            visit.close()
        }
    }

    @Test
    fun workflowOverlayStaysOpenWhenItsComposerResizesOrAnOlderComposerDisposes() {
        val overlay = ComposerWorkflowOverlay()
        val first = Any()
        val second = Any()
        val bounds = Rect(20f, 200f, 380f, 260f)

        assertFalse(overlay.open)
        overlay.register(first, bounds) {}
        assertTrue(overlay.open)
        overlay.register(second, bounds) {}
        overlay.updateComposerBounds(second, Rect(20f, 180f, 380f, 260f))
        overlay.unregister(first)
        assertTrue(overlay.open)
        overlay.unregister(second)
        assertFalse(overlay.open)
    }
}
