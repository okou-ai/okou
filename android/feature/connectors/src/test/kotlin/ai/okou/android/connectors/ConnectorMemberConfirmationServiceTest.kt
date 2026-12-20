package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorMemberConfirmationServiceTest {
    private val threadId = "11111111-1111-4111-8111-111111111111"
    private val requestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val confirmationToken = "11111111-2222-4333-8444-555555555555"
    private val providerPayload =
        """
        {
          "v": 1,
          "source": "google-drive",
          "toolContext": "google-drive · share · drive · user@example.com",
          "message": "private prompt",
          "requestedSchema": {"type": "object", "properties": {}}
        }
        """
            .trimIndent()

    @Test
    fun unauthorizedFormReadCanRenewButAnAnswerIsNeverReplayed() = runTest {
        val tokens =
            object : WorkspaceTokenProvider {
                private var session = "session"

                override suspend fun token() = session

                override suspend fun renew(rejectedToken: String) =
                    "renewed-$rejectedToken".also { session = it }
            }
        val unauthorized = """{"error":{"code":"UNAUTHORIZED","message":"Unauthorized"}}"""
        MockWebServer().use { server ->
            server.enqueue(jsonResponse(unauthorized).setResponseCode(401))
            server.enqueue(
                jsonResponse(
                    """{"payload":$providerPayload,"source":"provider","token":"$confirmationToken"}""",
                ),
            )
            server.enqueue(jsonResponse(unauthorized).setResponseCode(401))
            server.enqueue(jsonResponse("""{"message":"Unexpected replay","refused":true}"""))

            ApiTransport(server.url("/"), tokens, version = "1.0.0", allowLoopbackCleartext = true)
                .use { transport ->
                    val service = ConnectorService(transport) {}.memberConfirmations
                    val form =
                        service.readForm(threadId, requestId) { it.getValue("message") }
                            as MemberConfirmationForm.Pending
                    assertEquals(MemberConfirmationSource.Provider, form.source)
                    assertEquals(confirmationToken, form.token)
                    assertEquals(JsonPrimitive("private prompt"), form.payload)
                    assertFalse(form.toString().contains("private prompt"))
                    assertFalse(form.toString().contains(confirmationToken))
                    assertEquals(
                        "Bearer session",
                        server.requireRequest().getHeader("Authorization"),
                    )
                    assertEquals(
                        "Bearer renewed-session",
                        server.requireRequest().getHeader("Authorization"),
                    )

                    val failure = runCatching {
                        service.answerForm(
                            threadId,
                            requestId,
                            form.token,
                            MemberConfirmationAnswer.Cancel,
                        )
                    }
                        .exceptionOrNull()
                    assertEquals(401, (failure as? ApiFailure.Http)?.status)
                    val post = server.requireRequest()
                    assertEquals("POST", post.method)
                    assertEquals("Bearer renewed-session", post.getHeader("Authorization"))
                    assertEquals(3, server.requestCount)
                }
        }
    }

    @Test
    fun blankTokenOrCallbackMessageIsIncompatible() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                jsonResponse("""{"payload":$providerPayload,"source":"provider","token":" "}"""),
            )
            server.enqueue(
                jsonResponse(
                    """{"payload":$providerPayload,"callback":{"message":" ","refused":true}}""",
                ),
            )
            ApiTransport(
                    server.url("/"),
                    { "session" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val service = ConnectorService(transport) {}.memberConfirmations
                    repeat(2) {
                        val failure = runCatching {
                            service.readForm(threadId, requestId) { Unit }
                        }
                            .exceptionOrNull()
                        assertTrue(failure is ApiFailure.IncompatibleResponse)
                    }
                }
        }
    }
}
