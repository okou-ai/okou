package ai.okou.android.api

import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreatedThread
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant2
import ai.okou.android.api.generated.SendRequestVariant3
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.requireRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

/** Generated command DTOs are compiled and exercised at the actual codec and HTTP boundaries. */
class ChatCommandBindingsTest {
    private val fixture = CanonicalBindingsFixture("/api-bindings/chat-commands.json")
    private val json
        get() = fixture.json

    @Test
    fun creationKeepsOmittedNullAndExplicitSelectionsDistinct() {
        for (name in listOf("createDefaults", "createAuto", "createPinned")) {
            val value = json.decodeFromJsonElement<CreateThreadRequest>(fixture.wire(name))
            assertEquals(fixture.wire(name), json.encodeToJsonElement(value))
        }
        val defaults =
            json.decodeFromJsonElement<CreateThreadRequest>(fixture.wire("createDefaults"))
        assertSame(CanonicalOptional.Absent, defaults.model)
        val explicitAuto = defaults.copy(model = CanonicalOptional.Present(null))
        assertEquals(
            JsonObject(fixture.wire("createDefaults").jsonObject + ("model" to JsonNull)),
            json.encodeToJsonElement(explicitAuto),
        )
        val created = json.decodeFromJsonElement<CreatedThread>(fixture.wire("created"))
        assertNull(created.selectedModel)
        assertNull(created.serviceTier)
        assertEquals(fixture.wire("created"), json.encodeToJsonElement(created))
    }

    @Test
    fun commandVariantsKeepStableIdentityStructuredTextAndCompoundSourceTags() {
        for (name in
            listOf(
                "newInput",
                "firstInputOutside",
                "firstInputProject",
                "firstInputNewProject",
                "existingInput",
                "explicitInput",
                "pinnedInput",
                "sourcedInput",
                "externalInput",
                "forwardedInput",
                "revoke",
                "interrupt",
            )) {
            val value = json.decodeFromJsonElement<SendRequest>(fixture.wire(name))
            assertEquals(fixture.wire(name), json.encodeToJsonElement<SendRequest>(value))
        }
        val fresh =
            json.decodeFromJsonElement<SendRequest>(fixture.wire("newInput")) as SendRequestVariant1
        val firstInput =
            json.decodeFromJsonElement<SendRequest>(fixture.wire("firstInputNewProject"))
                as SendRequestVariant4
        assertEquals(fresh.userMessage, firstInput.userMessage)
        assertSame(CanonicalInteger1, fresh.userMessage.version)
        assertEquals(
            fixture.wire("newInput").jsonObject.getValue("clientEventId").jsonPrimitive.content,
            fresh.clientEventId,
        )
        val existing =
            json.decodeFromJsonElement<SendRequest>(fixture.wire("existingInput"))
                as SendRequestVariant1
        assertEquals(fresh.clientThreadId, existing.threadId)
        assertEquals(fresh.prompt, existing.prompt)
        assertTrue(
            json.decodeFromJsonElement<SendRequest>(fixture.wire("revoke")) is SendRequestVariant2,
        )
        assertTrue(
            json.decodeFromJsonElement<SendRequest>(fixture.wire("interrupt"))
                is SendRequestVariant3,
        )
    }

    @Test
    fun invalidVersionOrOverlappingCommandCannotBeSilentlyReinterpreted() {
        val input = fixture.wire("existingInput").jsonObject
        val document = input.getValue("userMessage").jsonObject
        for (version in listOf(JsonPrimitive(2), JsonPrimitive("1"), JsonNull)) {
            fixture.assertDecodeFails<SendRequest>(
                JsonObject(
                    input + ("userMessage" to JsonObject(document + ("version" to version))),
                ),
            )
        }
        val privateValue = "private-command-text"
        val overlap =
            JsonObject(
                input +
                    mapOf(
                        "prompt" to JsonPrimitive(privateValue),
                        "interruptsRunId" to JsonPrimitive("77777777-7777-4777-8777-777777777777"),
                    ),
            )
        val error = fixture.assertDecodeFails<SendRequest>(overlap)
        assertFalse(error.message.orEmpty().contains(privateValue))
        val project = fixture.wire("firstInputNewProject").jsonObject
        fixture.assertDecodeFails<SendRequest>(
            JsonObject(project + ("threadId" to input.getValue("threadId"))),
        )
        val source =
            JsonObject(
                mapOf(
                    "type" to JsonPrimitive("source"),
                    "kind" to JsonPrimitive("unknown"),
                    "clientId" to JsonPrimitive("fixture-client"),
                ),
            )
        val badSource = JsonObject(document + ("parts" to JsonArray(listOf(source))))
        fixture.assertDecodeFails<SendRequest>(JsonObject(input + ("userMessage" to badSource)))
    }

    @Test
    fun generatedRequestsUseCanonicalPathsBodiesAndAccepted201Receipts() =
        fixture.withRetrofit { server, api ->
            val create = json.decodeFromJsonElement<CreateThreadRequest>(fixture.wire("createAuto"))
            server.enqueue(
                MockResponse().setResponseCode(201).setBody(fixture.wire("created").toString()),
            )
            val created = api.createThread("Bearer fixture", create)
            assertEquals(201, created.code())
            assertEquals(
                fixture.wire("created"),
                json.encodeToJsonElement(checkNotNull(created.body())),
            )
            val request = server.requireRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/chat-threads", request.path)
            assertEquals("Bearer fixture", request.getHeader("Authorization"))
            assertEquals(
                fixture.wire("createAuto"),
                json.parseToJsonElement(request.body.readUtf8()),
            )

            for (name in
                listOf("newInput", "existingInput", "explicitInput", "firstInputNewProject")) {
                server.enqueue(
                    MockResponse()
                        .setResponseCode(201)
                        .setBody(fixture.wire("accepted").toString()),
                )
                val input = json.decodeFromJsonElement<SendRequest>(fixture.wire(name))
                val accepted = api.sendInput("Bearer fixture", input)
                assertEquals(201, accepted.code())
                assertEquals(
                    checkNotNull(created.body()).id,
                    checkNotNull(accepted.body()).threadId,
                )
                val sent = server.requireRequest()
                assertEquals("POST", sent.method)
                assertEquals("/api/chat/events", sent.path)
                assertEquals("Bearer fixture", sent.getHeader("Authorization"))
                assertEquals(fixture.wire(name), json.parseToJsonElement(sent.body.readUtf8()))
            }
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setBody("""{"error":{"code":"UNAVAILABLE","message":"retry later"}}"""),
            )
            val unavailable =
                api.sendInput(
                    "Bearer fixture",
                    json.decodeFromJsonElement<SendRequest>(fixture.wire("existingInput")),
                )
            assertEquals(503, unavailable.code())
            assertNull(unavailable.body())
            unavailable.errorBody()?.close()
            server.requireRequest()
            val accepted =
                json.decodeFromJsonElement<AcceptedInput>(fixture.wire("acceptedWithoutDate"))
            assertNull(accepted.createdAt)
        }
}
