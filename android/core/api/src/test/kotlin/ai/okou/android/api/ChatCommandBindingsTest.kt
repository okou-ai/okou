package ai.okou.android.api

import ai.okou.android.*
import ai.okou.android.api.generated.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.MultipartBody
import okhttp3.mockwebserver.MockResponse
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

/** Generated command DTOs are compiled and exercised at the actual codec and HTTP boundaries. */
class ChatCommandBindingsTest {
    @get:Rule val folder = TemporaryFolder()
    private val fixture = CanonicalBindingsFixture("/api-bindings/chat-commands.json")
    private val json
        get() = fixture.json

    @Test
    fun threadDraftWritesKeepConditionalAndBooleanValuesDistinct() {
        for (sent in
            listOf(
                JsonPrimitive("ifUnchanged"),
                JsonPrimitive("replaceIfUnchanged"),
                JsonPrimitive(true),
                JsonPrimitive(false),
            )) {
            val body = buildJsonObject {
                put("sent", sent)
                put("draftUserMessage", JsonNull)
                if (sent == JsonPrimitive("replaceIfUnchanged")) {
                    putJsonObject("replacement") {
                        put("id", "e1b6d613-7d13-4483-809f-5edc11246902")
                        put("revision", 7)
                    }
                }
            }
            val write = json.decodeFromJsonElement<ConditionalThreadDraft>(body)
            assertEquals(body, json.encodeToJsonElement(write))
        }
        fixture.assertDecodeFails<ConditionalThreadDraftSent>(JsonPrimitive("true"))
    }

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
        val expected = JsonObject(fixture.wire("createDefaults").jsonObject + ("model" to JsonNull))
        assertEquals(expected, json.encodeToJsonElement(explicitAuto))
        val created = json.decodeFromJsonElement<CreatedThread>(fixture.wire("created"))
        assertAllNull(created.selectedModel, created.serviceTier)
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
        val expected =
            fixture.wire("newInput").jsonObject.getValue("clientEventId").jsonPrimitive.content
        assertEquals(expected, fresh.clientEventId)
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
        for (version in listOf(JsonPrimitive(2), JsonPrimitive("1"), JsonNull)) fixture
            .assertDecodeFails<SendRequest>(
                JsonObject(
                    input + ("userMessage" to JsonObject(document + ("version" to version))),
                ),
            )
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
        val fields =
            mapOf(
                "type" to JsonPrimitive("source"),
                "kind" to JsonPrimitive("unknown"),
                "clientId" to JsonPrimitive("fixture-client"),
            )
        val source = JsonObject(fields)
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
            val expected = fixture.wire("created")
            assertEquals(expected, json.encodeToJsonElement(checkNotNull(created.body())))
            val request = server.requireRequest("POST", "/api/chat-threads")
            assertEquals("Bearer fixture", request.getHeader("Authorization"))
            val expectedValue = fixture.wire("createAuto")
            assertEquals(expectedValue, json.parseToJsonElement(request.body.readUtf8()))

