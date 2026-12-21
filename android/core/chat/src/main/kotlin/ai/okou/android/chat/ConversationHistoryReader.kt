package ai.okou.android.chat

import ai.okou.android.api.generated.HistoryRows
import ai.okou.android.api.generated.HistoryRowsCursorVariant1
import ai.okou.android.api.generated.HistoryRowsCursorVariant2
import ai.okou.android.api.generated.HistorySnapshot
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

interface ConversationHistoryReader {
    suspend fun historySnapshot(threadId: String): HistorySnapshot

    suspend fun historyArchive(url: String): List<HistoryEvent>

    suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage
}

data class HistoryPage(
    val rows: List<HistoryEvent>,
    val cursor: HistoryCursor,
    val hasMore: Boolean,
)

fun HistoryRows.toHistoryPage(): HistoryPage {
    val next =
        when (val value = cursor) {
            is HistoryRowsCursorVariant1 -> HistoryCursor()
            is HistoryRowsCursorVariant2 -> HistoryCursor(value.lastEventId, value.lastSeqId)
        }
    return HistoryPage(rows.decodeHistoryEvents(), next, hasMore)
}

// Re-encoding the decoded event maps can round numbers in unknown payload fields.
internal fun List<Map<String, JsonElement>>.decodeHistoryEvents() = map {
    HistoryEvent.decode(JsonObject(it))
}
