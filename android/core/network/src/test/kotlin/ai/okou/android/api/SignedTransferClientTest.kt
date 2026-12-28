package ai.okou.android.api

import ai.okou.android.*
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.*
import okio.BufferedSink
import org.junit.Assert.*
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
    fun streamedUploadsEnforceConfiguredReadTimeoutWhileClearingCallTimeout() = runTest {
        withTransferClient(callTimeout = 300.milliseconds, readTimeout = 1_500.milliseconds) {
            enqueue(MockResponse().setResponseCode(204).setHeadersDelay(500, TimeUnit.MILLISECONDS))
            transfers.upload(url("/slow-ok"), "file".toRequestBody())
            assertEquals("file", server.requireRequest().body.readUtf8())
        }
        withTransferClient(callTimeout = 300.milliseconds, readTimeout = 400.milliseconds) {
            enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            expectFailure<SocketTimeoutException> {
                transfers.upload(url("/stalled"), "file".toRequestBody())
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun connectionRecoveryReplaysReplayablePutWithoutReplayingHttpRejectionsOrOneShotBodies() =
        runTest {
            withTransferClient {
                enqueue(MockResponse().setBody("warm"))
                assertEquals("warm", transfers.download(url("/warm"), 16).decodeToString())
                enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
                enqueue(MockResponse().setResponseCode(204))
                transfers.upload(url("/replayable"), "payload".toRequestBody())
                assertEquals("/warm", server.requireRequest().path)
                assertEquals("/replayable", server.requireRequest().path)
                val retried = server.requireRequest()
                assertEquals("/replayable", retried.path)
                assertEquals("payload", retried.body.readUtf8())
                assertEquals(3, server.requestCount)
            }
            withTransferClient {
                enqueue(MockResponse().setBody("warm"))
                assertEquals("warm", transfers.download(url("/warm"), 16).decodeToString())
                enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
                enqueue(MockResponse().setResponseCode(204))
                val rejected =
                    expectFailure<SignedTransferHttpException> {
                        transfers.upload(url("/reject"), "payload".toRequestBody())
                    }
                assertEquals(503, rejected.status)
                assertEquals(0L, rejected.retryAfterSeconds)
                assertEquals(2, server.requestCount)
            }
            withTransferClient {
                enqueue(MockResponse().setBody("warm"))
                assertEquals("warm", transfers.download(url("/warm"), 16).decodeToString())
                enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
                enqueue(MockResponse().setResponseCode(204))
                val writes = AtomicInteger(0)
                val oneShot =
                    object : RequestBody() {
                        override fun contentType() = null

                        override fun contentLength() = 7L

                        override fun isOneShot() = true

                        override fun writeTo(sink: BufferedSink) {
                            writes.incrementAndGet()
                            sink.writeUtf8("payload")
                        }
                    }
                expectFailure<IOException> { transfers.upload(url("/oneshot"), oneShot) }
                assertEquals(1, writes.get())
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun signedReadsPreserveValidServerRetryDelays() = runTest {
        withTransferClient {
            enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "20"))
            enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "1"))
            enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "-1"))

            val failure =
                expectFailure<SignedTransferHttpException> {
                    val _ = transfers.download(url("/signed")) { it.readBytes() }
                }
            assertEquals(429, failure.status)
            assertEquals(20L, failure.retryAfterSeconds())
            assertEquals(20_000L, failure.boundedTransportRetryDelayMillis(0))

            val retryAfter =
                expectFailure<SignedTransferHttpException> {
                    transfers.download(url("/preview"), 32)
                }
            assertEquals(503, retryAfter.status)
            assertEquals(1L, retryAfter.retryAfterSeconds)

            val invalidRetryAfter =
                expectFailure<SignedTransferHttpException> {
                    transfers.download(url("/preview"), 32)
                }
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
                    received.signalAndAwait { release.await() }
                    return MockResponse().setBody("late")
                }
            }
        withTransferClient(dispatcher = dispatcher) {
            releaseLatches(release) {
                val call = async { transfers.download(url("/signed"), 32) }
                received.await()
                call.cancelAndJoin()
                assertTrue(call.isCancelled)
            }
        }
    }

    @Test
    fun signedDownloadAndUploadCarryOnlyTheirOwnHeaders() = runTest {
        withTransferClient {
            enqueue(MockResponse().setBody("file").setHeader("Set-Cookie", "session=private"))
            val actual = transfers.download(url("/signed?signature=fixture"), 16).decodeToString()
            assertEquals("file", actual)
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
                listOf("Authorization", "Cookie", "X-Client-Type", "Proxy-Authorization", "Host")) {
                expectFailure<IllegalArgumentException> {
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
            expectFailure<ResponseLimitExceeded> { transfers.download(url("/signed"), 3) }
            enqueue(MockResponse().setResponseCode(307).setHeader("Location", url("/replay")))
            val actual =
                expectFailure<SignedTransferHttpException> {
                        transfers.upload(url("/upload"), byteArrayOf(1))
                    }
                    .status
            assertEquals(307, actual)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun loopbackCleartextRequiresExplicitOptIn() = runTest {
        assertTrue(isAllowedTransportUrl("https://api.example/".toHttpUrl()))
        for (loopback in
            listOf("http://localhost:8080/", "http://127.0.0.1:8080/", "http://[::1]:8080/")) {
            val url = loopback.toHttpUrl()
            assertFalse(isAllowedTransportUrl(url))
            assertTrue(isAllowedTransportUrl(url, allowLoopbackCleartext = true))
            expectFailure<IllegalArgumentException> { validateTransportUrl(url) }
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
        expectFailure<IllegalArgumentException> {
            val address = "http://localhost:8080/".toHttpUrl()
            ApiTransport(address, WorkspaceTokenProvider { "unused" }, version = "0.1.0").close()
        }
        SignedTransferClient().use { transfers ->
            expectFailure<IllegalArgumentException> {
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
            assertPrefix("/short.log", partial("bytes 0-3/*", "1234"), "1234", true, null)

            // Non-zero start offset in 206 fails closed instead of showing mid-file bytes.
            enqueue(partial("bytes 5-12/100", "56789012"))
            expectFailure<IOException> { transfers.downloadPrefix(url("/bad-range.log"), 8) }
            server.requireRequest()
        }
    }

    @Test
    fun downloadPrefixHandlesFull200ResponsesChunkedCutoffAndZeroByte416() = runTest {
        withTransferClient {
            // Origin ignores Range and returns 200 OK with oversized payload -> truncated at 8.
            val response = MockResponse().setResponseCode(200).setBody("abcdefghijklmno")
            assertPrefix("/no-range.log", response, "abcdefgh", true, 15L)

            // An unknown-length response crosses several buffer boundaries before the probe.
            val prefix = "0123456789".repeat(2000)
            assertPrefix(
                "/chunked.log",
                MockResponse().setChunkedBody(prefix + "tail", 503),
                prefix,
                true,
                null,
                maximumBytes = prefix.length.toLong(),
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

    private class TransferHarness(val server: MockWebServer, val transfers: SignedTransferClient) {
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
            maximumBytes: Long = 8,
        ) {
            server.enqueue(response)
            val actual = transfers.downloadPrefix(server.url(path), maximumBytes)
            assertEquals("bytes=0-$maximumBytes", server.requireRequest().getHeader("Range"))
            assertEquals(body, actual.bytes.decodeToString())
            assertEquals(truncated, actual.truncated)
            assertEquals(totalBytes, actual.totalBytes)
        }
    }

    private suspend fun withTransferClient(
        callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
        readTimeout: Duration = DEFAULT_TRANSFER_IO_TIMEOUT,
        dispatcher: Dispatcher? = null,
        block: suspend TransferHarness.() -> Unit,
    ): Unit =
        MockWebServer().use { server ->
            if (dispatcher != null) server.dispatcher = dispatcher
            server.start()
            val client =
                SignedTransferClient(
                    callTimeout = callTimeout,
                    allowLoopbackCleartext = true,
                    readTimeout = readTimeout,
                )
            client.use { transfers -> TransferHarness(server, transfers).block() }
        }
}
