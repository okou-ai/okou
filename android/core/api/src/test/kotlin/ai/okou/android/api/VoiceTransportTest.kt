package ai.okou.android.api

import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.MultipartBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceTransportTest {
    @get:Rule val folder = TemporaryFolder()

    private val tokens =
        object : WorkspaceTokenProvider {
            override suspend fun token() = "test-session"
        }

    @Test
    fun segmentAcceptsSpeechAndExplicitSilence() = runTest {
        val body =
            MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("options", "{}")
                .build()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":"Hello","language":"en"}"""))
            server.enqueue(MockResponse().setResponseCode(204))
            ApiClient(server.url("/"), tokens, version = "0.1.0", allowLoopbackCleartext = true)
                .use { api ->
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
    }

    @Test
    fun preparesPrivateVoiceWithoutForwardingCredentialsToStorage() = runTest {
        MockWebServer().use { server ->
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
            ApiClient(server.url("/"), tokens, version = "0.1.0", allowLoopbackCleartext = true)
                .use { api ->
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
