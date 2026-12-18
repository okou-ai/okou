package ai.okou.android.api

import ai.okou.android.api.generated.AndroidUpgradeRequired
import ai.okou.android.api.generated.AndroidUpgradeRequiredError
import ai.okou.android.api.generated.AndroidUpgradeRequiredErrorCode
import ai.okou.android.api.generated.ApiError
import ai.okou.android.api.generated.ApiErrorError
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

class ApiTransportContractParityTest {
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
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setBody(wireError))
            server.enqueue(MockResponse().setResponseCode(426).setBody(wireUpgrade))
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "token" },
                    version = "1.2.3",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val api = ApiClient(transport)
                    val http =
                        runCatching { api.organization() }.exceptionOrNull() as ApiFailure.Http
                    assertEquals(503, http.status)
                    assertEquals("FIXTURE", http.code)
                    assertEquals("Try again", http.serverMessage)

                    val upgrade =
                        runCatching { api.organization() }.exceptionOrNull()
                            as ApiFailure.UpdateRequired
                    assertEquals("1.4.0", upgrade.requirement.minimumSupportedVersion)
                    assertEquals(api.updateRequired.value, transport.updateRequired.value)
                }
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
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"enabled":true,"required":true}"""))
            ApiClient(server.url("/"), tokens, version = "0.1.0", allowLoopbackCleartext = true)
                .use { api ->
                    val result = runCatching { api.reverify() }
                    assertEquals("cancelled", result.exceptionOrNull()?.message)
                    assertEquals(1, server.requestCount)
                    assertEquals("/api/org/reverification", server.requireRequest().path)
                }
        }
    }
}
