package ai.okou.android.api

import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class RealtimeApiTest {
    @Test
    fun realtimeTokenFetchesFreshJwtStringsThroughCanonicalGetAndIdentityHeaders() = runTest {
        MockWebServer().use { server ->
            server.start()
            for (jwt in listOf("first-jwt", "renewed-jwt")) server.enqueue(
                MockResponse().setBody("""{"token":"$jwt"}"""),
            )
            ApiClient(
                    server.url("/"),
                    { "workspace-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    assertEquals("first-jwt", api.realtimeToken())
                    assertEquals("renewed-jwt", api.realtimeToken())
                    repeat(2) {
                        val request = server.requireRequest()
                        assertEquals("GET", request.method)
                        assertEquals("/api/realtime/token", request.path)
                        assertEquals(0L, request.bodySize)
                        assertEquals("Bearer workspace-token", request.getHeader("Authorization"))
                        assertEquals("Android", request.getHeader("X-Client-Type"))
                        assertEquals("0.1.0", request.getHeader("X-Client-Version"))
                    }
                }
        }
    }

    @Test
    fun emptyRealtimeTokenResponseIsRejectedAsIncompatible() = runTest {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"token":""}"""))
            ApiClient(
                    server.url("/"),
                    { "workspace-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    try {
                        api.realtimeToken()
                        fail("An empty realtime token must be rejected")
                    } catch (_: ApiFailure.IncompatibleResponse) {
                        // Expected.
                    }
                }
        }
    }

    @Test
    fun tokenEndpointPreservesInstalledClientRequiredUpdateHandling() = runTest {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse()
                    .setResponseCode(426)
                    .setBody(
                        """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update"},"minimumSupportedVersion":"0.2.0"}""",
                    ),
            )
            var requirement: RequiredUpdate? = null
            ApiClient(
                    server.url("/"),
                    { "token" },
                    version = "0.1.0",
                    onUpdateRequired = { requirement = it },
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    try {
                        api.realtimeToken()
                        fail("An excluded installed client must not receive a realtime token")
                    } catch (error: ApiFailure.UpdateRequired) {
                        assertEquals("0.2.0", error.requirement.minimumSupportedVersion)
                        assertEquals(error.requirement, requirement)
                    }
                }
        }
    }
}
