package ai.okou.android.api

import ai.okou.android.requireRequest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class SignedTransferClientTest {
    @Test
    fun streamedUploadsCanCompletePastTheSmallRequestDeadline() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(204).setHeadersDelay(1_200, TimeUnit.MILLISECONDS),
            )
            SignedTransferClient(callTimeout = 1.seconds, allowLoopbackCleartext = true).use {
                transfers ->
                transfers.upload(server.url("/upload"), "file".toRequestBody())
            }
            assertEquals("file", server.requireRequest().body.readUtf8())
        }
    }

    @Test
    fun signedReadsPreserveValidServerRetryDelays() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "20"))
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "1"))
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "-1"))
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                val failure =
                    failure<SignedTransferHttpException> {
                        val _ = transfers.download(server.url("/signed")) { it.readBytes() }
                    }
                assertEquals(429, failure.status)
                assertEquals(20L, failure.retryAfterSeconds())
                assertEquals(20_000L, failure.boundedTransportRetryDelayMillis(0))
                val retryAfter =
                    failure<SignedTransferHttpException> {
                        transfers.download(server.url("/preview"), 32)
                    }
                assertEquals(503, retryAfter.status)
                assertEquals(1L, retryAfter.retryAfterSeconds)
                val invalidRetryAfter =
                    failure<SignedTransferHttpException> {
                        transfers.download(server.url("/preview"), 32)
                    }
                assertNull(invalidRetryAfter.retryAfterSeconds)
            }
        }
    }

    @Test
    fun signedCallCancellationClosesItsOwnedHttpCall() = runTest {
        val received = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        received.complete(Unit)
                        release.await()
                        return MockResponse().setBody("late")
                    }
                }
            server.start()
            try {
                SignedTransferClient(allowLoopbackCleartext = true).use { client ->
                    val call = async { client.download(server.url("/signed"), 32) }
                    received.await()
                    call.cancelAndJoin()
                    assertTrue(call.isCancelled)
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun signedDownloadAndUploadCarryOnlyTheirOwnHeaders() = runTest {
        MockWebServer().use { server ->
            server.start()
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                server.enqueue(
                    MockResponse().setBody("file").setHeader("Set-Cookie", "session=private"),
                )
                assertEquals(
                    "file",
                    transfers
                        .download(server.url("/signed?signature=fixture"), 16)
                        .decodeToString(),
                )
                server.enqueue(MockResponse().setResponseCode(204))
                transfers.upload(
                    server.url("/upload?signature=fixture"),
                    "bytes".encodeToByteArray(),
                    mapOf("Content-Type" to "text/plain", "x-amz-meta-file" to "fixture"),
                )
                val download = server.requireRequest()
                val upload = server.requireRequest()
                for (request in listOf(download, upload)) {
                    assertNull(request.getHeader("Authorization"))
                    assertNull(request.getHeader("Cookie"))
                    assertTrue(request.headers.names().none { it.startsWith("x-client-", true) })
                }
                assertEquals("PUT", upload.method)
                assertEquals("bytes", upload.body.readUtf8())
                assertEquals("fixture", upload.getHeader("x-amz-meta-file"))
                assertEquals("text/plain", upload.getHeader("Content-Type"))
                for (name in
                    listOf(
                        "Authorization",
                        "Cookie",
                        "X-Client-Type",
                        "Proxy-Authorization",
                        "Host",
                    )) {
                    failure<IllegalArgumentException> {
                        transfers.upload(
                            server.url("/upload"),
                            byteArrayOf(),
                            mapOf(name to "secret"),
                        )
                    }
                }
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun transfersBoundChunkedBytesAndNeverFollowRedirects() = runTest {
        MockWebServer().use { server ->
            server.start()
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                server.enqueue(MockResponse().setChunkedBody("too large", 2))
                failure<ResponseLimitExceeded> { transfers.download(server.url("/signed"), 3) }
                server.enqueue(
                    MockResponse()
                        .setResponseCode(307)
                        .setHeader("Location", server.url("/replay")),
                )
                assertEquals(
                    307,
                    failure<SignedTransferHttpException> {
                            transfers.upload(server.url("/upload"), byteArrayOf(1))
                        }
                        .status,
                )
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun loopbackCleartextRequiresExplicitOptIn() = runTest {
        assertTrue(isAllowedTransportUrl("https://api.example/".toHttpUrl()))
        for (loopback in
            listOf(
                "http://localhost:8080/",
                "http://127.0.0.1:8080/",
                "http://[::1]:8080/",
            )) {
            val url = loopback.toHttpUrl()
            assertFalse(isAllowedTransportUrl(url))
            assertTrue(isAllowedTransportUrl(url, allowLoopbackCleartext = true))
            failure<IllegalArgumentException> { validateTransportUrl(url) }
            validateTransportUrl(url, allowLoopbackCleartext = true)
        }
        assertFalse(
            isAllowedTransportUrl("http://api.example/".toHttpUrl(), allowLoopbackCleartext = true),
        )
        assertFalse(
            isAllowedTransportUrl(
                "http://user:pass@localhost:8080/".toHttpUrl(),
                allowLoopbackCleartext = true,
            ),
        )
        failure<IllegalArgumentException> {
            ApiTransport(
                    "http://localhost:8080/".toHttpUrl(),
                    WorkspaceTokenProvider { "unused" },
                    version = "0.1.0",
                )
                .close()
        }
        SignedTransferClient().use { transfers ->
            failure<IllegalArgumentException> {
                transfers.download("http://localhost:8080/signed".toHttpUrl(), 16)
            }
        }
    }
}

private suspend inline fun <reified T : Throwable> failure(block: suspend () -> Unit): T {
    try {
        block()
    } catch (error: Throwable) {
        if (error is T) return error else throw error
    }
    throw AssertionError("Expected ${T::class.simpleName}")
}
