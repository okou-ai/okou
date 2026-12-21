package ai.okou.android.api

import ai.okou.android.api.generated.CanonicalApi
import ai.okou.android.api.generated.CanonicalEmptyArray
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1
import ai.okou.android.api.generated.ChatEventsEventsItemVariant2
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatSnapshotVariant1
import ai.okou.android.api.generated.ChatSnapshotVariant2
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

internal class CanonicalBindingsFixture(resourcePath: String) {
    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
    }
    private val wires =
        checkNotNull(javaClass.getResourceAsStream(resourcePath)).bufferedReader().use {
            json.parseToJsonElement(it.readText()).jsonObject
        }

    fun wire(name: String): JsonElement = wires.getValue(name)

    inline fun <reified T> assertDecodeFails(value: JsonElement): SerializationException =
        assertThrows(SerializationException::class.java) {
            val _ = json.decodeFromJsonElement<T>(value)
        }

    fun withRetrofit(block: suspend (MockWebServer, CanonicalApi) -> Unit) = runTest {
        val http = OkHttpClient()
        try {
            MockWebServer().use { server ->
                server.start()
                val api =
                    Retrofit.Builder()
                        .baseUrl(server.url("/"))
                        .client(http)
                        .addConverterFactory(
                            json.asConverterFactory("application/json".toMediaType()),
                        )
                        .build()
                        .create(CanonicalApi::class.java)
                block(server, api)
            }
        } finally {
            http.closeTransport()
        }
    }
}

/** Exercises generated canonical readers, not handwritten approximations of their wire types. */
class ChatReadBindingsTest {
    private val fixture = CanonicalBindingsFixture("/api-bindings/chat-list.json")
    private val json
        get() = fixture.json

    @Test
    fun snapshotBranchesReadAndRoundTripWithoutAnInventedTypeField() {
        val remote = json.decodeFromJsonElement<ChatSnapshot>(fixture.wire("snapshotRemote"))
        assertTrue(remote is ChatSnapshotVariant1)
        remote as ChatSnapshotVariant1
        assertEquals(17L, remote.latestSeqId)
        assertEquals("https://storage.example/chat-snapshot", remote.url)
        assertEquals(fixture.wire("snapshotRemote"), json.encodeToJsonElement<ChatSnapshot>(remote))

        val empty = json.decodeFromJsonElement<ChatSnapshot>(fixture.wire("snapshotEmpty"))
        assertTrue(empty is ChatSnapshotVariant2)
        empty as ChatSnapshotVariant2
        assertSame(CanonicalEmptyArray, empty.chatThreads)
        assertSame(JsonNull, empty.latestSeqId)
        assertEquals(fixture.wire("snapshotEmpty"), json.encodeToJsonElement<ChatSnapshot>(empty))

        val extended =
            JsonObject(
                fixture.wire("snapshotRemote").jsonObject + ("futureField" to JsonPrimitive(true)),
            )
        assertEquals(remote, json.decodeFromJsonElement<ChatSnapshot>(extended))
        val nullable =
            JsonObject(
                fixture.wire("snapshotRemote").jsonObject +
                    mapOf("latestEventId" to JsonNull, "latestSeqId" to JsonNull),
            )
        assertNull(
            (json.decodeFromJsonElement<ChatSnapshot>(nullable) as ChatSnapshotVariant1)
                .latestEventId,
        )
    }

    @Test
    fun lifecycleDiscriminatorPreservesOptionalVsRequiredNullableProjectAndMergedEfforts() {
        val page = json.decodeFromJsonElement<ChatEvents>(fixture.wire("events"))
        assertFalse(page.hasMore)
        val created = page.events[0] as ChatEventsEventsItemVariant1
        val moved = page.events[1] as ChatEventsEventsItemVariant2
        assertEquals(17L, created.seqId)
        assertEquals(23L, moved.seqId)
        assertNull(created.projectId)
        assertNull(moved.projectId)
        assertEquals(
            JsonPrimitive("extra"),
            json.encodeToJsonElement(created.modelSettings!!.getValue("claude-code/test").effort),
        )
        assertEquals(
            JsonPrimitive("ultra"),
            json.encodeToJsonElement(created.modelSettings.getValue("codex/test").effort),
        )
        assertEquals(fixture.wire("events"), json.encodeToJsonElement(page))

        val events = fixture.wire("events").jsonObject.getValue("events").jsonArray
        val missingProject = JsonObject(events[1].jsonObject - "projectId")
        fixture.assertDecodeFails<ChatEvents>(
            JsonObject(
                mapOf(
                    "events" to JsonArray(listOf(missingProject)),
                    "hasMore" to JsonPrimitive(false),
                ),
            ),
        )
    }

