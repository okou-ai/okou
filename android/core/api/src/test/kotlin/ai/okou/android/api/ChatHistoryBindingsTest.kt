package ai.okou.android.api

import ai.okou.android.api.generated.CanonicalZero
import ai.okou.android.api.generated.HistoryRows
import ai.okou.android.api.generated.HistoryRowsCursorVariant1
import ai.okou.android.api.generated.HistoryRowsCursorVariant2
import ai.okou.android.api.generated.HistoryRowsQuery
import ai.okou.android.api.generated.HistoryRowsQueryVariant1
import ai.okou.android.api.generated.HistoryRowsQueryVariant2
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.HistorySnapshotVariant1
import ai.okou.android.api.generated.HistorySnapshotVariant2
import ai.okou.android.api.generated.historyRows
import ai.okou.android.api.generated.toQueryParameters
import ai.okou.android.api.historyfixtures.CanonicalOptionalJson
import ai.okou.android.api.historyfixtures.RawHistoryRow
import ai.okou.android.api.historyfixtures.RawHistoryRowVariant1
import ai.okou.android.api.historyfixtures.RawHistoryRowVariant2
import ai.okou.android.api.historyfixtures.RawHistoryRowVariant3
import ai.okou.android.requireRequest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

/** Actual canonical schemas compiled and exercised through native codecs and HTTP. */
class ChatHistoryBindingsTest {
    private val fixture = CanonicalBindingsFixture("/api-bindings/chat-history.json")
    private val json
        get() = fixture.json

    private val threadId = "11111111-1111-4111-8111-111111111111"
    private val eventId = "44444444-4444-4444-8444-444444444444"

    @Test
    fun pairedSnapshotAndPageCursorsPreserveLiteralZeroAndPositiveProgress() {
        val cold =
            json.decodeFromJsonElement<HistorySnapshot>(fixture.wire("snapshotEmpty"))
                as HistorySnapshotVariant1
        assertSame(CanonicalZero, cold.lastSeqId)
        assertSame(JsonNull, cold.lastEventId)
        val warm =
            json.decodeFromJsonElement<HistorySnapshot>(fixture.wire("snapshotWarm"))
                as HistorySnapshotVariant2
        assertEquals(37L, warm.lastSeqId)
        assertEquals(eventId, warm.lastEventId)
        assertEquals(
            fixture.wire("snapshotEmpty"),
            json.encodeToJsonElement<HistorySnapshot>(cold),
        )
        assertEquals(
            fixture.wire("snapshotWarm"),
            json.encodeToJsonElement<HistorySnapshot>(warm),
        )
        val page = json.decodeFromJsonElement<HistoryRows>(fixture.wire("page"))
        assertEquals(37L, (page.cursor as HistoryRowsCursorVariant2).lastSeqId)
        assertFalse(page.hasMore)
        assertEquals(fixture.wire("page"), json.encodeToJsonElement(page))
        val empty = json.decodeFromJsonElement<HistoryRows>(fixture.wire("pageEmpty"))
        assertSame(CanonicalZero, (empty.cursor as HistoryRowsCursorVariant1).lastSeqId)
        assertEquals(fixture.wire("pageEmpty"), json.encodeToJsonElement(empty))

        val base = fixture.wire("snapshotWarm").jsonObject
        for (invalid in
            listOf(
                JsonObject(base - "lastEventId"),
                JsonObject(base + ("lastEventId" to JsonNull)),
                JsonObject(base + ("lastSeqId" to JsonPrimitive(0))),
                JsonObject(base + ("lastSeqId" to JsonPrimitive(-1))),
                JsonObject(
                    fixture.wire("snapshotEmpty").jsonObject + ("lastSeqId" to JsonPrimitive("0")),
                ),
            )) fixture.assertDecodeFails<HistorySnapshot>(invalid)
    }

