package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.chat.ConversationFollowup as Followup
import ai.okou.android.chat.ConversationHistoryModel as HistoryModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationFollowupCacheTest {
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
}