            for (name in
                listOf("newInput", "existingInput", "explicitInput", "firstInputNewProject")) {
                val response =
                    MockResponse().setResponseCode(201).setBody(fixture.wire("accepted").toString())
                server.enqueue(response)
                val input = json.decodeFromJsonElement<SendRequest>(fixture.wire(name))
                val accepted = api.sendInput("Bearer fixture", input)
                assertEquals(201, accepted.code())
                val expectedId = checkNotNull(created.body()).id
                assertEquals(expectedId, checkNotNull(accepted.body()).threadId)
                val sent = server.requireRequest("POST", "/api/chat/events")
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

    @Test
    fun decodesGeneratedApiErrorAndUpgradeRequiredEnvelopes() = runTest {
        val wireError =
            Json.encodeToString(ApiError(ApiErrorError(message = "Try again", code = "FIXTURE")))
        val requiredError =
            AndroidUpgradeRequiredError(
                code = AndroidUpgradeRequiredErrorCode.ANDROID_UPDATE_REQUIRED,
                message = "Please update",
            )
        val androidUpgradeRequired =
            AndroidUpgradeRequired(error = requiredError, minimumSupportedVersion = "1.4.0")
        val wireUpgrade = Json.encodeToString(androidUpgradeRequired)
        withMockApiTransport(tokens = { "token" }, version = "1.2.3") { server, transport ->
            server.enqueue(MockResponse().setResponseCode(503).setBody(wireError))
            server.enqueue(MockResponse().setResponseCode(426).setBody(wireUpgrade))
            val api = ApiClient(transport)
            val http = expectFailure<ApiFailure.Http> { api.organization() }
            assertEquals(503, http.status)
            assertEquals("FIXTURE", http.code)
            assertEquals("Try again", http.serverMessage)

            val upgrade = expectFailure<ApiFailure.UpdateRequired> { api.organization() }
            assertEquals("1.4.0", upgrade.requirement.minimumSupportedVersion)
            assertEquals(api.updateRequired.value, transport.updateRequired.value)
        }
    }

    @Test
    fun reverifyChecksOrgReverificationPolicyAndPropagatesCancellation() = runTest {
        val tokens =
            object : WorkspaceTokenProvider {
                override suspend fun token(): String = "test-session"

                override suspend fun reverify(required: suspend () -> Boolean) {
                    check(required())
                    throw IllegalArgumentException("cancelled")
                }
            }
        withMockApiTransport(tokens = tokens) { server, transport ->
            server.enqueueBody("""{"enabled":true,"required":true}""")
            val api = ApiClient(transport)
            assertEquals("cancelled", runCatching { api.reverify() }.exceptionOrNull()?.message)
            assertEquals(1, server.requestCount)
            assertEquals("/api/org/reverification", server.requireRequest().path)
        }
    }

    @Test
    fun segmentAcceptsSpeechAndExplicitSilence() = runTest {
        val body =
            MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("options", "{}")
                .build()
        withMockApiTransport(tokens = { "test-session" }) { server, transport ->
            server.enqueueBody("""{"transcript":"Hello","language":"en"}""")
            server.enqueue(MockResponse().setResponseCode(204))
            val api = ApiClient(transport)
            assertEquals("Hello", api.transcribeVoice(body))
            assertNull(api.transcribeVoice(body))
            repeat(2) {
                val request = server.requireRequest()
                assertEquals("/api/voice-io/transcribe/segment", request.path)
                val actual = request.getHeader("Content-Type")?.substringBefore(';')
                assertEquals("multipart/form-data", actual)
                assertEquals("Bearer test-session", request.getHeader("Authorization"))
            }
        }
    }

    @Test
    fun preparesPrivateVoiceWithoutForwardingCredentialsToStorage() = runTest {
        withMockApiTransport(tokens = { "test-session" }) { server, transport ->
            val file = folder.newFile("voice.wav").apply { writeBytes(byteArrayOf(1, 2)) }
            val id = "12345678-1234-4234-8234-123456789abc"
            val upload = server.url("/storage")
            val meta =
                """"id":"$id","filename":"voice.wav","contentType":"audio/wav","size":2,"url":"/private""""
            server.enqueueBody("""{$meta,"uploadUrl":"$upload","uploadHeaders":{}}""")
            server.enqueue(MockResponse())
            server.enqueueBody("{$meta}")
            val api = ApiClient(transport)
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val result =
                    uploadChatAttachment(
                        api,
                        transfers,
                        file,
                        file.name,
                        "audio/wav",
                        file.length(),
                        requirePrivateArtifact = true,
                    ) {}
                assertEquals(id, result.id)
            }
            val prepare =
                Json.parseToJsonElement(server.requireRequest().body.readUtf8()).jsonObject
            assertEquals(JsonPrimitive(true), prepare["requirePrivateArtifact"])
            val storage = server.requireRequest()
            assertEquals("/storage", storage.path)
            assertNull(storage.getHeader("Authorization"))
            assertEquals("Bearer test-session", server.requireRequest().getHeader("Authorization"))
        }
    }
}
