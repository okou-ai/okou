package ai.okou.android.api

import ai.okou.android.api.generated.AndroidUpgradeRequired
import ai.okou.android.api.generated.AndroidUpgradeRequiredError
import ai.okou.android.api.generated.AndroidUpgradeRequiredErrorCode
import ai.okou.android.api.generated.ApiError
import ai.okou.android.api.generated.ApiErrorError
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.MultipartBody
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApiTransportContractParityTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun clientHeaderConstantsMatchGeneratedApiHeaders() {
        assertEquals(ApiHeaders.CLIENT_TYPE, ApiTransport.CLIENT_TYPE)
        assertEquals(ApiHeaders.TYPE_HEADER, ApiTransport.TYPE_HEADER)
        assertEquals(ApiHeaders.VERSION_HEADER, ApiTransport.VERSION_HEADER)
        assertEquals(ApiHeaders.SESSION_HEADER, ApiTransport.SESSION_HEADER)
        assertEquals(ApiHeaders.REQUEST_HEADER, ApiTransport.REQUEST_HEADER)
    }

    @Test
    fun decodesGeneratedApiErrorAndUpgradeRequiredEnvelopes() = runTest {
        val wireError =
            Json.encodeToString(ApiError(ApiErrorError(message = "Try again", code = "FIXTURE")))
        val wireUpgrade =
            Json.encodeToString(
                AndroidUpgradeRequired(
                    error =
                        AndroidUpgradeRequiredError(
                            code = AndroidUpgradeRequiredErrorCode.ANDROID_UPDATE_REQUIRED,
                            message = "Please update",
                        ),
                    minimumSupportedVersion = "1.4.0",
                ),
            )
        withMockApiTransport(tokens = { "token" }, version = "1.2.3") { server, transport ->
            server.enqueue(MockResponse().setResponseCode(503).setBody(wireError))
            server.enqueue(MockResponse().setResponseCode(426).setBody(wireUpgrade))
            val api = ApiClient(transport)
            val http = runCatching { api.organization() }.exceptionOrNull() as ApiFailure.Http
            assertEquals(503, http.status)
            assertEquals("FIXTURE", http.code)
            assertEquals("Try again", http.serverMessage)

            val upgrade =
                runCatching { api.organization() }.exceptionOrNull() as ApiFailure.UpdateRequired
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
        withMockApiTransport(tokens = tokens, version = "0.1.0") { server, transport ->
            server.enqueue(MockResponse().setBody("""{"enabled":true,"required":true}"""))
            val api = ApiClient(transport)
            val result = runCatching { api.reverify() }
            assertEquals("cancelled", result.exceptionOrNull()?.message)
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
        withMockApiTransport(tokens = { "test-session" }, version = "0.1.0") { server, transport ->
            server.enqueue(MockResponse().setBody("""{"transcript":"Hello","language":"en"}"""))
            server.enqueue(MockResponse().setResponseCode(204))
            val api = ApiClient(transport)
            assertEquals("Hello", api.transcribeVoice(body))
            assertNull(api.transcribeVoice(body))
            repeat(2) {
                val request = server.requireRequest()
                assertEquals("/api/voice-io/transcribe/segment", request.path)
                assertEquals(
                    "multipart/form-data",
                    request.getHeader("Content-Type")?.substringBefore(';'),
                )
                assertEquals("Bearer test-session", request.getHeader("Authorization"))
            }
        }
    }

    @Test
    fun preparesPrivateVoiceWithoutForwardingCredentialsToStorage() = runTest {
        withMockApiTransport(tokens = { "test-session" }, version = "0.1.0") { server, transport ->
            val file = folder.newFile("voice.wav").apply { writeBytes(byteArrayOf(1, 2)) }
            val id = "12345678-1234-4234-8234-123456789abc"
            val upload = server.url("/storage")
            val meta =
                """"id":"$id","filename":"voice.wav","contentType":"audio/wav","size":2,"url":"/private""""
            server.enqueue(
                MockResponse().setBody("""{$meta,"uploadUrl":"$upload","uploadHeaders":{}}"""),
            )
            server.enqueue(MockResponse())
            server.enqueue(MockResponse().setBody("{$meta}"))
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
