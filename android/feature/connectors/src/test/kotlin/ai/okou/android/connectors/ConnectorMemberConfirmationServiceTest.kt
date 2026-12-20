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
    @Test
    fun unauthorizedFormReadCanRenewButAnAnswerIsNeverReplayed() = runTest {
        val tokens =
            object : WorkspaceTokenProvider {
                override suspend fun token() = "session"

                override suspend fun renew(rejectedToken: String) = "renewed"
            }
        MockWebServer().use { server ->
            server.enqueue(jsonResponse("{}").setResponseCode(401))
            server.enqueue(
                jsonResponse(
                    """{"payload":{"message":"private prompt"},"source":"provider","token":"opaque-token"}""",
                ),
            )
            server.enqueue(jsonResponse("{}").setResponseCode(401))
            server.enqueue(jsonResponse("""{"message":"Unexpected replay","refused":true}"""))

            ApiTransport(server.url("/"), tokens, version = "1.0.0", allowLoopbackCleartext = true)
                .use { transport ->
                    val service = ConnectorService(transport) {}.memberConfirmations
                    val form =
                        service.readForm("thread", "request") { it.getValue("message") }
                            as MemberConfirmationForm.Pending
                    assertEquals(MemberConfirmationSource.Provider, form.source)
                    assertEquals(JsonPrimitive("private prompt"), form.payload)
                    assertFalse(form.toString().contains("private prompt"))
                    assertFalse(form.toString().contains("opaque-token"))
                    assertEquals(
                        "Bearer session",
                        server.requireRequest().getHeader("Authorization"),
                    )
                    assertEquals(
                        "Bearer renewed",
                        server.requireRequest().getHeader("Authorization"),
                    )

                    val failure = runCatching {
                        service.answerForm(
                            "thread",
                            "request",
                            form.token,
                            MemberConfirmationAnswer.Cancel,
                        )
                    }
                        .exceptionOrNull()
                    assertEquals(401, (failure as? ApiFailure.Http)?.status)
                    assertEquals("POST", server.requireRequest().method)
                    assertEquals(3, server.requestCount)
                }
        }
    }

    @Test
    fun blankTokenOrCallbackMessageIsIncompatible() = runTest {
        MockWebServer().use { server ->
            server.enqueue(jsonResponse("""{"payload":{},"source":"okou","token":" "}"""))
            server.enqueue(
                jsonResponse("""{"payload":{},"callback":{"message":" ","refused":true}}"""),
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
                            service.readForm("thread", "request") { Unit }
                        }
                            .exceptionOrNull()
                        assertTrue(failure is ApiFailure.IncompatibleResponse)
                    }
                }
        }
    }
}
