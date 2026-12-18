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

    @Test
    fun downloadPrefixHandlesPartialContentCompleteExactTruncatedAndCappedRanges() = runTest {
        MockWebServer().use { server ->
            server.start()
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                // Complete file smaller than limit (206 with full range).
                server.enqueue(
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-4/5")
                        .setBody("hello"),
                )
                val small = transfers.downloadPrefix(server.url("/small.txt"), 8)
                assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
                assertEquals("hello", small.bytes.decodeToString())
                assertFalse(small.truncated)
                assertEquals(5L, small.totalBytes)

                // Exact-limit file (8 bytes with limit 8, probe requested 0-8).
                server.enqueue(
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-7/8")
                        .setBody("12345678"),
                )
                val exact = transfers.downloadPrefix(server.url("/exact.txt"), 8)
                assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
                assertEquals("12345678", exact.bytes.decodeToString())
                assertFalse(exact.truncated)
                assertEquals(8L, exact.totalBytes)

                // Oversized file (probe returns 9 bytes out of 1000 -> keep 8, truncated = true).
                server.enqueue(
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-8/1000")
                        .setBody("123456789"),
                )
                val over = transfers.downloadPrefix(server.url("/large.log"), 8)
                assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
                assertEquals("12345678", over.bytes.decodeToString())
                assertTrue(over.truncated)
                assertEquals(1000L, over.totalBytes)

                // Origin caps partial response below requested limit (4 of 1000 bytes).
                server.enqueue(
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-3/1000")
                        .setBody("1234"),
                )
                val capped = transfers.downloadPrefix(server.url("/capped.log"), 8)
                assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
                assertEquals("1234", capped.bytes.decodeToString())
                assertTrue(capped.truncated)
                assertEquals(1000L, capped.totalBytes)

                // Unknown total size (*) in 206 marks truncated with null totalBytes.
                server.enqueue(
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-8/*")
                        .setBody("123456789"),
                )
                val unknownTotal = transfers.downloadPrefix(server.url("/stream.log"), 8)
                assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
                assertEquals("12345678", unknownTotal.bytes.decodeToString())
                assertTrue(unknownTotal.truncated)
                assertNull(unknownTotal.totalBytes)

                // Non-zero start offset in 206 fails closed instead of showing mid-file bytes.
                server.enqueue(
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 5-12/100")
                        .setBody("56789012"),
                )
                failure<java.io.IOException> {
                    transfers.downloadPrefix(server.url("/bad-range.log"), 8)
                }
                server.requireRequest()
            }
        }
    }

    @Test
    fun downloadPrefixHandlesFull200ResponsesChunkedCutoffAndZeroByte416() = runTest {
        MockWebServer().use { server ->
            server.start()
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                // Origin ignores Range and returns 200 OK with oversized payload -> truncated at 8.
                server.enqueue(MockResponse().setResponseCode(200).setBody("abcdefghijklmno"))
                val full200 = transfers.downloadPrefix(server.url("/no-range.log"), 8)
                assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
                assertEquals("abcdefgh", full200.bytes.decodeToString())
                assertTrue(full200.truncated)
                assertEquals(15L, full200.totalBytes)

                // Chunked 200 OK larger than limit -> truncated with null totalBytes.
                server.enqueue(MockResponse().setChunkedBody("0123456789abcdef", 3))
                val chunked = transfers.downloadPrefix(server.url("/chunked.log"), 8)
                server.requireRequest()
                assertEquals("01234567", chunked.bytes.decodeToString())
                assertTrue(chunked.truncated)
                assertNull(chunked.totalBytes)

                // Empty 0-byte file on R2 / host-worker returns 416 bytes */0 without retry.
                server.enqueue(
                    MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */0"),
                )
                val empty = transfers.downloadPrefix(server.url("/empty.txt"), 8)
                assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
                assertEquals(0, empty.bytes.size)
                assertFalse(empty.truncated)
                assertEquals(0L, empty.totalBytes)

                // Non-zero 416 falls back once without Range header and keeps bounded prefix.
                server.enqueue(MockResponse().setResponseCode(416))
                server.enqueue(MockResponse().setResponseCode(200).setBody("fallback-body"))
                val fallback = transfers.downloadPrefix(server.url("/weird-416.txt"), 8)
                assertEquals("bytes=0-8", server.requireRequest().getHeader("Range"))
                assertNull(server.requireRequest().getHeader("Range"))
                assertEquals("fallback", fallback.bytes.decodeToString())
                assertTrue(fallback.truncated)
                assertEquals(13L, fallback.totalBytes)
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
