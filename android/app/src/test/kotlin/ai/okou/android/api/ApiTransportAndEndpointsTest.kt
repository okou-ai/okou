package ai.okou.android.api

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.FixtureHttpsServer
import ai.okou.android.InstructionsApiFixture
import ai.okou.android.TEST_APP_VERSION
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.auth.CanonicalWorkspaceSession
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.historyJson
import ai.okou.android.chat.readHistoryNdjson
import ai.okou.android.historyEventWire
import ai.okou.android.requireRequest
import ai.okou.android.testImageContext
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiTransportAndEndpointsTest {
    @Test
    fun realtimeTokenFetchesFreshJwtStringsThroughCanonicalGetAndIdentityHeaders() = runTest {
        MockWebServer().use { server ->
            server.start()
            for (jwt in listOf("first-jwt", "renewed-jwt")) {
                server.enqueue(MockResponse().setBody("""{"token":"$jwt"}"""))
            }
            server.apiClient(token = "workspace-token").use { api ->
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
            server.apiClient(token = "workspace-token").use { api ->
                failure<ApiFailure.IncompatibleResponse> { api.realtimeToken() }
            }
        }
    }

    @Test
    fun canonicalConditionalRequestsKeepOwnerVersionHeadersAndIntentionalEmptyContent() {
        runBlocking {
            InstructionsApiFixture().use { fixture ->
                val initial = fixture.service.personalInstructions()
                val content = "**你好** 👋\nPersonal instructions"
                val saved = fixture.service.updatePersonalInstructions(content, initial.version)
                assertEquals(content, saved.content)
                val sent = fixture.requests.single { it.method == "PUT" }
                assertEquals("/api/instructions", sent.path)
                assertEquals("Bearer fixture-token", sent.getHeader("Authorization"))
                assertEquals("Android", sent.getHeader(ApiHeaders.TYPE_HEADER))
                assertEquals(TEST_APP_VERSION, sent.getHeader(ApiHeaders.VERSION_HEADER))
                val body = Json.parseToJsonElement(sent.body.clone().readUtf8()).jsonObject
                assertEquals(setOf("content", "ifVersion"), body.keys)
                assertEquals(content, body.getValue("content").jsonPrimitive.content)
                assertEquals(initial.version, body.getValue("ifVersion").jsonPrimitive.content)
                assertEquals(
                    "",
                    fixture.service.updatePersonalInstructions("", saved.version).content,
                )
                val conflict =
                    failure<ApiFailure.Http> {
                        fixture.service.updatePersonalInstructions(
                            "stale overwrite",
                            initial.version,
                        )
                    }
                assertEquals(409, conflict.status)
                assertEquals("", fixture.saved.content)
                fixture.responseOwner = "another-user"
                failure<ApiFailure.IncompatibleResponse> { fixture.service.personalInstructions() }
                fixture.responseOwner = null
                val other =
                    CanonicalWorkspaceSession(
                        fixture.identity.copy(workspaceId = "another-org"),
                        WorkspaceTokenProvider { "fixture-token" },
                        ::testImageContext,
                        appVersion = TEST_APP_VERSION,
                    )
                try {
                    failure<ApiFailure.IncompatibleResponse> { other.personalInstructions() }
                } finally {
                    other.close()
                }
            }
        }
    }

    @Test
    fun aDisconnectedPutIsNotAutomaticallyReplayedAndAuthoritativeReadShowsItsCommit() {
        runBlocking {
            InstructionsApiFixture().use { fixture ->
                val saved = fixture.service.personalInstructions()
                fixture.disconnectSave = true
                failure<ApiFailure.Network> {
                    fixture.service.updatePersonalInstructions(
                        "Accepted before disconnect",
                        saved.version,
                    )
                }
                assertEquals(1, fixture.requests.count { it.method == "PUT" })
                assertEquals(
                    "Accepted before disconnect",
                    fixture.service.personalInstructions().content,
                )
            }
        }
    }

    @Test
    fun retryAfterDoesNotRoundDownAValidServerDate() {
        val date = "Tue, 15 Nov 1994 08:12:31 GMT"
        val deadline = 784_887_151_000L

        assertEquals(1L, retryAfter(date, nowMillis = deadline - 500))
        assertEquals(2L, retryAfter(date, nowMillis = deadline - 1_500))
        assertEquals(1L, retryAfter(date, nowMillis = deadline - 1_000))
        assertEquals(0L, retryAfter(date, nowMillis = deadline + 500))
    }

    @Test
    fun retryAfterRequiresACompleteDelayOrDate() {
        assertEquals(0L, retryAfter("0"))
        assertEquals(1L, retryAfter("1"))
        assertEquals(1L, retryAfter(" 1\t"))
        assertNull(retryAfter("+1"))
        assertNull(retryAfter("-1"))
        assertNull(retryAfter("Tue, 15 Nov 1994 08:12:31 GMT, 7"))
    }

    @Test
    fun closeShutsDownTheDispatcherBeforeIdleTlsEvictionCompletes() {
        FixtureHttpsServer().use { fixture ->
            fixture.server.enqueue(MockResponse().setBody("ok"))
            fixture.server.start()
            val executor = Executors.newSingleThreadExecutor()
            val client = httpClient().dispatcher(okhttp3.Dispatcher(executor)).build()
            val allowEviction = CountDownLatch(1)
            try {
                val request = Request.Builder().url(fixture.server.url("/")).build()
                client.newCall(request).execute().use { response ->
                    assertEquals("ok", response.body.string())
                }
                assertEquals(1, client.connectionPool.idleConnectionCount())

                executor.execute { allowEviction.await(10, TimeUnit.SECONDS) }
                client.closeTransport()
                assertTrue(executor.isShutdown)
                assertEquals(1, client.connectionPool.idleConnectionCount())

                allowEviction.countDown()
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
                assertEquals(0, client.connectionPool.connectionCount())
            } finally {
                allowEviction.countDown()
                executor.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun progressingHistoryAndArchiveReadsOutliveTheOrdinaryControlBudget() = runTest {
        val wire =
            historyEventWire(
                type = "run.failed",
                payload = """{"content":"${"x".repeat(1_600)}","error":"retained diagnostic"}""",
            )
        // The content alone spans at least 24 intervals (1.2 s), exceeding the one-second budget.
        fun progressingBody(body: String) =
            MockResponse().setBody(body).throttleBody(64, 50, TimeUnit.MILLISECONDS)

        MockWebServer().use { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        when (request.requestUrl!!.encodedPath) {
                            "/api/chat/events/catch-up" ->
                                progressingBody(
                                    """{"events":{"$CHAT_PERSONAL":[$wire]},"notFoundThreads":[]}""",
                                )
                            "/archive" -> progressingBody("$wire\n")
                            else -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                        }
                }
            server.start()
            server.apiClient(callTimeout = 1.seconds).use { api ->
                SignedTransferClient(callTimeout = 1.seconds, allowLoopbackCleartext = true).use {
                    transfers ->
                    val history = async {
                        api.historyCatchUp(mapOf(CHAT_PERSONAL to HistoryCursor()))
                    }
                    val archive = async {
                        transfers.download(server.url("/archive"), ::readHistoryNdjson)
                    }
                    val control = failure<ApiFailure.Network> { api.markAllRead() }
                    assertTrue(control.cause is InterruptedIOException)
                    val returned = history.await().events.getValue(CHAT_PERSONAL).single()
                    val event =
                        HistoryEvent.decode(historyJson.encodeToJsonElement(returned).jsonObject)
                    assertEquals("run.failed", event.type)
                    assertEquals(HistoryEvent.decode(wire), event)
                    assertEquals(HistoryEvent.decode(wire), archive.await().single())
                    assertEquals(3, server.requestCount)
                }
            }
        }
    }

    @Test
    fun progressingErrorBodiesStillHaveABudgetAndRetainTheRequiredUpdate() = runTest {
        // At four bytes per 50 ms the valid version arrives after the one-second deadline.
        val body =
            """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update"},"minimumSupportedVersion":"0.2.0"}"""
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(426)
                    .setChunkedBody(body, 32)
                    .throttleBody(4, 50, TimeUnit.MILLISECONDS),
            )
            server.start()
            server.apiClient(callTimeout = 1.seconds).use { api ->
                val error = failure<ApiFailure.UpdateRequired> { api.organization() }
                assertNull(error.requirement.minimumSupportedVersion)
                assertEquals(error.requirement, api.updateRequired.value)
                failure<ApiFailure.UpdateRequired> { api.organization() }
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun stalledSuccessfulReadsRetainTheSocketReadIdleTimeout() = runTest {
        MockWebServer().use { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) =
                        MockResponse().setBody("").setHeader("Content-Length", "1")
                }
            server.start()
            server.apiClient(callTimeout = 1.seconds).use { api ->
                SignedTransferClient(callTimeout = 1.seconds, allowLoopbackCleartext = true).use {
                    transfers ->
                    val history = async {
                        failure<ApiFailure.Network> {
                            api.historyCatchUp(mapOf(CHAT_PERSONAL to HistoryCursor()))
                        }
                    }
                    val archive = async {
                        failure<SocketTimeoutException> {
                            transfers.download(server.url("/archive"), ::readHistoryNdjson)
                        }
                    }
                    assertTrue(history.await().cause is SocketTimeoutException)
                    archive.await()
                }
            }
        }
    }

    @Test
    fun cancellingAStreamWhileItsBodyIsIncompleteClosesTheOwnedRead() = runTest {
        val entered = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Unit>()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("x").setHeader("Content-Length", "1024"))
            server.start()
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val request = async {
                    transfers.download(server.url("/archive")) { stream ->
                        assertEquals('x'.code, stream.read())
                        entered.complete(Unit)
                        try {
                            stream.readBytes()
                        } finally {
                            exited.complete(Unit)
                        }
                    }
                }
                try {
                    entered.await()
                    request.cancelAndJoin()
                    exited.await()
                    assertTrue(request.isCancelled)
                } finally {
                    withContext(NonCancellable) { request.cancelAndJoin() }
                }
            }
        }
    }

    private fun MockWebServer.apiClient(
        token: String = "fixture-token",
        callTimeout: Duration? = null,
    ): ApiClient =
        if (callTimeout != null) {
            ApiClient(
                url("/"),
                WorkspaceTokenProvider { token },
                version = "0.1.0",
                callTimeout = callTimeout,
                allowLoopbackCleartext = true,
            )
        } else {
            ApiClient(
                url("/"),
                WorkspaceTokenProvider { token },
                version = "0.1.0",
                allowLoopbackCleartext = true,
            )
        }
}