    @Test
    fun rawRowsKeepTypedVariantsAndOpaquePayloadIncludingExplicitNull() {
        val rows = fixture.wire("page").jsonObject.getValue("rows").jsonArray
        val input = json.decodeFromJsonElement<RawHistoryRow>(rows[0]) as RawHistoryRowVariant2
        val output = json.decodeFromJsonElement<RawHistoryRow>(rows[1]) as RawHistoryRowVariant3
        val failed = json.decodeFromJsonElement<RawHistoryRow>(rows[2]) as RawHistoryRowVariant1
        val revoked = json.decodeFromJsonElement<RawHistoryRow>(rows[3]) as RawHistoryRowVariant3
        val usage = json.decodeFromJsonElement<RawHistoryRow>(rows[4]) as RawHistoryRowVariant3
        assertEquals(
            listOf(17L, 23L, 29L, 32L, 37L),
            listOf(input.seqId, output.seqId, failed.seqId, revoked.seqId, usage.seqId),
        )
        assertEquals(
            rows[0].jsonObject.getValue("payload").jsonObject.getValue("userMessage"),
            (input.payload!!.userMessage as CanonicalOptionalJson.Present).value,
        )
        assertSame(CanonicalOptionalJson.Absent, input.payload.usage)
        assertSame(JsonNull, (output.payload!!.userMessage as CanonicalOptionalJson.Present).value)
        assertEquals("runner_failed", failed.failureReason)
        assertEquals("input", revoked.revokesEventId)
        assertNull(revoked.payload)
        assertEquals(eventId, usage.id)
        assertEquals(
            rows[4].jsonObject.getValue("payload").jsonObject.getValue("usage"),
            (usage.payload!!.usage as CanonicalOptionalJson.Present).value,
        )
        for (row in rows) assertEquals(
            row,
            json.encodeToJsonElement<RawHistoryRow>(json.decodeFromJsonElement<RawHistoryRow>(row)),
        )
        val explicitNullUsage =
            JsonObject(rows[4].jsonObject + ("payload" to JsonObject(mapOf("usage" to JsonNull))))
        assertEquals(
            explicitNullUsage,
            json.encodeToJsonElement<RawHistoryRow>(
                json.decodeFromJsonElement<RawHistoryRow>(explicitNullUsage),
            ),
        )
    }

    @Test
    fun prohibitedFieldsAndUnknownDiscriminatorsFailWithPayloadFreeSelectorErrors() {
        val rows = fixture.wire("page").jsonObject.getValue("rows").jsonArray
        val privateValue = "private-payload-marker"
        for (row in listOf(rows[0], rows[1])) {
            for (forbidden in listOf(JsonNull, JsonPrimitive(privateValue))) {
                val error =
                    fixture.assertDecodeFails<RawHistoryRow>(
                        JsonObject(row.jsonObject + ("failureReason" to forbidden)),
                    )
                assertFalse(error.message.orEmpty().contains(privateValue))
            }
        }
        val error =
            fixture.assertDecodeFails<RawHistoryRow>(
                JsonObject(rows[1].jsonObject + ("eventType" to JsonPrimitive(privateValue))),
            )
        assertFalse(error.message.orEmpty().contains(privateValue))
        fixture.assertDecodeFails<RawHistoryRow>(JsonObject(rows[0].jsonObject - "contextType"))
    }

