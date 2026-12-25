package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class HistoryEventDecodingTest {
    @Test
    fun archivePageAndWarmingPreserveTheSameRecapAndUnknownFields() {
        val recap =
            """{"version":1,"name":"Digest","displayName":null,"recap":{"steps":[{"title":"Fetch"}],"outputs":[],"mermaid":"flowchart LR; A-->B"}}"""
        val message = JsonPrimitive("```workflow-recap\n$recap\n```")
        val jsonText =
            """{"content":$message,"extra":[null,{"label":"☕","id":12345678901234567890123456}]}"""
        val wire = historyEventWire(payload = jsonText)
        val archive = readHistoryNdjson("$wire\n".byteInputStream())
        val source =
            """{"rows":[$wire],"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37},"hasMore":true}"""
        val page = Json.decodeFromString<HistoryRows>(source).toHistoryPage()
        val payload =
            """{"events":{"$CHAT_PERSONAL":[$wire]},"notFoundThreads":["$CHAT_IN_PROJECT"]}"""
        val batch = Json.decodeFromString<HistoryCatchUp>(payload).toHistoryBatch()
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
        val jsonText = """{"rows":[],"cursor":{"lastEventId":null,"lastSeqId":0},"hasMore":false}"""
        val page = Json.decodeFromString<HistoryRows>(jsonText).toHistoryPage()
        assertEquals(HistoryPage(emptyList(), HistoryCursor(), false), page)
    }
}
