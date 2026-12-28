package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.chat.ConversationFollowup as Followup
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationFollowupCacheTest {
    @Test
    fun followupCacheEvictsTheLeastRecentlyUsedThread() = runTest {
        val requests = mutableListOf<String>()
        val service = TestHistoryService { threadId, _ ->
            requests += threadId
            Followup("Review next steps", ConversationFollowupKind.Talk)
        }
        withHistoryModel(service) { model ->
            suspend fun show(index: Int) {
                val id = UUID(0, index.toLong()).toString()
                model.openReady(id)
                val visit = model.beginCurrentVisit(id)
                visit.showFollowup("event")
                visit.followup.first { it?.followup != null }
                model.endVisit(visit)
            }
            for (index in 1..16) show(index)
            val first = requests.first()
            val second = requests[1]
            show(1)
            show(17)
            show(1)
            show(2)
            assertEquals(18, requests.size)
            assertEquals(1, requests.count { it == first })
            assertEquals(2, requests.count { it == second })
        }
    }

    @Test
    fun cachesSuggestionsByChatAndEventAndEvictsOnlyTheDeniedChat() = runTest {
        val requests = mutableListOf<Pair<String, String>>()
        val service = TestHistoryService { threadId, userEventId ->
            requests += threadId to userEventId
            Followup(
                "Follow up in $threadId on $userEventId",
                ConversationFollowupKind.Talk,
            )
        }
        suspend fun HistoryModel.show(threadId: String, event: String) {
            openReady(threadId)
            val visit = beginCurrentVisit(threadId)
            visit.showFollowup(event)
            val result = visit.followup.first { it != null }
            assertEquals("Follow up in $threadId on $event", result?.followup?.prompt)
            endVisit(visit)
        }
        withHistoryModel(service) { model ->
            model.show(CHAT_PERSONAL, "event-1")
            model.show(CHAT_IN_PROJECT, "event-1")
            advanceTimeBy(660_000)
            model.show(CHAT_PERSONAL, "event-1")
            assertEquals(listOf(CHAT_PERSONAL to "event-1", CHAT_IN_PROJECT to "event-1"), requests)

            model.show(CHAT_PERSONAL, "event-2")
            val visit = model.beginCurrentVisit()
            visit.showFollowup("event-2")
            assertNotNull(visit.followup.value?.followup)
            service.threadStatus = 403
            model.refresh()
            model.awaitPhase(HistoryPhase.Missing)
            assertNull(visit.followup.value)
            model.endVisit(visit)

            service.threadStatus = null
            model.refresh()
            model.show(CHAT_PERSONAL, "event-2")
            model.show(CHAT_IN_PROJECT, "event-1")
            val expectedList = listOf(CHAT_PERSONAL to "event-2", CHAT_PERSONAL to "event-2")
            assertEquals(expectedList, requests.drop(2))
        }
    }

    @Test
    fun reentryRetriesEmptyAndFailedSuggestionsUntilOneIsAvailable() = runTest {
        val event = "event-1"
        val suggestion = Followup("Draft a checklist", ConversationFollowupKind.Talk)
        var requests = 0
        val service =
            TestHistoryService(
                onSuggestFollowup = { _, _ ->
                    when (++requests) {
                        1 -> null
                        2 -> throw IOException("Follow-up request failed")
                        else -> suggestion
                    }
                },
            )
        withHistoryModel(service) { model ->
            model.openReady()
            for (expected in listOf(null, null, suggestion, suggestion)) {
                val visit = model.beginCurrentVisit()
                visit.showFollowup(event)
                val result = ConversationFollowupResult(event, expected)
                assertEquals(result, visit.followup.first { it != null })
                model.endVisit(visit)
            }
            assertEquals(3, requests)
        }
    }
}