    @Test
    fun typedQueriesKeepCanonicalColdAndWarmBranchesAndValidateBeforeSending() {
        val cold =
            json.decodeFromJsonElement<HistoryRowsQuery>(fixture.wire("queryCold"))
                as HistoryRowsQueryVariant1
        val warm =
            json.decodeFromJsonElement<HistoryRowsQuery>(fixture.wire("queryWarm"))
                as HistoryRowsQueryVariant2
        assertEquals(mapOf("sinceSeqId" to "0", "limit" to "50.0"), cold.toQueryParameters())
        assertEquals(
            mapOf("sinceSeqId" to "37", "sinceEventId" to eventId, "limit" to "12.5"),
            warm.toQueryParameters(),
        )
        assertEquals(
            cold,
            json.decodeFromJsonElement<HistoryRowsQuery>(
                json.encodeToJsonElement<HistoryRowsQuery>(cold),
            ),
        )
        assertEquals(fixture.wire("queryWarm"), json.encodeToJsonElement<HistoryRowsQuery>(warm))
        for (invalid in
            listOf(
                warm.copy(sinceSeqId = 0),
                warm.copy(sinceSeqId = -1),
                warm.copy(sinceSeqId = 9007199254740992L),
                warm.copy(sinceEventId = "invalid"),
                warm.copy(limit = 0.0),
                warm.copy(limit = 51.0),
            )) assertThrows(IllegalArgumentException::class.java) { invalid.toQueryParameters() }
        fixture.assertDecodeFails<HistoryRowsQuery>(
            JsonObject(fixture.wire("queryCold").jsonObject + ("sinceEventId" to JsonNull)),
        )
        fixture.assertDecodeFails<HistoryRowsQuery>(
            JsonObject(fixture.wire("queryWarm").jsonObject - "sinceEventId"),
        )
    }

    @Test
    fun generatedRetrofitUsesEscapedPathsPairedQueriesAndAnEmptyMarkReadBody() =
        fixture.withRetrofit { server, api ->
            server.enqueue(MockResponse().setBody(fixture.wire("snapshotEmpty").toString()))
            assertTrue(
                api.historySnapshot("Bearer fixture", "thread/part ?").body()
                    is HistorySnapshotVariant1,
            )
            assertEquals(
                "/api/chat-threads/thread%2Fpart%20%3F/event-snapshot",
                server.requireRequest().path,
            )

            server.enqueue(MockResponse().setBody(fixture.wire("pageEmpty").toString()))
            api.historyRows(
                "Bearer fixture",
                threadId,
                HistoryRowsQueryVariant1(CanonicalZero, 50.0),
            )
            val cold = server.requireRequest()
            assertEquals(
                "/api/chat-threads/$threadId/event-rows?sinceSeqId=0&limit=50.0",
                cold.path,
            )
            assertEquals("Bearer fixture", cold.getHeader("Authorization"))
            server.enqueue(MockResponse().setBody(fixture.wire("page").toString()))
            assertEquals(
                5,
                api.historyRows(
                        "Bearer fixture",
                        threadId,
                        HistoryRowsQueryVariant2(37, eventId, 12.5),
                    )
                    .body()!!
                    .rows
                    .size,
            )
            assertEquals(
                "/api/chat-threads/$threadId/event-rows?sinceSeqId=37&sinceEventId=$eventId&limit=12.5",
                server.requireRequest().path,
            )

            server.enqueue(MockResponse().setBody(fixture.wire("detail").toString()))
            assertNull(api.threadDetail("Bearer fixture", threadId).body()!!.lastReadAt)
            assertEquals("/api/chat-threads/$threadId", server.requireRequest().path)
            server.enqueue(MockResponse().setBody(fixture.wire("readState").toString()))
            assertEquals(
                "2026-11-13T00:00:00.000Z",
                api.markRead("Bearer fixture", threadId).body()!!.lastReadAt,
            )
            val read = server.requireRequest()
            assertEquals("POST", read.method)
            assertEquals("/api/chat-threads/$threadId/mark-read", read.path)
            assertEquals(0L, read.bodySize)

            val beforeInvalid = server.requestCount
            server.enqueue(MockResponse().setBody(fixture.wire("pageEmpty").toString()))
            try {
                api.historyRows(
                    "Bearer fixture",
                    threadId,
                    HistoryRowsQueryVariant1(CanonicalZero, 0.0),
                )
                fail("Invalid query must fail before HTTP")
            } catch (_: IllegalArgumentException) {
                /* canonical query constraint */
            }
            assertEquals(beforeInvalid, server.requestCount)
        }
}
