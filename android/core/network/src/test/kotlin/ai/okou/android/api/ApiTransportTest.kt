package ai.okou.android.api

import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST

private interface PrimaryTransportTestService {
    @GET("/items") suspend fun getItems(@Header("Authorization") auth: String): Response<JsonObject>

    @GET("/public") suspend fun getPublic(): Response<JsonObject>

    @POST("/items")
    suspend fun createItem(@Header("Authorization") auth: String): Response<JsonObject>

    @POST("/items/empty")
    suspend fun writeEmpty(@Header("Authorization") auth: String): Response<Unit>
}

private interface SecondaryTransportTestService {
    @GET("/other") suspend fun getOther(@Header("Authorization") auth: String): Response<JsonObject>
}

class ApiTransportTest {
    private fun transportFor(
        server: MockWebServer,
        tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "token" },
        onUpdateRequired: (RequiredUpdate) -> Unit = {},
    ): ApiTransport =
        ApiTransport(
            server.url("/"),
            tokens,
            version = "1.2.3",
            onUpdateRequired = onUpdateRequired,
            allowLoopbackCleartext = true,
        )

    private fun withTransport(
        tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "token" },
        onUpdateRequired: (RequiredUpdate) -> Unit = {},
        block:
            suspend (
                MockWebServer,
                ApiTransport,
                ApiTransport.Service<PrimaryTransportTestService>,
            ) -> Unit,
    ) = runTest {
        MockWebServer().use { server ->
            transportFor(server, tokens, onUpdateRequired).use { transport ->
                block(server, transport, transport.createService<PrimaryTransportTestService>())
            }
        }
    }

    @Test
    fun rejectsNonOriginUrlsAndNonSemverVersions() {
        for (url in
            listOf(
                "http://api.example/",
                "https://api.example/path/",
                "https://api.example/?q=1",
                "https://api.example/#frag",
                "https://user:pass@api.example/",
            )) {
            assertThrows(IllegalArgumentException::class.java) {
                ApiTransport(
                        url.toHttpUrl(),
                        WorkspaceTokenProvider { "token" },
                        version = "1.2.3",
                    )
                    .close()
            }
        }
        for (version in listOf("", "1.2", "1.2.3-beta", "v1.2.3")) {
            assertThrows(IllegalArgumentException::class.java) {
                ApiTransport(
                        "https://api.example/".toHttpUrl(),
                        WorkspaceTokenProvider { "token" },
                        version = version,
                    )
                    .close()
            }
        }
    }

    @Test
    fun attachesClientHeadersAndSharesOneSessionAcrossMultipleServices() =
        withTransport(tokens = WorkspaceTokenProvider { "session-token" }) {
            server,
            transport,
            primary ->
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            val secondary = transport.createService<SecondaryTransportTestService>()
            assertEquals(
                "true",
                transport.read(primary) { getItems(it) }["ok"]?.jsonPrimitive?.content,
            )
            assertEquals(
                "true",
                transport.read(secondary) { getOther(it) }["ok"]?.jsonPrimitive?.content,
            )
            val first = server.requireRequest()
            val second = server.requireRequest()
            assertEquals("Android", first.getHeader("X-Client-Type"))
            assertEquals("1.2.3", first.getHeader("X-Client-Version"))
            assertEquals("application/json", first.getHeader("Accept"))
            assertNotNull(first.getHeader("X-Client-Session-Id"))
            assertEquals(
                first.getHeader("X-Client-Session-Id"),
                second.getHeader("X-Client-Session-Id"),
            )
            assertNotEquals(
                first.getHeader("X-Client-Request-Id"),
                second.getHeader("X-Client-Request-Id"),
            )
            // Reusing the underlying OkHttp connection pool keeps sequenceNumber > 0 on the second
            // request.
            assertEquals(0, first.sequenceNumber)
            assertEquals(1, second.sequenceNumber)
        }

    @Test
    fun renews401OnceOnReadsAndNeverReplaysOrdinaryWrites() {
        val renewals = mutableListOf<String>()
        val tokens =
            object : WorkspaceTokenProvider {
                override suspend fun token() = "initial"

                override suspend fun renew(rejectedToken: String): String {
                    renewals += rejectedToken
                    return "renewed"
                }
            }
        withTransport(tokens = tokens) { server, transport, service ->
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setResponseCode(204))
            assertEquals(
                "true",
                transport.read(service) { getItems(it) }["ok"]?.jsonPrimitive?.content,
            )
            val writeFailure =
                runCatching { transport.write(service, success = 201) { createItem(it) } }
                    .exceptionOrNull() as ApiFailure.Http
            assertEquals(401, writeFailure.status)
            transport.writeNoContent(service) { writeEmpty(it) }
            assertEquals(listOf("initial"), renewals)
            assertEquals("Bearer initial", server.requireRequest().getHeader("Authorization"))
            assertEquals("Bearer renewed", server.requireRequest().getHeader("Authorization"))
            assertEquals("Bearer initial", server.requireRequest().getHeader("Authorization"))
            assertEquals("Bearer initial", server.requireRequest().getHeader("Authorization"))
        }
    }

    @Test
    fun decodesHttpErrorEnvelopesStrictlyAndRejectsNonStringPrimitives() =
        withTransport { server, transport, service ->
            val cases =
                listOf(
                    Triple(
                        """{"error":{"code":"RATE_LIMIT","message":"Slow down"},"extra":1}""",
                        "RATE_LIMIT",
                        "Slow down",
                    ),
                    Triple("""{"error":{"code":429,"message":"Slow down"}}""", null, null),
                    Triple("""{"error":{"code":"RATE_LIMIT","message":null}}""", null, null),
                    Triple("""{"error":"flat"}""", null, null),
                    Triple("not-json", null, null),
                    Triple("""{"error":{"code":"OK","message":"ok"}} trailing""", null, null),
                )
            for ((body, _, _) in cases) {
                server.enqueue(
                    MockResponse().setResponseCode(429).setHeader("Retry-After", "7").setBody(body),
                )
            }
            for ((body, expectedCode, expectedMessage) in cases) {
                val failure =
                    runCatching { transport.read(service) { getItems(it) } }.exceptionOrNull()
                        as ApiFailure.Http
                assertEquals(body, 429, failure.status)
                assertEquals(body, expectedCode, failure.code)
                assertEquals(body, expectedMessage, failure.serverMessage)
                assertEquals(body, 7L, failure.retryAfterSeconds)
            }
        }

    @Test
    fun latches426UpdateRequiredOnlyAcceptingValidAndroidUpgradeCodeAndSemver() = runTest {
        val cases =
            listOf(
                """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update"},"minimumSupportedVersion":"0.2.0"}""" to
                    "0.2.0",
                """{"error":{"code":"IOS_UPDATE_REQUIRED","message":"Update"},"minimumSupportedVersion":"0.2.0"}""" to
                    null,
                """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":123},"minimumSupportedVersion":"0.2.0"}""" to
                    null,
                """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update"},"minimumSupportedVersion":"bad"}""" to
                    null,
                "invalid" to null,
            )
        MockWebServer().use { server ->
            for ((body, expectedMinimum) in cases) {
                val notified = mutableListOf<RequiredUpdate>()
                server.enqueue(MockResponse().setResponseCode(426).setBody(body))
                val before = server.requestCount
                transportFor(server, onUpdateRequired = { notified += it }).use { transport ->
                    val service = transport.createService<PrimaryTransportTestService>()
                    val failure =
                        runCatching { transport.read(service) { getItems(it) } }.exceptionOrNull()
                            as ApiFailure.UpdateRequired
                    assertEquals(
                        body,
                        expectedMinimum,
                        failure.requirement.minimumSupportedVersion,
                    )
                    assertEquals(
                        RequiredUpdate(expectedMinimum),
                        transport.updateRequired.value,
                    )
                    assertEquals(listOf(RequiredUpdate(expectedMinimum)), notified)
                    // Subsequent requests fail locally without touching the server.
                    val second =
                        runCatching { transport.read(service) { getItems(it) } }.exceptionOrNull()
                            as ApiFailure.UpdateRequired
                    assertEquals(failure.requirement, second.requirement)
                    assertEquals(before + 1, server.requestCount)
                }
            }
        }
    }

    @Test
    fun sendWriteSupportsOptionalNoContentAndBlocksAfterClose() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(204))
            val transport = transportFor(server)
            try {
                val service = transport.createService<PrimaryTransportTestService>()
                val response =
                    transport.sendWrite(
                        service,
                        success = 200,
                        renewOnUnauthorized = false,
                        allowNoContent = true,
                    ) {
                        createItem(it)
                    }
                assertEquals(204, response.code())
                assertNull(response.body())
                transport.close()
                val closedError = runCatching {
                    transport.read(service) { getItems(it) }
                }
                    .exceptionOrNull()
                assertEquals(IllegalStateException::class.java, closedError?.javaClass)
                assertEquals(1, server.requestCount)
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun readPublicOmitsAuthorizationHeaderAndMapsHttpFailures() =
        withTransport(
            tokens = WorkspaceTokenProvider { error("token provider must not be called") },
        ) { server, transport, primary ->
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setBody("""{"error":{"code":"UNAVAILABLE","message":"down"}}"""),
            )
            assertEquals(
                "true",
                transport.readPublic(primary) { getPublic() }["ok"]?.jsonPrimitive?.content,
            )
            val first = server.requireRequest()
            assertNull(first.getHeader("Authorization"))
            assertEquals("Android", first.getHeader("X-Client-Type"))

            val error =
                runCatching { transport.readPublic(primary) { getPublic() } }.exceptionOrNull()
                    as ApiFailure.Http
            assertEquals(503, error.status)
            assertEquals("UNAVAILABLE", error.code)
        }
}
