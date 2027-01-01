package ai.okou.android.api

import ai.okou.android.*
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Response
import retrofit2.http.*

private interface PrimaryTransportTestService {
    @GET("/items") suspend fun getItems(@Header("Authorization") auth: String): Response<JsonObject>

    @GET("/public") suspend fun getPublic(): Response<JsonObject>

    @POST("/items")
    suspend fun createItem(@Header("Authorization") auth: String): Response<JsonObject>

    @POST("/api/chat/events")
    suspend fun sendInput(@Header("Authorization") auth: String): Response<JsonObject>

    @POST("/items/empty")
    suspend fun writeEmpty(@Header("Authorization") auth: String): Response<Unit>

    @POST("/items/upload")
    suspend fun upload(
        @Header("Authorization") auth: String,
        @Body body: MultipartBody,
    ): Response<JsonObject>
}

private interface SecondaryTransportTestService {
    @GET("/other") suspend fun getOther(@Header("Authorization") auth: String): Response<JsonObject>
}

class ApiTransportTest {
    private fun transportFor(
        server: MockWebServer,
        tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "token" },
        isTestLab: () -> Boolean = { false },
        onUpdateRequired: (RequiredUpdate) -> Unit = {},
    ): ApiTransport =
        ApiTransport(
            server.url("/"),
            tokens,
            version = "1.2.3",
            onUpdateRequired = onUpdateRequired,
            isTestLab = isTestLab,
            allowLoopbackCleartext = true,
        )

    private fun withTransport(
        tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "token" },
        block:
            suspend (
                MockWebServer,
                ApiTransport,
                ApiTransport.Service<PrimaryTransportTestService>,
            ) -> Unit,
    ) = runTest {
        MockWebServer().use { server ->
            transportFor(server, tokens).use { transport ->
                block(server, transport, transport.createService<PrimaryTransportTestService>())
            }
        }
    }

    @Test
    fun testLabHeaderOnlyAccompaniesChatSendsFromTestDevices() = runTest {
        MockWebServer().use { server ->
            for (testLab in listOf(false, true)) {
                transportFor(server, isTestLab = { testLab }).use { transport ->
                    val service = transport.createService<PrimaryTransportTestService>()
                    repeat(2) { server.enqueue(MockResponse().setResponseCode(201).setBody("{}")) }
                    transport.write(service, success = 201) { sendInput(it) }
                    assertEquals(
                        if (testLab) "true" else null,
                        server.requireRequest().getHeader("X-Okou-Firebase-Test-Lab"),
                    )
                    transport.write(service, success = 201) { createItem(it) }
                    assertNull(server.requireRequest().getHeader("X-Okou-Firebase-Test-Lab"))
                }
            }
        }
    }

    @Test
    fun canonicalReadTimeoutRequiresAtLeastOneFiniteMillisecond() {
        for (timeout in
            listOf(Duration.ZERO, (-1).milliseconds, 999.microseconds, Duration.INFINITE)) {
            assertThrows(IllegalArgumentException::class.java) {
                ApiTransport(
                        "https://api.example/".toHttpUrl(),
                        WorkspaceTokenProvider { "token" },
                        version = "1.2.3",
                        readTimeout = timeout,
                    )
                    .close()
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
            )) assertThrows(IllegalArgumentException::class.java) {
            ApiTransport(url.toHttpUrl(), WorkspaceTokenProvider { "token" }, version = "1.2.3")
                .close()
        }
        for (version in listOf("", "1.2", "1.2.3-beta", "v1.2.3")) assertThrows(
            IllegalArgumentException::class.java,
        ) {
            val address = "https://api.example/".toHttpUrl()
            ApiTransport(address, WorkspaceTokenProvider { "token" }, version = version).close()
        }
    }

    @Test
    fun attachesClientHeadersAndSharesOneSessionAcrossMultipleServices() =
        withTransport(tokens = WorkspaceTokenProvider { "session-token" }) {
            server,
            transport,
            primary ->
            server.enqueueBody("""{"ok":true}""", """{"ok":true}""")
            val secondary = transport.createService<SecondaryTransportTestService>()
            val actual = transport.read(primary) { getItems(it) }["ok"]?.jsonPrimitive?.content
            assertEquals("true", actual)
            val actualValue =
                transport.read(secondary) { getOther(it) }["ok"]?.jsonPrimitive?.content
            assertEquals("true", actualValue)
            val first = server.requireRequest()
            val second = server.requireRequest()
            assertEquals("Android", first.getHeader("X-Client-Type"))
            assertEquals("1.2.3", first.getHeader("X-Client-Version"))
            assertEquals("application/json", first.getHeader("Accept"))
            assertNotNull(first.getHeader("X-Client-Session-Id"))
            val expected = first.getHeader("X-Client-Session-Id")
            assertEquals(expected, second.getHeader("X-Client-Session-Id"))
            val unexpected = first.getHeader("X-Client-Request-Id")
            assertNotEquals(unexpected, second.getHeader("X-Client-Request-Id"))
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
            server.enqueueBody("""{"ok":true}""")
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setResponseCode(204))
            val actual = transport.read(service) { getItems(it) }["ok"]?.jsonPrimitive?.content
            assertEquals("true", actual)
            val writeFailure =
                expectFailure<ApiFailure.Http> {
                    transport.write(service, success = 201) { createItem(it) }
                }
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
    fun renews401OnceOnTokenExpiredWritesIncludingMultipartBody() {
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
            fun expired401() =
                MockResponse().setResponseCode(401).setHeader(SESSION_TOKEN_EXPIRED_HEADER, "1")
            server.enqueue(expired401())
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"ok":true}"""))
            server.enqueue(expired401())
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(expired401())
            server.enqueueBody("""{"id":"doc"}""")

            val created = transport.write(service, success = 201) { createItem(it) }
            assertEquals("true", created["ok"]?.jsonPrimitive?.content)
            transport.writeNoContent(service) { writeEmpty(it) }
            val multipart =
                MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file",
                        "document.txt",
                        "file contents".toByteArray().toRequestBody("text/plain".toMediaType()),
                    )
                    .build()
            val uploaded = transport.write(service) { upload(it, multipart) }
            assertEquals("doc", uploaded["id"]?.jsonPrimitive?.content)
            assertEquals(listOf("initial", "initial", "initial"), renewals)

            assertEquals("Bearer initial", server.requireRequest().getHeader("Authorization"))
            assertEquals("Bearer renewed", server.requireRequest().getHeader("Authorization"))
            assertEquals("Bearer initial", server.requireRequest().getHeader("Authorization"))
            assertEquals("Bearer renewed", server.requireRequest().getHeader("Authorization"))
            val firstUpload = server.requireRequest()
            val retriedUpload = server.requireRequest()
            assertEquals("Bearer initial", firstUpload.getHeader("Authorization"))
            assertEquals("Bearer renewed", retriedUpload.getHeader("Authorization"))
            val firstPayload = firstUpload.body.readUtf8()
            val retriedPayload = retriedUpload.body.readUtf8()
            assertTrue(firstPayload.contains("file contents"))
            assertTrue(retriedPayload.contains("file contents"))
            assertEquals(firstPayload, retriedPayload)
        }
    }

    @Test
    fun doesNotReplayWrite401WhenTokenExpiredHeaderIsMissingOrNotOne() {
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
            server.enqueue(
                MockResponse().setResponseCode(401).setHeader(SESSION_TOKEN_EXPIRED_HEADER, "0"),
            )
            val missingHeader =
                expectFailure<ApiFailure.Http> {
                    transport.write(service, success = 201) { createItem(it) }
                }
            val wrongHeader =
                expectFailure<ApiFailure.Http> {
                    transport.write(service, success = 201) { createItem(it) }
                }
            assertEquals(401, missingHeader.status)
            assertFalse(missingHeader.sessionTokenExpired)
            assertEquals(401, wrongHeader.status)
            assertFalse(wrongHeader.sessionTokenExpired)
            assertTrue(renewals.isEmpty())
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun propagatesNetworkFailureWhenTokenRenewalFailsOnExpiredWrite401() {
        val tokens =
            object : WorkspaceTokenProvider {
                override suspend fun token() = "initial"

                override suspend fun renew(rejectedToken: String): String =
                    throw ApiFailure.Network(IOException("clerk timeout"))
            }
        withTransport(tokens = tokens) { server, transport, service ->
            server.enqueue(
                MockResponse().setResponseCode(401).setHeader(SESSION_TOKEN_EXPIRED_HEADER, "1"),
            )
            val failure =
                expectFailure<ApiFailure.Network> {
                    transport.write(service, success = 201) { createItem(it) }
                }
            assertEquals("clerk timeout", failure.cause?.message)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun rethrowsTokenExpired401WithoutReplayWhenRenewalFailsAuthOrRepeatsToken() {
        val outcomes =
            listOf<suspend (String) -> String?>(
                { throw ApiFailure.Unauthenticated() },
                { "initial" },
            )
        for (renewOutcome in outcomes) {
            val tokens =
                object : WorkspaceTokenProvider {
                    override suspend fun token() = "initial"

                    override suspend fun renew(rejectedToken: String): String? =
                        renewOutcome(rejectedToken)
                }
            withTransport(tokens = tokens) { server, transport, service ->
                server.enqueue(
                    MockResponse()
                        .setResponseCode(401)
                        .setHeader(SESSION_TOKEN_EXPIRED_HEADER, "1"),
                )
                val failure =
                    expectFailure<ApiFailure.Http> {
                        transport.write(service, success = 201) { createItem(it) }
                    }
                assertEquals(401, failure.status)
                assertTrue(failure.sessionTokenExpired)
                assertEquals(1, server.requestCount)
            }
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
            for ((body, _, _) in cases) server.enqueue(
                MockResponse().setResponseCode(429).setHeader("Retry-After", "7").setBody(body),
            )
            for ((body, expectedCode, expectedMessage) in cases) {
                val failure =
                    expectFailure<ApiFailure.Http> { transport.read(service) { getItems(it) } }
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
                        expectFailure<ApiFailure.UpdateRequired> {
                            transport.read(service) { getItems(it) }
                        }
                    assertEquals(body, expectedMinimum, failure.requirement.minimumSupportedVersion)
                    assertEquals(RequiredUpdate(expectedMinimum), transport.updateRequired.value)
                    assertEquals(listOf(RequiredUpdate(expectedMinimum)), notified)
                    // Subsequent requests fail locally without touching the server.
                    val second =
                        expectFailure<ApiFailure.UpdateRequired> {
                            transport.read(service) { getItems(it) }
                        }
                    assertEquals(failure.requirement, second.requirement)
                    assertEquals(before + 1, server.requestCount)
                }
            }
        }
    }

    @Test
    fun sendWriteRejectsAnUnexpectedStatusAndBlocksAfterClose() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(204))
            val transport = transportFor(server)
            try {
                val service = transport.createService<PrimaryTransportTestService>()
                expectFailure<ApiFailure.IncompatibleResponse> {
                    transport.sendWrite(service, success = 200, renewOnUnauthorized = false) {
                        createItem(it)
                    }
                }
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
    fun shutdownWaitsForTheResponseCallbackAfterReadCancellation() = runTest {
        FixtureHttpsServer().use { fixture ->
            val server = fixture.server
            server.enqueueBody("ok")
            transportFor(server).use { transport ->
                val request = Request.Builder().url(server.url("/items")).build()
                val callback = RequestBarrier()
                callback.run {
                    val read = launch { transport.executeRead(request) { callback.hold() } }
                    callback.await()
                    read.cancelAndJoin()
                    assertThrows(IllegalStateException::class.java) {
                        transport.closeAndAwaitTermination(Duration.ZERO)
                    }
                }
                transport.closeAndAwaitTermination(5.seconds)
            }
        }
    }

    @Test
    fun readPublicOmitsAuthorizationHeaderAndMapsHttpFailures() =
        withTransport(
            tokens = WorkspaceTokenProvider { error("token provider must not be called") },
        ) { server, transport, primary ->
            server.enqueueBody("""{"ok":true}""")
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setBody("""{"error":{"code":"UNAVAILABLE","message":"down"}}"""),
            )
            val actual = transport.readPublic(primary) { getPublic() }["ok"]?.jsonPrimitive?.content
            assertEquals("true", actual)
            val first = server.requireRequest()
            assertNull(first.getHeader("Authorization"))
            assertEquals("Android", first.getHeader("X-Client-Type"))

            val error =
                expectFailure<ApiFailure.Http> { transport.readPublic(primary) { getPublic() } }
            assertEquals(503, error.status)
            assertEquals("UNAVAILABLE", error.code)
        }
}
