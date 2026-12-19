package ai.okou.android.api

import ai.okou.android.requireRequest
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignedTransferClientTest {
    @Test
    fun streamedUploadsCanCompletePastTheSmallRequestDeadline() = runTest {
        withTransferClient(callTimeout = 1.seconds) {
            enqueue(
                MockResponse().setResponseCode(204).setHeadersDelay(1_200, TimeUnit.MILLISECONDS),
            )
            transfers.upload(url("/upload"), "file".toRequestBody())
            assertEquals("file", server.requireRequest().body.readUtf8())
        }
    }

    @Test
    fun signedReadsPreserveValidServerRetryDelays() = runTest {
        withTransferClient {
            enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "20"))
            enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "1"))
            enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "-1"))

            val failure =
                failure<SignedTransferHttpException> {
                    val _ = transfers.download(url("/signed")) { it.readBytes() }
                }
            assertEquals(429, failure.status)
            assertEquals(20L, failure.retryAfterSeconds())
            assertEquals(20_000L, failure.boundedTransportRetryDelayMillis(0))

            val retryAfter =
                failure<SignedTransferHttpException> { transfers.download(url("/preview"), 32) }
            assertEquals(503, retryAfter.status)
            assertEquals(1L, retryAfter.retryAfterSeconds)

            val invalidRetryAfter =
                failure<SignedTransferHttpException> { transfers.download(url("/preview"), 32) }
            assertNull(invalidRetryAfter.retryAfterSeconds)
        }
    }

    @Test
    fun signedCallCancellationClosesItsOwnedHttpCall() = runTest {
        val received = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    received.complete(Unit)
                    release.await()
                    return MockResponse().setBody("late")
                }
            }
        withTransferClient(dispatcher = dispatcher) {
            try {
                val call = async { transfers.download(url("/signed"), 32) }
                received.await()
                call.cancelAndJoin()
                assertTrue(call.isCancelled)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun signedDownloadAndUploadCarryOnlyTheirOwnHeaders() = runTest {
        withTransferClient {
            enqueue(MockResponse().setBody("file").setHeader("Set-Cookie", "session=private"))
            assertEquals(
                "file",
                transfers.download(url("/signed?signature=fixture"), 16).decodeToString(),
            )
            enqueue(MockResponse().setResponseCode(204))
            transfers.upload(
                url("/upload?signature=fixture"),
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
                    transfers.upload(url("/upload"), byteArrayOf(), mapOf(name to "secret"))
                }
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun transfersBoundChunkedBytesAndNeverFollowRedirects() = runTest {
        withTransferClient {
            enqueue(MockResponse().setChunkedBody("too large", 2))
            failure<ResponseLimitExceeded> { transfers.download(url("/signed"), 3) }
            enqueue(MockResponse().setResponseCode(307).setHeader("Location", url("/replay")))
            assertEquals(
                307,
                failure<SignedTransferHttpException> {
                        transfers.upload(url("/upload"), byteArrayOf(1))
                    }
                    .status,
            )
            assertEquals(2, server.requestCount)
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

    @Test
    fun downloadPrefixHandlesPartialContentCompleteExactTruncatedAndCappedRanges() = runTest {
        withTransferClient {
            // Complete file smaller than limit (206 with full range).
            assertPrefix("/small.txt", partial("bytes 0-4/5", "hello"), "hello", false, 5L)

            // Exact-limit file (8 bytes with limit 8, probe requested 0-8).
            assertPrefix("/exact.txt", partial("bytes 0-7/8", "12345678"), "12345678", false, 8L)

            // Oversized file (probe returns 9 bytes out of 1000 -> keep 8, truncated = true).
            assertPrefix(
                "/large.log",
                partial("bytes 0-8/1000", "123456789"),
                "12345678",
                true,
                1000L,
            )

            // Origin caps partial response below requested limit (4 of 1000 bytes).
            assertPrefix("/capped.log", partial("bytes 0-3/1000", "1234"), "1234", true, 1000L)

            // Unknown total size (*) in 206 marks truncated with null totalBytes.
            assertPrefix("/stream.log", partial("bytes 0-8/*", "123456789"), "12345678", true, null)

            // Non-zero start offset in 206 fails closed instead of showing mid-file bytes.
            enqueue(partial("bytes 5-12/100", "56789012"))
            failure<IOException> { transfers.downloadPrefix(url("/bad-range.log"), 8) }
            server.requireRequest()
        }
    }

    @Test
    fun downloadPrefixHandlesFull200ResponsesChunkedCutoffAndZeroByte416() = runTest {
        withTransferClient {
            // Origin ignores Range and returns 200 OK with oversized payload -> truncated at 8.
            assertPrefix(
                "/no-range.log",
                MockResponse().setResponseCode(200).setBody("abcdefghijklmno"),
                "abcdefgh",
                true,
                15L,
            )

            // Chunked 200 OK larger than limit -> truncated with null totalBytes.
            assertPrefix(
                "/chunked.log",
                MockResponse().setChunkedBody("0123456789abcdef", 3),
                "01234567",
                true,
                null,
            )

            // Empty 0-byte file on R2 / host-worker returns 416 bytes */0 without retry.
            assertPrefix(
                "/empty.txt",
                MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */0"),
                "",
                false,
                0L,
            )

            // Non-zero 416 falls back once without Range header and keeps bounded prefix.
            enqueue(MockResponse().setResponseCode(416))
            enqueue(MockResponse().setResponseCode(200).setBody("fallback-body"))
            val fallback = transfers.downloadPrefix(url("/weird-416.txt"), 8)
            assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
            assertNull(server.requireRequest().getHeader("Range"))
            assertEquals("fallback", fallback.bytes.decodeToString())
            assertTrue(fallback.truncated)
            assertEquals(13L, fallback.totalBytes)
        }
    }

    private class TransferHarness(
        val server: MockWebServer,
        val transfers: SignedTransferClient,
    ) {
        fun url(path: String) = server.url(path)

        fun enqueue(response: MockResponse) = server.enqueue(response)

        fun partial(range: String, body: String): MockResponse =
            MockResponse().setResponseCode(206).setHeader("Content-Range", range).setBody(body)

        suspend fun assertPrefix(
            path: String,
            response: MockResponse,
            body: String,
            truncated: Boolean,
            totalBytes: Long?,
        ) {
            server.enqueue(response)
            val actual = transfers.downloadPrefix(server.url(path), 8)
            assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
            assertEquals(body, actual.bytes.decodeToString())
            assertEquals(truncated, actual.truncated)
            assertEquals(totalBytes, actual.totalBytes)
        }
    }

    private suspend fun withTransferClient(
        callTimeout: Duration? = null,
        dispatcher: Dispatcher? = null,
        block: suspend TransferHarness.() -> Unit,
    ) {
        MockWebServer().use { server ->
            if (dispatcher != null) server.dispatcher = dispatcher
            server.start()
            val client =
                if (callTimeout != null) {
                    SignedTransferClient(callTimeout = callTimeout, allowLoopbackCleartext = true)
                } else {
                    SignedTransferClient(allowLoopbackCleartext = true)
                }
            client.use { transfers -> TransferHarness(server, transfers).block() }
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
