package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.api.generated.HistoryCatchUp
import ai.okou.android.api.generated.HistoryRows
import ai.okou.android.historyEventWire
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryEventDecodingTest {
    @Test
    fun archivePageAndWarmingPreserveTheSameRecapAndUnknownFields() {
        val recap =
            """{"version":1,"name":"Digest","displayName":null,"recap":{"steps":[{"title":"Fetch"}],"outputs":[],"mermaid":"flowchart LR; A-->B"}}"""
        val message = JsonPrimitive("```workflow-recap\n$recap\n```")
        val wire =
            historyEventWire(
                payload =
                    """{"content":$message,"extra":[null,{"label":"☕","id":12345678901234567890123456}]}""",
            )
        val archive = readHistoryNdjson("$wire\n".byteInputStream())
        val page =
            Json.decodeFromString<HistoryRows>(
                    """{"rows":[$wire],"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37},"hasMore":true}""",
                )
                .toHistoryPage()
        val batch =
            Json.decodeFromString<HistoryCatchUp>(
                    """{"events":{"$CHAT_PERSONAL":[$wire]},"notFoundThreads":["$CHAT_IN_PROJECT"]}""",
                )
                .toHistoryBatch()
        batch.validate(mapOf(CHAT_PERSONAL to HistoryCursor(), CHAT_IN_PROJECT to HistoryCursor()))

        assertEquals(HistoryCursor(HISTORY_LAST_EVENT, 37), page.cursor)
        assertTrue(page.hasMore)
        assertEquals(listOf(CHAT_IN_PROJECT), batch.notFoundThreads)
        val raw = Json.parseToJsonElement(wire).jsonObject
        for (events in listOf(archive, page.rows, batch.events.getValue(CHAT_PERSONAL))) {
            val row = events.single()
            assertEquals("Digest", row.workflowRecap?.title)
            assertEquals(raw, Json.parseToJsonElement(row.archiveJson()))
        }
    }

    @Test
    fun emptyPageKeepsTheZeroCursor() {
        val page =
            Json.decodeFromString<HistoryRows>(
                    """{"rows":[],"cursor":{"lastEventId":null,"lastSeqId":0},"hasMore":false}""",
                )
                .toHistoryPage()
        assertEquals(HistoryPage(emptyList(), HistoryCursor(), false), page)
    }
}