    @Test
    fun mapsRootArraysAndArchiveInputDefaultsCompileAndDecodeThroughRealSerializers() {
        val indicators = json.decodeFromJsonElement<Indicators>(fixture.wire("indicators"))
        assertEquals(
            JsonPrimitive("unread"),
            json.encodeToJsonElement(indicators.threads.values.single()),
        )
        val map =
            json.decodeFromJsonElement<Map<String, IndicatorsThreadsValue>>(
                fixture.wire("indicators").jsonObject.getValue("threads"),
            )
        assertEquals(indicators.threads.keys, map.keys)

        val projectArchive =
            json.decodeFromJsonElement<ProjectArchive>(fixture.wire("projectArchive"))
        assertEquals("A project", projectArchive.projects.single().name)
        assertEquals(17L, projectArchive.latestSeqId)

        val thread =
            json.decodeFromJsonElement<ChatArchive>(fixture.wire("archive")).chatThreads.single()
        assertNull(thread.selectedModel)
        assertNull(thread.computerUseHostId)
        // Canonical input accepts historical wire before its semantic/domain normalization.
        assertEquals(JsonPrimitive("ultrafast"), json.encodeToJsonElement(thread.serviceTier))
        assertEquals(
            JsonPrimitive("ultracode"),
            json.encodeToJsonElement(thread.modelSettings!!.getValue("claude-code/test").effort),
        )
    }

    @Test
    fun invalidUnionShapesAndExplicitEmptyOrNullValuesFailClosed() {
        val remote = fixture.wire("snapshotRemote").jsonObject
        val empty = fixture.wire("snapshotEmpty").jsonObject
        for (invalid in
            listOf(
                JsonObject(remote + ("chatThreads" to JsonArray(emptyList()))),
                JsonObject(
                    empty + ("chatThreads" to JsonArray(listOf(JsonPrimitive("not-empty")))),
                ),
                JsonObject(empty + ("latestSeqId" to JsonPrimitive(1))),
                JsonObject(remote - "latestEventId"),
                JsonArray(emptyList()),
            )) fixture.assertDecodeFails<ChatSnapshot>(invalid)

        val privateValue = "private-wire-value"
        val unknown =
            fixture.assertDecodeFails<ChatSnapshot>(
                JsonObject(mapOf("private" to JsonPrimitive(privateValue))),
            )
        assertFalse(unknown.message.orEmpty().contains(privateValue))
        val first = fixture.wire("events").jsonObject.getValue("events").jsonArray[0].jsonObject
        for (tag in listOf(JsonPrimitive(privateValue), JsonNull, JsonObject(emptyMap()))) {
            val invalid = JsonObject(first + ("kind" to tag))
            val error =
                fixture.assertDecodeFails<ChatEvents>(
                    JsonObject(
                        mapOf(
                            "events" to JsonArray(listOf(invalid)),
                            "hasMore" to JsonPrimitive(false),
                        ),
                    ),
                )
            assertFalse(error.message.orEmpty().contains(privateValue))
        }
    }

    @Test
    fun generatedRetrofitQueriesOmitAbsentCursorAndDecodeRootArrays() =
        fixture.withRetrofit { server, api ->
            repeat(2) { server.enqueue(MockResponse().setBody(fixture.wire("events").toString())) }
            assertEquals(2, api.chatEvents("Bearer fixture").body()!!.events.size)
            assertEquals("/api/chat-threads/events", server.requireRequest().path)
            api.chatEvents("Bearer fixture", querySinceSeqId = 17)
            val request = server.requireRequest()
            assertEquals("/api/chat-threads/events?sinceSeqId=17", request.path)
            assertEquals("Bearer fixture", request.getHeader("Authorization"))
        }
}
