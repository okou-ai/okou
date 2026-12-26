package ai.okou.android.api

import ai.okou.android.*
import ai.okou.android.api.generated.OrganizationRole
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.*
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.*
import org.junit.Assert.*

class ApiClientTest {
    private val server = MockWebServer()

    @Before fun start() = server.start()

    @After fun stop() = server.shutdown()

    private fun client(
        callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
        tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "workspace-token" },
    ) =
        ApiClient(
            server.url("/"),
            tokens,
            version = "0.1.0",
            callTimeout = callTimeout,
            allowLoopbackCleartext = true,
        )

    private fun response(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setBody(body)

    private fun status(code: Int) = MockResponse().setResponseCode(code)

    private fun enqueue(vararg responses: MockResponse) = responses.forEach(server::enqueue)

    private fun dispatchWith(block: (RecordedRequest) -> MockResponse) {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = block(request)
            }
    }

    private fun assertRequest(
        method: String,
        path: String,
        auth: String? = "Bearer workspace-token",
    ): RecordedRequest =
        server.requireRequest().also {
            assertEquals(method, it.method)
            assertEquals(path, it.path)
            if (auth != null) assertEquals(auth, it.getHeader("Authorization"))
        }

    private fun assertJsonBody(request: RecordedRequest, expected: String) =
        assertEquals(
            Json.parseToJsonElement(expected),
            Json.parseToJsonElement(request.body.readUtf8()),
        )

    private suspend fun ApiClient.writePost() = markAllRead()

    @Test
    fun projectCommandsSendANullableMembershipAndADeleteBody() = runTest {
        val thread = "11111111-1111-4111-8111-111111111111"
        val project = "22222222-2222-4222-8222-222222222222"
        val move = "0196ec2e-55b0-7000-8000-000000000000"
        val delete = "0196ec2e-55b0-7000-8000-000000000001"
        client().use { api ->
            enqueue(response("""{"threadId":"$thread","projectId":null}"""), status(204))
            api.moveThreadToProject(thread, null, move)
            api.deleteProject(project, delete)
            val moveRequest = assertRequest("PUT", "/api/chat-threads/$thread/project")
            assertEquals("Android", moveRequest.getHeader("X-Client-Type"))
            assertEquals("0.1.0", moveRequest.getHeader("X-Client-Version"))
            assertJsonBody(moveRequest, """{"eventId":"$move","projectId":null}""")
            val request = assertRequest("DELETE", "/api/projects/$project")
            assertJsonBody(request, """{"eventId":"$delete"}""")
        }
    }

    @Test
    fun generatedRequestOmitsAbsentFieldsAndDecodesNullableFields() = runTest {
        val projectId = "22222222-2222-4222-8222-222222222222"
        val eventId = "0196ec2e-55b0-7000-8000-000000000002"
        client().use { api ->
            enqueue(
                response(
                    """{"id":"$projectId","name":"Renamed","createdAt":"2026-12-18T00:00:00Z","updatedAt":"2026-12-18T00:01:00Z","sortOrder":null,"archived":null}""",
                ),
            )
            val value = api.renameProject(projectId, "Renamed", eventId)
            assertEquals("Renamed", value.name)
            assertAllNull(value.sortOrder, value.archived)
            val request = assertRequest("PATCH", "/api/projects/$projectId", auth = null)
            assertJsonBody(request, """{"eventId":"$eventId","name":"Renamed"}""")
        }
    }

    @Test
    fun missingRequiredNullableFieldsWrongTypesAndUnknownEnumsFailDecoding() = runTest {
        for (body in
            listOf(
                shareVisibility.replace("\"revision\":null,", ""),
                shareVisibility.replace("\"private\"", "\"future-audience\""),
                shareVisibility.replace("\"id\":\"share-1\"", "\"id\":{}"),
            )) client().use { api ->
            enqueue(response(body))
            val result = runCatching {
                api.conversationShareVisibility("share-1")
            }
                .exceptionOrNull()
            val diagnostic = "Expected incompatible response for $body; actual=$result"
            assertTrue(diagnostic, result is ApiFailure.IncompatibleResponse)
        }
    }

    @Test
    fun rejectedReadsCapRenewalAtOneReplayAndSkipBlankOrUnchangedTokens() = runTest {
        var nextRenewal: String? = "replacement"
        val renewals = mutableListOf<String>()
        val provider =
            object : WorkspaceTokenProvider {
                override suspend fun token() = "initial"

                override suspend fun renew(rejectedToken: String): String? {
                    renewals += rejectedToken
                    return nextRenewal
                }
            }
        client(tokens = provider).use { api ->
            enqueue(status(401), status(401))
            assertEquals(401, expectFailure<ApiFailure.Http> { api.organization() }.status)
            assertEquals(2, server.requestCount)
            assertEquals(listOf("initial"), renewals)

            nextRenewal = null
            enqueue(status(401))
            assertEquals(401, expectFailure<ApiFailure.Http> { api.organization() }.status)
            assertEquals(3, server.requestCount)

            nextRenewal = "initial"
            enqueue(status(401))
            assertEquals(401, expectFailure<ApiFailure.Http> { api.organization() }.status)
            assertEquals(4, server.requestCount)
            assertEquals(listOf("initial", "initial", "initial"), renewals)
        }
    }

    @Test
    fun cancellationDuringTokenResolutionDoesNotSendAnything() = runTest {
        val entered = CompletableDeferred<Unit>()
        val token = CompletableDeferred<String>()
        client {
            entered.signalAndAwait { token.await() }
        }
            .use { api ->
                val request = async { api.organization() }
                entered.await()
                request.cancelAndJoin()
                assertTrue(request.isCancelled)
                assertEquals(0, server.requestCount)
            }
    }

    @Test
    fun callDeadlinePreservesReceivedHttpStatusAndRetainsRequiredUpdate() = runTest {
        dispatchWith { request ->
            response("", if (request.path == "/api/org") 426 else 503)
                // Headers are complete, but the peer never finishes its error body.
                .setHeader("Content-Length", "8")
                .setHeader("Retry-After", "0")
        }
        client(callTimeout = 1.seconds).use { api ->
            SignedTransferClient(callTimeout = 1.seconds, allowLoopbackCleartext = true).use {
                transfers ->
                val update = async {
                    expectFailure<ApiFailure.UpdateRequired> { api.organization() }
                }
                val transfer = async {
                    expectFailure<SignedTransferHttpException> {
                        transfers.download(server.url("/signed"), 32)
                    }
                }
                assertNull(update.await().requirement.minimumSupportedVersion)
                assertEquals(RequiredUpdate(null), api.updateRequired.value)
                assertEquals(503, transfer.await().status)
                expectFailure<ApiFailure.UpdateRequired> { api.indicators() }
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun pendingHttpCallIsCancellableAndRetiredOwnerCannotPublish() = runTest {
        val received = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        dispatchWith {
            received.signalAndAwait { release.await() }
            response(organization)
        }
        releaseLatches(release) {
            client().use { api ->
                val request = async { api.organization() }
                received.await()
                request.cancelAndJoin()
                assertTrue(request.isCancelled)
                release.countDown()
            }
        }
    }

    @Test
    fun rejectsRedirectsWithoutForwardingCredentialsAndMissingTokens() = runTest {
        MockWebServer().use { destination ->
            destination.start()
            enqueue(status(302).setHeader("Location", destination.url("/capture")))
            client().use { api ->
                assertEquals(302, expectFailure<ApiFailure.Http> { api.organization() }.status)
            }
            assertEquals(0, destination.requestCount)
        }
        client { null }
            .use { api -> expectFailure<ApiFailure.Unauthenticated> { api.organization() } }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun streamsLargeKnownLengthChunkedAndCompressedCanonicalResponses() = runTest {
        val oversized =
            """{"id":"org_large","role":"admin","tier":"pro","computerLimit":5,"name":"${"x".repeat(2 * 1024 * 1024)}"}"""
        client().use { api ->
            for (mock in
                listOf(
                    response(oversized),
                    MockResponse().setChunkedBody(oversized, 8192),
                    gzipResponse(oversized),
                )) {
                enqueue(mock)
                val organization = api.organization()
                assertEquals("org_large", organization.id)
                assertEquals(2 * 1024 * 1024, organization.name.length)
            }
        }
    }

    @Test
    fun decodesAndBoundsCompressedResponsesAfterDecompression() = runTest {
        client().use { api ->
            val oversized =
                """{"error":{"code":"TOO_LARGE","message":"${"x".repeat(64 * 1024)}"}}"""
            enqueue(
                gzipResponse(organization),
                gzipResponse(error).setResponseCode(503).setHeader("Retry-After", "0"),
                gzipResponse(oversized).setResponseCode(500),
                response("invalid gzip", 502).setHeader("Content-Encoding", "gzip"),
                gzipResponse(
                        """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update"},"minimumSupportedVersion":"0.2.0"}""",
                    )
                    .setResponseCode(426),
            )
            assertEquals(OrganizationRole.ADMIN, api.organization().role)
            val actual = expectFailure<ApiFailure.Http> { api.organization() }.code
            assertEquals("FIXTURE_ERROR", actual)
            val rejected = expectFailure<ApiFailure.Http> { api.organization() }
            assertEquals(500, rejected.status)
            assertNull(rejected.code)
            assertEquals(502, expectFailure<ApiFailure.Http> { api.organization() }.status)
            val actualValue =
                expectFailure<ApiFailure.UpdateRequired> { api.organization() }
                    .requirement
                    .minimumSupportedVersion
            assertEquals("0.2.0", actualValue)
            assertEquals(5, server.requestCount)
        }
    }

    @Test
    fun lostWriteResponseRemainsUncertainAndIsNotReplayed() = runTest {
        enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        client().use { api ->
            expectFailure<ApiFailure.Network> { api.writePost() }
            assertEquals(1, server.requestCount)
            assertEquals("POST", server.requireRequest().method)
        }
    }

    @Test
    fun pendingSuccessCannotEscapeAnUpdateRequiredState() = runTest {
        val received = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        dispatchWith { request ->
            if (request.path == "/api/org") {
                received.signalAndAwait { release.await() }
                response(organization)
            } else {
                response("invalid", 426)
            }
        }
        releaseLatches(release) {
            client().use { api ->
                val first = async { runCatching { api.organization() } }
                received.await()
                expectFailure<ApiFailure.UpdateRequired> { api.indicators() }
                release.countDown()
                assertTrue(first.await().exceptionOrNull() is ApiFailure.UpdateRequired)
            }
        }
    }

    @Test
    fun incompatibleResponseDiagnosticsDoNotExposeWireValues() = runTest {
        val privateValue = "fixture-private-response-value"
        enqueue(response(organization.replace("admin", privateValue)))
        client().use { api ->
            val error = expectFailure<ApiFailure.IncompatibleResponse> { api.organization() }
            assertFalse(error.stackTraceToString().contains(privateValue))
        }
    }

    @Test
    fun realtimeTokenFetchesFreshJwtStringsThroughCanonicalGetAndIdentityHeaders() = runTest {
        for (jwt in listOf("first-jwt", "renewed-jwt")) server.enqueueBody(
            """{"token":"$jwt"}""",
        )
        client().use { api ->
            assertEquals("first-jwt", api.realtimeToken())
            assertEquals("renewed-jwt", api.realtimeToken())
            repeat(2) {
                val request = assertRequest("GET", "/api/realtime/token")
                assertEquals(0L, request.bodySize)
                assertEquals("Android", request.getHeader("X-Client-Type"))
                assertEquals("0.1.0", request.getHeader("X-Client-Version"))
            }
        }
    }

    @Test
    fun emptyRealtimeTokenResponseIsRejectedAsIncompatible() = runTest {
        server.enqueueBody("""{"token":""}""")
        client().use { api ->
            expectFailure<ApiFailure.IncompatibleResponse> { api.realtimeToken() }
        }
    }

    @Test
    fun progressingErrorBodiesStillHaveABudgetAndRetainTheRequiredUpdate() = runTest {
        // At four bytes per 50 ms the valid version arrives after the one-second deadline.
        val body =
            """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update"},"minimumSupportedVersion":"0.2.0"}"""
        val response =
            MockResponse()
                .setResponseCode(426)
                .setChunkedBody(body, 32)
                .throttleBody(4, 50, TimeUnit.MILLISECONDS)
        server.enqueue(response)
        client(callTimeout = 1.seconds).use { api ->
            val error = expectFailure<ApiFailure.UpdateRequired> { api.organization() }
            assertNull(error.requirement.minimumSupportedVersion)
            assertEquals(error.requirement, api.updateRequired.value)
            expectFailure<ApiFailure.UpdateRequired> { api.organization() }
            assertEquals(1, server.requestCount)
        }
    }

    private companion object {
        const val organization =
            """{"id":"org_one","name":"Workspace","role":"admin","tier":"pro","computerLimit":5,"futureField":true}"""
        const val error = """{"error":{"code":"FIXTURE_ERROR","message":"Try again"}}"""
        const val shareVisibility =
            """{"id":"share-1","audience":"private","revision":null,"organization":{"id":"org_one","name":"Workspace"}}"""
    }
}

private fun gzipResponse(body: String): MockResponse {
    val compressed = Buffer()
    GzipSink(compressed).buffer().use { it.writeUtf8(body) }
    return MockResponse().setHeader("Content-Encoding", "gzip").setBody(compressed)
}
