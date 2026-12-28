package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.testHistoryEvent

fun historyPage(vararg events: HistoryEvent): HistoryPage =
    HistoryPage(events.toList(), HistoryCursor(events.last().id, events.last().seqId), false)

fun emptyHistoryPage(cursor: HistoryCursor) = HistoryPage(emptyList(), cursor, false)

fun singlePageRowsRead(
    eventFor: (String) -> HistoryEvent,
): suspend (String, HistoryCursor) -> HistoryPage = { id, cursor ->
    if (cursor.seqId == 0L) historyPage(eventFor(id)) else emptyHistoryPage(cursor)
}

class TestHistoryService(
    private val onSnapshot: suspend (String) -> HistorySnapshot = {
        throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)
    },
    var rowsRead: suspend (String, HistoryCursor) -> HistoryPage = singlePageRowsRead {
        testHistoryEvent(thread = it)
    },
    var onThreadDetail: suspend (String) -> ThreadDetail = { ThreadDetail(null) },
    private val onSuggestFollowup: suspend (String, String) -> ConversationFollowup? = { _, _ ->
        null
    },
) : ConversationHistoryService {
    val requested = mutableListOf<HistoryCursor>()
    val readBoundaries = mutableListOf<String?>()
    var threadStatus: Int? = null
    val markCount
        get() = readBoundaries.size

    var beforeMarkRead: suspend TestHistoryService.() -> Unit = {}

    override suspend fun threadDetail(threadId: String): ThreadDetail {
        threadStatus?.let { throw ApiFailure.Http(it, null, null, null) }
        return onThreadDetail(threadId)
    }

    override suspend fun historySnapshot(threadId: String): HistorySnapshot {
        threadStatus?.let { throw ApiFailure.Http(it, "CHAT_THREAD_NOT_FOUND", null, null) }
        return onSnapshot(threadId)
    }

    override suspend fun historyArchive(url: String): List<HistoryEvent> =
        error("Unexpected history archive")

    override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
        threadStatus?.let { throw ApiFailure.Http(it, "CHAT_THREAD_NOT_FOUND", null, null) }
        requested += cursor
        return rowsRead(threadId, cursor)
    }

    override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
        readBoundaries += throughEventId
        beforeMarkRead()
        return ReadState(CHAT_DATE)
    }

    override suspend fun suggestFollowup(threadId: String, userEventId: String) =
        onSuggestFollowup(threadId, userEventId)
}
